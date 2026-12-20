package dev.utkats;

import android.content.pm.ApplicationInfo;
import android.util.Log;
import io.github.libxposed.api.XposedModule;
import java.io.File;
import java.lang.reflect.Method;
import java.util.HashSet;
import org.luckypray.dexkit.query.FindMethod;
import org.luckypray.dexkit.query.matchers.MethodMatcher;
import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.FindClass;
import org.luckypray.dexkit.query.matchers.ClassMatcher;

final class StockPhoneAudio {
    static final String PHONE = "com.google.android.dialer";
    private static final String TAG = "UtkaPhoneAudio";
    private static final String SONIC_GATE = "com/android/dialer/sonic/impl/SonicEnabledFn";

    static void install(XposedModule module, ClassLoader loader, ApplicationInfo dialer)
            throws ReflectiveOperationException {
        var nativeDir = module.getModuleApplicationInfo().nativeLibraryDir;
        System.load(new File(nativeDir, System.mapLibraryName("dexkit")).getAbsolutePath());
        var setting = new ProcessFlag(module, PatchSettings.PHONE_AUDIO);
        Method target = null;
        // A new package process always scans its own APK. Never reuse obfuscated names across updates.
        try (var dex = DexKitBridge.create(dialer.sourceDir)) {
            try {
                hideCompatibilityDialog(module, loader, dex, setting);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                Log.w(TAG, "Compatibility dialog lookup failed", failure);
            }
            for (String marker : new String[]{SONIC_GATE, "SonicEnabledFn.java", "AudioEmojiEnabledFn.java"}) {
                var matches = dex.findClass(FindClass.create().matcher(ClassMatcher.create().usingStrings(marker)));
                for (var match : matches) {
                    Method found = findPredicate(match.getInstance(loader));
                    if (found == null) continue;
                    if (target != null && !target.equals(found)) {
                        Log.w(TAG, "Ambiguous Audio Emoji predicates");
                        return;
                    }
                    target = found;
                }
                if (target != null) break;
            }
            if (target == null) {
                // In builds without a source log tag, trace the producer to its eligibility predicate.
                var producers = dex.findMethod(FindMethod.create().matcher(MethodMatcher.create()
                        .usingStrings("sonicEnabledFn", "sonicPreconditions")));
                var candidates = new HashSet<Method>();
                for (var producer : producers) {
                    for (var call : producer.getInvokes()) {
                        if (call.getParamCount() != 0 || !"boolean".equals(call.getReturnTypeName())) continue;
                        Method m = call.getMethodInstance(loader);
                        if (m.equals(findPredicate(m.getDeclaringClass()))) candidates.add(m);
                    }
                }
                if (candidates.size() == 1) target = candidates.iterator().next();
            }
        }
        if (target == null) {
            Log.w(TAG, "No Audio Emoji implementation matched. Check Google Phone variant");
            return;
        }
        module.hook(target).setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain ->
                setting.enabledAfterUnlock() ? true : chain.proceed());
        Log.i(TAG, "Stock Audio Emoji hook installed for " + target.getDeclaringClass().getName());
    }

    private static void hideCompatibilityDialog(XposedModule module, ClassLoader loader,
            DexKitBridge dex, ProcessFlag setting) throws ReflectiveOperationException {
        String tag = "device_incompatible_dialog";
        var callers = dex.findMethod(FindMethod.create().matcher(MethodMatcher.create().usingStrings(tag)));
        var methods = new HashSet<Method>();
        for (var caller : callers) {
            for (var call : caller.getInvokes()) {
                if (call.getParamCount() != 2 || !"void".equals(call.getReturnTypeName())
                        || !"java.lang.String".equals(call.getParamTypeNames().get(1))
                        || call.getName().startsWith("<") || call.getClassName().startsWith("java.")) continue;
                // The fragment can inherit show(manager, tag) from an obfuscated AndroidX base.
                Class<?> owner = loader.loadClass(call.getClassName());
                if (!android.content.DialogInterface.OnDismissListener.class.isAssignableFrom(owner)
                        || !android.content.DialogInterface.OnCancelListener.class.isAssignableFrom(owner)) continue;
                for (Method m : owner.getMethods()) {
                    if (m.getName().equals(call.getName()) && m.getParameterCount() == 2
                            && m.getParameterTypes()[1] == String.class
                            && m.getParameterTypes()[0].getName().equals(call.getParamTypeNames().get(0))
                            && m.getReturnType() == void.class) methods.add(m);
                }
            }
        }
        for (Method show : methods) {
            module.hook(show).setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain -> {
                if (tag.equals(chain.getArgs().get(1)) && setting.enabledAfterUnlock()) {
                    Log.i(TAG, "Skipped device compatibility dialog");
                    return null;
                }
                return chain.proceed();
            });
        }
        Log.i(TAG, "Device dialog handlers: " + methods.size());
    }

    private static Method findPredicate(Class<?> gate) {
        Method candidate = null;
        int count = 0;
        for (Method method : gate.getDeclaredMethods()) {
            if (method.getReturnType() != boolean.class || method.getParameterCount() != 0) continue;
            if (method.isSynthetic() || java.lang.reflect.Modifier.isStatic(method.getModifiers())
                    || java.lang.reflect.Modifier.isAbstract(method.getModifiers())) continue;
            candidate = method;
            count++;
        }
        return count == 1 ? candidate : null;
    }
}
