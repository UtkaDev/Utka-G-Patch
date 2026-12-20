package dev.utkats;

import android.app.ActivityManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.UserManager;
import android.provider.Settings;
import android.util.Log;
import java.lang.reflect.Method;

final class LaunchRequest {
    static final String GOOGLE = "com.google.android.googlequicksearchbox";
    static final String GOOGLE_INTERACTOR = GOOGLE
            + "/com.google.android.voiceinteraction.GsaVoiceInteractionService";
    static final String INTERACTOR_SETTING = "voice_interaction_service";
    private static final String TAG = "UtkaTS";
    private static final int SHOW_SOURCE_ASSIST_GESTURE = 1 << 2;
    private static final long REPEAT_GUARD_MS = 350;
    private static final long READY_POLL_MS = 80;
    private static final int READY_POLLS = 15;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final GoogleWarmup warmup = new GoogleWarmup(handler, false);
    private final GoogleWarmup search = new GoogleWarmup(handler, true);

    void prewarmHold() {
        if (isEnabled()) search.refresh();
    }
    private volatile long lastAccepted = -REPEAT_GUARD_MS;
    private boolean pending;
    long handleDown = -1000;
    private volatile Preview preview;
    private record Preview(java.lang.ref.WeakReference<Object> controller, Handler shell, long started) {}

    // ColorOS starts a speculative Recents transition on DOWN, even without a swipe.
    void watchPreview(io.github.libxposed.api.XposedModule module, ClassLoader loader) throws ReflectiveOperationException {
        Class<?> type = Class.forName("com.android.wm.shell.recents.RecentsTransitionHandler$RecentsController", false, loader);
        var start = type.getDeclaredMethod("start", Class.forName("android.window.TransitionInfo", false, loader),
                android.view.SurfaceControl.Transaction.class, android.view.SurfaceControl.Transaction.class,
                Class.forName("com.android.wm.shell.transition.Transitions$TransitionFinishCallback", false, loader));
        cancelPreview = type.getDeclaredMethod("cancel", boolean.class, boolean.class, String.class);
        cancelPreview.setAccessible(true);
        finishCallback = type.getDeclaredField("mFinishCB");
        finishCallback.setAccessible(true);
        module.hook(start).setExceptionMode(io.github.libxposed.api.XposedModule.ExceptionMode.PROTECTIVE).intercept(chain -> {
            long started = SystemClock.uptimeMillis();
            Object result = chain.proceed();
            if (enabled && Boolean.TRUE.equals(result) && Looper.myLooper() != null)
                preview = new Preview(new java.lang.ref.WeakReference<>(chain.getThisObject()), new Handler(Looper.myLooper()), started);
            return result;
        });
    }
    private Method cancelPreview;
    private java.lang.reflect.Field finishCallback;

    private void afterPreview(Context context, Screen origin, int id) {
        Preview current = preview;
        preview = null;
        long age = SystemClock.uptimeMillis() - handleDown;
        // Only unwind the preview belonging to this confirmed long press.
        if (current != null && current.started >= handleDown && age >= 0 && age < 600
                && current.shell.post(() -> {
                    try {
                        Object controller = current.controller.get();
                        if (controller != null && finishCallback.get(controller) != null && id == launchId) {
                            cancelPreview.invoke(controller, false, false, "CircleToSearch");
                            Log.d(TAG, "Released handle preview before CTS");
                        }
                    } catch (ReflectiveOperationException | RuntimeException e) {
                        Log.w(TAG, "Could not release handle preview", e);
                    } finally {
                        handler.post(() -> {
                            if (id == launchId) launchWhenReady(context, foreground(context), id, READY_POLLS, true);
                        });
                    }
                })) return;
        launchWhenReady(context, origin, id, READY_POLLS, true);
    }
    private volatile int launchId;
    private final Method getService;
    private final Method asInterface;
    private final Method show;
    private final Method hide;
    private final Method activeService;
    private boolean listeningForUnlock;
    private volatile boolean enabled = true;
    LaunchRequest(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> manager = Class.forName("com.android.internal.app.IVoiceInteractionManagerService", false, loader);
        Class<?> callback = Class.forName("com.android.internal.app.IVoiceInteractionSessionShowCallback", false, loader);
        getService = Class.forName("android.os.ServiceManager", false, loader).getMethod("getService", String.class);
        asInterface = Class.forName(manager.getName() + "$Stub", false, loader).getMethod("asInterface", IBinder.class);
        show = manager.getMethod("showSessionForActiveService", Bundle.class, int.class, String.class,
                callback, IBinder.class);
        hide = manager.getMethod("hideSessionFromSession", IBinder.class);
        activeService = manager.getMethod("getActiveServiceComponentName");
    }

