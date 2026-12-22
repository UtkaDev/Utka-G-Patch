package dev.utkats;

import android.app.ActivityManager;
import android.app.KeyguardManager;
import android.content.Context;
import android.os.Build;
import android.util.Log;
import android.view.View;
import io.github.libxposed.api.XposedModule;
import java.lang.reflect.Field;

public final class UtkaModule extends XposedModule {
    private static final String TAG = "UtkaTS";
    private static final String GESTURE_PACKAGE = "com.oplus.systemui.navigationbar.gesture.";
    private Context context;
    private String processName;

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        processName = param.getProcessName();
        Log.i(TAG, "Module loaded process=" + processName);
    }

    @Override
    public void onSystemServerStarting(SystemServerStartingParam param) {
        Log.i(TAG, "System server starting sdk=" + Build.VERSION.SDK_INT);
        if (Safety.blocked(PatchSettings.PHONE_AUDIO) || !Safety.first("system_server")) return;
        try {
            PhoneCallAudioPermission.install(this, param.getClassLoader());
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w(TAG, "Google Phone transmit audio support unavailable", e);
        }
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!param.isFirstPackage() || !Safety.first(param.getPackageName())) return;
        String packageName = param.getPackageName();
        if (QuickShare.GMS.equals(packageName)) {
            QuickShare.installHook(this, param.getClassLoader(), param.getApplicationInfo().sourceDir);
            return;
        }
        if(!Safety.blocked("pixel")) PixelEvents.install(this,packageName);
        if (!Safety.blocked("pixel") && "com.android.settings".equals(packageName) && packageName.equals(processName)) PixelPicker.install(this,param.getClassLoader());
        if ("com.android.systemui".equals(packageName) && packageName.equals(processName)) {
            if(!Safety.blocked(PatchSettings.MONO_ICONS)) MonochromeIcons.install(this, param.getClassLoader());
        }
        if (!Safety.blocked(PatchSettings.GOOGLE_SANS) && ((packageName.equals(processName) && !"android".equals(packageName))
                || (LaunchRequest.GOOGLE.equals(packageName) && (packageName + ":googleapp").equals(processName)))) {
            try {
                if ("com.android.systemui".equals(packageName) && ColorOsFont.supportedDevice()) {
                    SystemUiFonts.install(this);
                } else {
                    GoogleSans.install(this, processName);
                }
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                Log.w(TAG, "Google Sans hook unavailable", e);
            }
        }
        if (StockPhoneAudio.PHONE.equals(param.getPackageName()) && StockPhoneAudio.PHONE.equals(processName)) {
            try {
                if(!Safety.blocked(PatchSettings.PHONE_AUDIO)) StockPhoneAudio.install(this, param.getClassLoader(), param.getApplicationInfo());
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                Log.w(TAG, "Stock Phone Audio Emoji hook unavailable", e);
            }
            return;
        }
        if (GoogleDock.host(packageName) && packageName.equals(processName)) {
            try {
                if(!Safety.blocked(PatchSettings.GOOGLE_DOCK)) GoogleDock.install(this, param.getClassLoader(), param.getApplicationInfo().sourceDir);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                Log.w(TAG, "Google dock unavailable for this launcher", e);
            }
            return;
        }
        if (LaunchRequest.GOOGLE.equals(param.getPackageName())
                && (LaunchRequest.GOOGLE + ":googleapp").equals(processName)) {
            try {
                if (!Safety.blocked(PatchSettings.GOOGLE_DOCK))
                    DockBlur.install(this, param.getClassLoader(), param.getApplicationInfo().sourceDir);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                Log.w(TAG, "Google widget blur negotiation unavailable", e);
            }
            try {
                if(!Safety.blocked(PatchSettings.TRANSLATE)) StockGoogleSearch.install(this, param.getClassLoader(), param.getApplicationInfo());
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                Log.w(TAG, "Stock Google Search hooks unavailable", e);
            }
            return;
        }
        if (Safety.blocked(PatchSettings.CTS) || !"com.android.systemui".equals(param.getPackageName())) return;

        HookHandle triggerHook = null;
        try {
            ClassLoader loader = param.getClassLoader();
            Class<?> handle = Platform.resolve(loader,GESTURE_PACKAGE + "sidegesture.OplusNavigationHandle");
            Class<?> controller = Platform.resolve(loader,
                    GESTURE_PACKAGE + "otherbusiness.GestureHomeHandleEventController");
            var shouldHandle = Platform.method(handle,"shouldHandlePress");
            var onLongClick = Platform.method(controller,"onLongClick");
            Field inRange = field(handle, "inGestureXRange");
            Field keyguardShowing = field(handle, "isKeyguardShowing");
            Field monitorField = field(controller, "mInputMonitor");
            Field inputMonitor = field(monitorField.getType(), "mInputMonitor");
            var pilfer = inputMonitor.getType().getMethod("pilferPointers");
            var launch = new LaunchRequest(loader);
            try {
                new HandleTiming(handle).install(this,launch);
                try {
                    launch.watchPreview(this, loader);
                } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                    Log.d(TAG, "No matching Recents preview controller", e);
                }
            } catch (ReflectiveOperationException | RuntimeException e) {
                Log.d(TAG,"Keeping platform hold duration",e);
            }

            triggerHook = hook(onLongClick).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                if (launch.isEnabled() && allowed(context)) {
                    try {
                        if (launch.start(context)) {
                            Log.i(TAG, "Bottom handle gesture handled");
                            try {
                                Object monitor = monitorField.get(null);
                                if (monitor != null) pilfer.invoke(inputMonitor.get(monitor));
                            } catch (ReflectiveOperationException | RuntimeException e) {
                                Log.w(TAG, "Could not consume the completed hold", e);
                            }
                            return null;
                        }
                        Log.w(TAG, "Google session was not available");
                    } catch (ReflectiveOperationException | RuntimeException e) {
                        Log.w(TAG, "Could not start Circle to Search", e);
                    }
                }
                return chain.proceed();
            });

            hook(shouldHandle).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object receiver = chain.getThisObject();
                context = ((View) receiver).getContext();
                if (inRange.getBoolean(receiver) && !keyguardShowing.getBoolean(receiver)
                        && launch.isEnabled() && allowed(context)) return true;
                return chain.proceed();
            });
            hook(handle.getDeclaredMethod("onAttachedToWindow"))
                    .setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                        Object result = chain.proceed();
                        Context app = ((View) chain.getThisObject()).getContext().getApplicationContext();
                        launch.prepare(app);
                        return result;
                    });
            Log.i(TAG, "SystemUI gesture hook active");
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            if (triggerHook != null) triggerHook.unhook();
            Log.w(TAG, "SystemUI gesture hook unavailable", e);
        }
    }

    private static Field field(Class<?> owner, String name) throws ReflectiveOperationException {
        Field field = Platform.field(owner,name);
        field.setAccessible(true);
        return field;
    }

    static boolean allowed(Context context) {
        if (context == null) return false;
        var keyguard = context.getSystemService(KeyguardManager.class);
        var activity = context.getSystemService(ActivityManager.class);
        return keyguard != null && !keyguard.isKeyguardLocked() && activity != null
                && activity.getLockTaskModeState() != ActivityManager.LOCK_TASK_MODE_PINNED;
    }
}

