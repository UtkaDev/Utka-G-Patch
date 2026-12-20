package dev.utkats;

import android.os.Process;
import android.util.Log;
import io.github.libxposed.api.XposedModule;
import java.lang.reflect.Field;
import java.util.Collection;
import java.util.Map;
import java.util.function.BiPredicate;
import java.util.function.Supplier;

final class PhoneCallAudioPermission {
    private static final String TAG = "UtkaPhoneAudio";
    private static final String MODIFY_PHONE_STATE = "android.permission.MODIFY_PHONE_STATE";

    static void install(XposedModule module, ClassLoader loader) throws ReflectiveOperationException {
        Class<?> provider = loader.loadClass("com.android.server.audio.AudioServerPermissionProvider");
        Field packages = provider.getDeclaredField("mPackageMap");
        packages.setAccessible(true);
        // Android 17 supplies indexed package states instead of a collection.
        java.lang.reflect.Constructor<?> constructor = null;
        int index = -1;
        for (var candidate : provider.getDeclaredConstructors()) {
            var types = java.util.Arrays.asList(candidate.getParameterTypes());
            if (!types.contains(Supplier.class)
                    || (!types.contains(Collection.class) && !types.contains(Map.class))
                    || !types.contains(BiPredicate.class)) continue;
            if (constructor != null || types.indexOf(BiPredicate.class) != types.lastIndexOf(BiPredicate.class))
                throw new NoSuchMethodException("Ambiguous audio policy");
            constructor = candidate;
            index = types.indexOf(BiPredicate.class);
        }
        if (constructor == null) throw new NoSuchMethodException("Unknown audio policy");
        final int predicate = index;
        var gate=new ProcessFlag(module,PatchSettings.PHONE_AUDIO);
        module.hook(constructor).setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object instance = chain.getThisObject();
            Object[] args = chain.getArgs().toArray();
            @SuppressWarnings("unchecked")
            var platform = (BiPredicate<Integer, String>) args[predicate];
            BiPredicate<Integer, String> audioPermission = (uid, permission) ->
                    platform.test(uid, permission)
                            || (MODIFY_PHONE_STATE.equals(permission) && isGooglePhone(packages, instance, uid) && allowed(gate));
            args[predicate] = audioPermission;
            Object result = chain.proceed(args);
            Log.i(TAG, "Google Phone transmit audio policy attached");
            return result;
        });
        Log.i(TAG, "Google Phone transmit audio policy hook installed");
    }

    private static boolean allowed(ProcessFlag gate) {
        try { return gate.enabled(); }
        catch(ReflectiveOperationException | RuntimeException e) { return false; }
    }

    private static boolean isGooglePhone(Field packages, Object provider, int uid) {
        if (uid < Process.FIRST_APPLICATION_UID || uid > Process.LAST_APPLICATION_UID) return false;
        try {
            if (!(packages.get(provider) instanceof Map<?, ?> map)) return false;
            Object entry = map.get(uid);
            if (entry instanceof Map<?, ?> states)
                return states.size() == 1 && states.containsKey(StockPhoneAudio.PHONE);
            return entry instanceof Collection<?> names
                    && names.size() == 1 && names.contains(StockPhoneAudio.PHONE);
        } catch (IllegalAccessException | RuntimeException e) {
            return false;
        }
    }
}