    void prepare(Context context) {
        if (listeningForUnlock) return;
        Context app = context.getApplicationContext();
        listeningForUnlock = true;
        enabled = PatchSettings.read(app, PatchSettings.CTS);
        PatchSettings.observe(app, () -> {
            enabled = PatchSettings.read(app, PatchSettings.CTS);
            prepareInBackground(app);
        });
        var filter = new IntentFilter(Intent.ACTION_USER_UNLOCKED);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        app.registerReceiver(new BroadcastReceiver() {
            @Override
            public void onReceive(Context receiverContext, Intent intent) {
                if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                    cancelPendingLaunch();
                } else {
                    handler.post(() -> {
                        if (Intent.ACTION_USER_UNLOCKED.equals(intent.getAction())) {
                            enabled = PatchSettings.read(app, PatchSettings.CTS);
                        }
                        prepareInBackground(app);
                    });
                }
            }
        }, filter, Context.RECEIVER_NOT_EXPORTED);
        app.getContentResolver().registerContentObserver(
                Settings.Secure.getUriFor(INTERACTOR_SETTING), false, new ContentObserver(handler) {
                    @Override
                    public void onChange(boolean selfChange) {
                        prepareInBackground(app);
                    }
                });
        handler.post(() -> prepareInBackground(app));
    }

    private void prepareInBackground(Context context) {
        var power = context.getSystemService(PowerManager.class);
        if (enabled && power != null && prepareAssistant(context)) {
            warmup.prepare(context);
            search.prepare(context);
        } else {
            cancelPendingLaunch();
            warmup.release();
            search.release();
        }
    }

    private boolean prepareAssistant(Context context) {
        var users = context.getSystemService(UserManager.class);
        if (users == null || !users.isUserUnlocked()) return false;
        var resolver = context.getContentResolver();
        String current = Settings.Secure.getString(resolver, INTERACTOR_SETTING);
        if (isGoogle(current)) return true;
        if (current != null && !current.isEmpty()) return false;
        String chosen = Settings.Secure.getString(resolver, "assistant");
        return GOOGLE_INTERACTOR.equals(chosen)
                && Settings.Secure.putString(resolver, INTERACTOR_SETTING, chosen);
    }

    boolean start(Context context) throws ReflectiveOperationException {
        if (!enabled) return false;
        if (pending || SystemClock.elapsedRealtime() - lastAccepted < REPEAT_GUARD_MS) return true;
        Screen origin = foreground(context);
        if (isSearchScreen(origin)) return true;
        if (!prepareAssistant(context)) return false;

        int id = ++launchId;
        pending = true;
        var app = context.getApplicationContext();
        Runnable request = () -> afterPreview(context, origin, id);
        handler.post(() -> {
            warmup.prepare(app);
            request.run();
        });
        return true;
    }

    private void launchWhenReady(Context context, Screen origin, int id, int polls, boolean fresh) {
        if (id != launchId) return;
        pending = false;
        try {
            if (!canLaunchOn(context, origin)) return;
            Object service = voiceService();
            if (service == null || !isGoogle((ComponentName) activeService.invoke(service))) {
                if (polls > 0) {
                    pending = handler.postDelayed(() -> launchWhenReady(context, origin, id, polls - 1, fresh),
                            READY_POLL_MS);
                }
                return;
            }
            // ColorOS can keep a shown voice session after Lensient has gone.
            // Reset it only on a new hold, never during Home or Recents gestures.
            if (fresh && Boolean.TRUE.equals(hide.invoke(service, (Object)null))) {
                pending = handler.postDelayed(() -> launchWhenReady(context,origin,id,polls,false), 32);
                return;
            }
            if (!requestSession(context, service)) Log.w(TAG, "Google declined the Circle to Search request");
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "Could not request a Google session", e);
        }
    }
    private boolean canLaunchOn(Context context, Screen origin) {
        return enabled && UtkaModule.allowed(context) && isGoogle(Settings.Secure.getString(context.getContentResolver(),
                INTERACTOR_SETTING)) && (origin == null || origin.equals(foreground(context)));
    }

    boolean isEnabled() {
        return enabled && !Safety.blocked(PatchSettings.CTS);
    }

    private static Screen foreground(Context context) {
        var manager = context.getSystemService(ActivityManager.class);
        if (manager == null) return null;
        var tasks = manager.getRunningTasks(1);
        if (tasks.isEmpty() || tasks.get(0).topActivity == null) return null;
        return new Screen(tasks.get(0).taskId, tasks.get(0).topActivity);
    }

    private static boolean isSearchScreen(Screen screen) {
        return screen != null && isGoogle(screen.component) && "com.google.android.apps.search.lens.LensientActivity".equals(screen.component.getClassName());
    }

    private record Screen(int taskId, ComponentName component) {}

    static boolean isGoogle(String component) {
        return isGoogle(component == null ? null : ComponentName.unflattenFromString(component));
    }

    private static boolean isGoogle(ComponentName component) {
        return component != null && GOOGLE.equals(component.getPackageName());
    }

    void cancelPendingLaunch() {
        launchId++;
        pending = false;
    }

    private Object voiceService() throws ReflectiveOperationException {
        Object binder = getService.invoke(null, "voiceinteraction");
        return binder == null ? null : asInterface.invoke(null, binder);
    }

    private boolean requestSession(Context context, Object service) throws ReflectiveOperationException {
        if (service == null) return false;
        long now = SystemClock.elapsedRealtime();
        Bundle args = new Bundle();
        args.putInt("omni.entry_point", 1);
        args.putInt("invocation_type", 8);
        args.putLong("invocation_time_ms", now);
        boolean accepted = Boolean.TRUE.equals(show.invoke(service, args, SHOW_SOURCE_ASSIST_GESTURE,
                context.getAttributionTag(), null, null));
        if (accepted) lastAccepted = now;
        return accepted;
    }
}
