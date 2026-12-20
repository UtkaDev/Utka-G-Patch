package dev.utkats;

import android.appwidget.AppWidgetHost;
import android.appwidget.AppWidgetHostView;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProviderInfo;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.UserManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.view.ViewParent;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.view.animation.AnimationUtils;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.RemoteViews;
import android.app.PendingIntent;
import android.app.ActivityOptions;
import android.util.Pair;
import io.github.libxposed.api.XposedModule;
import java.lang.reflect.Method;
import java.util.WeakHashMap;
import java.util.function.BooleanSupplier;

final class GoogleDock {
    static boolean host(String pkg) { return LAUNCHER.equals(pkg) || "com.oplus.launcher".equals(pkg) || "net.oneplus.launcher".equals(pkg); }
    static final String LAUNCHER = "com.android.launcher";
    private static final int HOST_ID = 0x55544B41;
    private static final String REFRESH_WIDGET = "dev.utkats.widget.refresh";
    private static final ComponentName GOOGLE_WIDGET = new ComponentName(LaunchRequest.GOOGLE,
            "com.google.android.apps.gsa.staticplugins.searchwidget.GoogleSearchWidgetProvider");
    private static final String STORE = "utka_google_dock";
    private static final String WIDGET_ID = "widget_id";
    private static final long IDLE_MS = 4_000;
    private static final long DOCK_LAUNCH_DELAY_MS = 200;
    private static final long HOME_RETURN_DELAY_MS = 200;
    private static final long CANCELLED_RETURN_TIMEOUT_MS = 1_800;
    private static final long SHOW_SEARCH_DURATION_MS = 330;
    private static final long LAUNCHER_RELOAD_DELAY_MS = 120;
    private static final int FALLBACK_SIDE_MARGIN_DP = 27;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final WeakHashMap<ViewGroup, SearchBar> bars = new WeakHashMap<>();
    private final WeakHashMap<Object, Boolean> blockedDrops = new WeakHashMap<>();
    private enum BackPhase { PREVIEW, COMMIT }
    private final ThreadLocal<BackPhase> backPhase = new ThreadLocal<>();
    private final SharedPreferences.OnSharedPreferenceChangeListener listener =
            (preferences, key) -> {
                if (key == null || PatchSettings.GOOGLE_DOCK.equals(key)
                        || PatchSettings.GOOGLE_SANS.equals(key) || PatchSettings.otherDockMode(key) != null) {
                    main.post(this::refresh);
                }
            };
    private final XposedModule module;
    private final DockWidgetTransition transition;
    private Context app;
    private SharedPreferences remote;
    private AppWidgetHost host;
    private DockOptions options;
    private boolean enabled;
    private boolean swipe;
    private boolean stacked;
    private int retries;
    private final Runnable retry = this::refresh;
    private final Runnable reloadLauncher = this::restartLauncher;
    private final View.OnAttachStateChangeListener dockLifecycle = new View.OnAttachStateChangeListener() {
        @Override public void onViewAttachedToWindow(View view) { }

        @Override public void onViewDetachedFromWindow(View view) {
            main.post(() -> {
                if (view.isAttachedToWindow()) return;
                var detached = bars.remove(view);
                if (detached != null) {
                    detached.restore();
                    if (detached.getParent() instanceof ViewGroup oldParent) oldParent.removeView(detached);
                }
                view.removeOnAttachStateChangeListener(this);
            });
        }
    };

    private GoogleDock(XposedModule module, Class<?> launcher, ClassLoader loader) {
        this.module = module;
        transition = DockWidgetTransition.create(module, launcher, loader);
    }

    private static Method directRemoval(Class<?> type) throws NoSuchMethodException {
        try { return Platform.method(type, "removeViewNative", View.class); }
        catch (NoSuchMethodException absent) { return ViewGroup.class.getMethod("removeView", View.class); }
    }

    private void detachBar(ViewGroup parent, View bar, Method removal) throws ReflectiveOperationException {
        // CellLayout.removeView targets the shortcut grid, but our bar is a direct child.
        if (removal.getDeclaringClass() == ViewGroup.class) {
            module.getInvoker(removal).invokeSpecial(parent, bar);
        } else removal.invoke(parent, bar);
    }

    private static Method closeTarget(Class<?> launcher) throws NoSuchMethodException {
        return Members.variant(launcher, "getFirstMatchForAppClose",
                new Class<?>[]{int.class, String.class, android.os.UserHandle.class, boolean.class},
                new Class<?>[]{int.class, android.os.UserHandle.class, String.class});
    }

    static void install(XposedModule module, ClassLoader loader, String apk) throws ReflectiveOperationException {
        var hotseat = Platform.hotseat(loader);
        var icons = hotseat.getMethod("getShortcutsAndWidgets");
        var removeChild = directRemoval(hotseat);
        var vertical = Platform.field(hotseat,"mHasVerticalHotseat");
        vertical.setAccessible(true);
        var launcher = loader.loadClass("com.android.launcher3.Launcher");
        var colorLauncher = Platform.resolve(loader,"com.android.launcher.Launcher","com.android.launcher3.uioverrides.QuickstepLauncher","com.android.launcher3.Launcher");
        var getHotseat = launcher.getMethod("getHotseat");
        var getWorkspace = launcher.getMethod("getWorkspace");
        var indicator = getWorkspace.getReturnType().getMethod("getPageIndicator");
        var workspaceClass = getWorkspace.getReturnType();
        var dropTo = workspaceClass.getMethod("getDropToLayout");
        var dragTarget = workspaceClass.getMethod("getDragTargetLayout");
        var cellLayout = dragTarget.getReturnType();
        var item = loader.loadClass("com.android.launcher3.model.data.ItemInfo");
        var component = item.getMethod("getTargetComponent");
        var drag = loader.loadClass("com.android.launcher3.DropTarget$DragObject");
        var close = closeTarget(colorLauncher);
        Method dragOver = null;
        try {
            dragOver = Platform.method(hotseat, "onDragOver", drag);
        } catch (NoSuchMethodException moved) {
            Platform.method(workspaceClass, "onDragOver", drag);
        }
        int packageIndex = close.getParameterTypes()[1] == String.class ? 1 : 2;
        var dock = new GoogleDock(module, launcher, loader);
        dock.hookBackTargetLookups(loader, getHotseat, item, component, apk);
        var grid = DesktopGrid.create(launcher, getWorkspace, cellLayout);
        module.hook(Platform.method(hotseat,"onLayout", boolean.class, int.class, int.class, int.class, int.class))
                .setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain -> {
                    Object result = chain.proceed();
                    var view = (ViewGroup) chain.getThisObject();
                    dock.observe(view);
                    View shortcuts = (View) icons.invoke(view);
                    Rect horizontalBounds = !dock.enabled || grid == null ? null : grid.bounds(view);
                    View dots = null;
                    if (dock.stacked && launcher.isInstance(view.getContext())) {
                        var workspace = getWorkspace.invoke(view.getContext());
                        if (workspace != null) dots = (View) indicator.invoke(workspace);
                    }
                    if (dock.stacked && dots == null) {
                        int id = view.getResources().getIdentifier("page_indicator", "id", view.getContext().getPackageName());
                        if (id != 0) dots = view.getRootView().findViewById(id);
                    }
                    dock.layout(view, shortcuts, dots, horizontalBounds, !vertical.getBoolean(view), removeChild);
                    return result;
                });

        module.hook(Platform.method(hotseat,"onInterceptTouchEvent", MotionEvent.class))
                .setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain -> {
                    var bar = dock.bars.get(chain.getThisObject());
                    var event = (MotionEvent) chain.getArg(0);
                    if (bar != null && bar.getParent() == chain.getThisObject() && bar.isSearchTouch(event)) {
                        return false;
                    }
                    if (bar != null && bar.interceptReturn(event)) return true;
                    return chain.proceed();
                });
        // A down in the space between icons has no child target. Android
        // sends subsequent moves directly to the hotseat's onTouchEvent.
        module.hook(Platform.method(hotseat,"onTouchEvent", MotionEvent.class))
                .setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain -> {
                    if (dock.swipe && hotseat.isInstance(chain.getThisObject())) {
                        var bar = dock.bars.get(chain.getThisObject());
                        if (bar != null && bar.trackingReturn) {
                            var event = (MotionEvent) chain.getArg(0);
                            if (bar.interceptReturn(event)) return true;
                            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                                chain.proceed();
                                return true;
                            }
                        }
                    }
                    return chain.proceed();
                });
        module.hook(Platform.method(hotseat,"onDragEnter", drag))
                .setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain -> {
                    var bar = dock.bars.get(chain.getThisObject());
                    if (bar != null && !dock.stacked) {
                        if (dock.locked(chain.getThisObject())) return null;
                        bar.dragging = true;
                        bar.revealApps();
                    }
                    return chain.proceed();
                });
        // 17.5 routes drag-over through Workspace. Its drop layout hooks below
        // reject only locked docks without consuming drags over the desktop.
        if (dragOver != null) {
            var over = dragOver;
            module.hook(over).setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain -> {
                if (dock.locked(chain.getThisObject())) return over.getReturnType() == boolean.class ? Boolean.FALSE : null;
                return chain.proceed();
            });
        }
        module.hook(Platform.method(hotseat,"onDragEnd"))
                .setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain -> {
                    Object result = chain.proceed();
                    var bar = dock.bars.get(chain.getThisObject());
                    if (bar != null) {
                        bar.dragging = false;
                        if (bar.showingApps) bar.deferReturn();
                    }
                    return result;
                });

        module.hook(workspaceClass.getMethod("setCurrentDropLayout", cellLayout, drag))
                .setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain -> {
                    Object target = chain.getArg(0);
                    Object dragObject = chain.getArg(1);
                    if (dock.locked(target)) {
                        if (dock.blockedDrops.put(dragObject, true) == null) {
                            Log.d("UtkaTS", "Search-only dock rejected the drag target");
                        }
                        return chain.proceed(new Object[] {null, dragObject});
                    }
                    if (target != null) dock.blockedDrops.remove(dragObject);
                    return chain.proceed();
                });
        module.hook(workspaceClass.getMethod("setCurrentDragOverlappingLayout", cellLayout))
                .setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain ->
                        dock.locked(chain.getArg(0)) ? chain.proceed(new Object[] {null}) : chain.proceed());
        module.hook(hotseat.getMethod("visualizeDropLocation",
                        int.class, int.class, int.class, int.class, drag))
                .setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain ->
                        dock.locked(chain.getThisObject()) ? null : chain.proceed());
        module.hook(workspaceClass.getDeclaredMethod("acceptDrop", drag))
                .setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain -> {
                    if (dock.enabled && !dock.stacked && !dock.swipe) {
                        if (dock.blockedDrops.containsKey(chain.getArg(0))) return false;
                        Object target = dropTo.invoke(chain.getThisObject());
                        if (target == null) target = dragTarget.invoke(chain.getThisObject());
                        if (dock.locked(target)) return false;
                    }
                    return chain.proceed();
                });
        module.hook(close)
                .setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain -> {
                    var bar = dock.bars.get(getHotseat.invoke(chain.getThisObject()));
                    if (bar == null) return chain.proceed();
                    if (dock.transition != null && LaunchRequest.GOOGLE.equals(chain.getArg(packageIndex)) && bar.openedFromWidget
                            && bar.getVisibility() == View.VISIBLE) {
                        bar.postDelayed(() -> bar.openedFromWidget = false, 500);
                        Log.d("UtkaTS", "Google dock returned the widget as the launcher animation target");
                        return bar.widget;
                    }
                    if (dock.stacked) return chain.proceed();
                    boolean back = dock.isBackTransition(chain.getThisObject());
                    BackPhase phase = dock.backPhase.get();
                    if (dock.swipe && (!back || phase != null)
                            && matchesPackage(bar, item, component, (String) chain.getArg(packageIndex))) {
                        bar.backWithoutDockIconUntil = 0;
                        dock.prepareHomeReturn(bar, chain.getThisObject());
                        if (phase == BackPhase.PREVIEW) {
                            Log.d("UtkaTS", "Revealed dock icons before side Back preview");
                        }
                    }
                    Object result = chain.proceed();
                    if (result instanceof View target && isWithin(target, bar.shortcuts)
                            && (!dock.swipe || !bar.hasVisibleDockIcons())) {
                        if (back && dock.swipe) {
                            bar.backWithoutDockIconUntil = SystemClock.uptimeMillis() + CANCELLED_RETURN_TIMEOUT_MS;
                            Log.d("UtkaTS", "Skipped hidden dock icon for side Back");
                        }
                        return null;
                    }
                    return result;
                });
        module.hook(colorLauncher.getDeclaredMethod("startActivitySafely", View.class, Intent.class, item))
                .setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain -> {
                    Object result = chain.proceed();
                    if (!Boolean.TRUE.equals(result) || !dock.swipe || dock.stacked) return result;
                    var bar = dock.bars.get(getHotseat.invoke(chain.getThisObject()));
                    if (bar != null && (bar.showingApps || bar.returningToSearch) && chain.getArg(0) instanceof View source
                            && isWithin(source, bar.shortcuts)) bar.closeAfterDockLaunch();
                    return result;
                });
        module.hook(colorLauncher.getDeclaredMethod("onResume"))
                .setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain -> {
                    Object result = chain.proceed();
                    if (!dock.swipe || dock.stacked) return result;
                    var bar = dock.bars.get(getHotseat.invoke(chain.getThisObject()));
                    if (bar == null) return result;
                    if (bar.homeReturnPending) {
                        bar.confirmHomeReturn();
                        return result;
                    }
                    if (dock.isBackTransition(chain.getThisObject())
                            || SystemClock.uptimeMillis() < bar.backWithoutDockIconUntil) {
                        bar.backWithoutDockIconUntil = 0;
                        return result;
                    }
                    var manager = bar.getContext().getSystemService(android.app.ActivityManager.class);
                    if (manager == null) return result;
                    var tasks = manager.getRunningTasks(2);
                    if (tasks.size() > 1 && tasks.get(0).topActivity != null && tasks.get(1).topActivity != null
                            && host(tasks.get(0).topActivity.getPackageName())
                            && matchesPackage(bar, item, component, tasks.get(1).topActivity.getPackageName())) {
                        dock.prepareHomeReturn(bar, chain.getThisObject());
                    }
                    return result;
                });
        module.hook(colorLauncher.getDeclaredMethod("onPause"))
                .setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain -> {
                    var bar = dock.bars.get(getHotseat.invoke(chain.getThisObject()));
                    if (bar != null) bar.homeReturnHandled = false;
                    return chain.proceed();
                });
        Log.i("UtkaTS", "Google dock hook active");
    }

    private void hookBackTargetLookups(ClassLoader loader, Method getHotseat, Class<?> item, Method component, String apk) {
        // ColorOS looks up the icon both before Back starts and when committing the animation.
        try {
            Class<?> controller;
            try {
                controller = loader.loadClass("com.android.quickstep.LauncherBackAnimationController");
            } catch (ClassNotFoundException obfuscated) {
                hookBackProfile(loader, apk, getHotseat, item, component);
                return;
            }
            var launcherRef = controller.getDeclaredField("mLauncherRef");
            launcherRef.setAccessible(true);
            var backEvent = Class.forName("android.window.BackMotionEvent");
            var departingTarget = backEvent.getMethod("getDepartingAnimationTarget");
            var taskInfo = departingTarget.getReturnType().getField("taskInfo");
            module.hook(controller.getDeclaredMethod("startBack", backEvent))
                    .setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain -> {
                        if (swipe && launcherRef.get(chain.getThisObject())
                                instanceof java.lang.ref.Reference<?> reference) {
                            Object launcher = reference.get();
                            Object target = departingTarget.invoke(chain.getArg(0));
                            if (launcher != null && target != null
                                    && taskInfo.get(target) instanceof android.app.ActivityManager.RunningTaskInfo task) {
                                SearchBar bar = bars.get(getHotseat.invoke(launcher));
                                ComponentName name = task.baseActivity != null ? task.baseActivity : task.topActivity;
                                if (bar != null && name != null
                                        && matchesPackage(bar, item, component, name.getPackageName())) {
                                    prepareHomeReturn(bar, launcher);
                                    Log.d("UtkaTS", "Revealed dock icons at side Back start");
                                }
                            }
                        }
                        return inBackPhase(chain, BackPhase.PREVIEW);
                    });
            module.hook(controller.getDeclaredMethod("getLauncherView"))
                    .setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> inBackPhase(chain, BackPhase.PREVIEW));
            var client = loader.loadClass("com.oplus.blocksdk.common.IBlockAnimClient");
            var icon = loader.loadClass("com.oplus.quickstep.integration.IconSurfaceInfoWrapper");
            module.hook(controller.getDeclaredMethod("startTransition", client, icon))
                    .setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> inBackPhase(chain, BackPhase.COMMIT));
            var manager = loader.loadClass("com.android.launcher3.QuickstepTransitionManager");
            var params = loader.loadClass("com.android.quickstep.LauncherBackParams");
            for (Method method : manager.getDeclaredMethods()) {
                var types = method.getParameterTypes();
                if ("createWallpaperOpenAnimations".equals(method.getName())
                        && types.length > 4 && types[4] == params) {
                    module.hook(method).setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE)
                            .intercept(chain -> chain.getArg(4) == null ? chain.proceed()
                                    : inBackPhase(chain, BackPhase.COMMIT));
                }
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w("UtkaTS", "Explicit side Back target detection unavailable", e);
        }
    }

    private void hookBackProfile(ClassLoader loader, String apk, Method hotseat, Class<?> item, Method component)
            throws ReflectiveOperationException {
        var prefs=module.getRemotePreferences(UtkaApplication.PREFERENCE_GROUP);
        String[] parts=prefs.getString(DexProfiles.BACK,"").split("[|]");
        if (parts.length!=4 || !parts[0].equals(DexProfiles.stamp(apk))) return;
        Class<?> owner=Class.forName(parts[1],false,loader);
        Class<?> event=Class.forName("android.window.BackMotionEvent");
        Method preview=null, commit=null;
        for (Method method:owner.getDeclaredMethods()) {
            if (method.getReturnType()!=void.class || method.getParameterCount()!=2
                    || java.lang.reflect.Modifier.isStatic(method.getModifiers())) continue;
            var args=method.getParameterTypes();
            if (method.getName().equals(parts[2]) && args[1]==event
                    && hotseat.getDeclaringClass().isAssignableFrom(args[0])) {
                if (preview!=null) return;
                preview=method;
            }
            if (method.getName().equals(parts[3]) && args[0].getName().endsWith(".IBlockAnimClient")) {
                if (commit!=null) return;
                commit=method;
            }
        }
        if (preview==null || commit==null) return;
        var target=event.getMethod("getDepartingAnimationTarget");
        var taskInfo=target.getReturnType().getField("taskInfo");
        var first=module.hook(preview).setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object launcher=chain.getArg(0);
            if (launcher!=null && swipe && !stacked) {
                Object departing=target.invoke(chain.getArg(1));
                if (departing!=null && taskInfo.get(departing) instanceof android.app.ActivityManager.RunningTaskInfo task) {
                    SearchBar bar=bars.get(hotseat.invoke(launcher));
                    ComponentName name=task.baseActivity!=null ? task.baseActivity : task.topActivity;
                    if (bar!=null && name!=null && matchesPackage(bar,item,component,name.getPackageName()))
                        prepareHomeReturn(bar,launcher);
                }
            }
            return inBackPhase(chain,BackPhase.PREVIEW);
        });
        try {
            module.hook(commit).setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> inBackPhase(chain,BackPhase.COMMIT));
        } catch (RuntimeException | LinkageError e) {
            first.unhook();
            throw e;
        }
        Log.i("UtkaTS","Launcher back hooks verified from DEX profile");
    }

    private Object inBackPhase(XposedModule.Chain chain, BackPhase phase) throws Throwable {
        BackPhase previous = backPhase.get();
        if (previous == phase || previous == BackPhase.COMMIT) return chain.proceed();
        backPhase.set(phase);
        try {
            return chain.proceed();
        } finally {
            if (previous == null) backPhase.remove();
            else backPhase.set(previous);
        }
    }

    private boolean isBackTransition(Object launcher) {
        return backPhase.get() != null
                || (transition != null && transition.isBackAnimationRunning(launcher));
    }

    private void prepareHomeReturn(SearchBar bar, Object launcher) {
        bar.revealAppsForReturn(() -> transition != null && transition.isDockReturnRunning(launcher));
    }

    private boolean locked(Object target) {
        return enabled && !swipe && !stacked && target != null && bars.containsKey(target);
    }

    private void observe(ViewGroup hotseat) {
        if (app != null) return;
        app = hotseat.getContext().getApplicationContext();
        var filter = new IntentFilter(Intent.ACTION_USER_UNLOCKED);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        app.registerReceiver(new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                retries = 0;
                refresh();
            }
        }, filter, Context.RECEIVER_NOT_EXPORTED);
        IntentFilter updates = new IntentFilter(Intent.ACTION_PACKAGE_REPLACED);
        updates.addDataScheme("package");
        updates.addDataSchemeSpecificPart(GOOGLE_WIDGET.getPackageName(), android.os.PatternMatcher.PATTERN_LITERAL);
        app.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                retries = 0;
                refresh();
                for (SearchBar bar : new java.util.ArrayList<>(bars.values())) {
                    if (enabled && bar.widget != null) bar.requestWidgetUpdate();
                }
            }
        }, updates, Context.RECEIVER_NOT_EXPORTED);
        try {
            PatchSettings.observe(app, this::refresh);
        } catch (RuntimeException ignored) {
            // LSPosed preferences also deliver changes when the provider is hidden.
        }
        refresh();
    }

    private Boolean setting(String key) {
        if(Safety.blocked(key))return false;
        if (remote != null && remote.contains(key)) return remote.getBoolean(key, false);
        return PatchSettings.readAvailable(app, key);
    }

    private void refresh() {
        main.removeCallbacks(retry);
        if (remote == null) {
            try {
                remote = module.getRemotePreferences(UtkaApplication.PREFERENCE_GROUP);
                remote.registerOnSharedPreferenceChangeListener(listener);
            } catch (RuntimeException ignored) {
                remote = null;
            }
        }
        Boolean enabledSetting = setting(PatchSettings.GOOGLE_DOCK);
        Boolean swipeSetting = setting(PatchSettings.DOCK_SWIPE);
        Boolean stackedSetting = setting(PatchSettings.DOCK_STACKED);
        if (enabledSetting == null || swipeSetting == null || stackedSetting == null) {
            retrySoon();
            return;
        }

        var updated = new DockOptions(enabledSetting, swipeSetting, stackedSetting,
                Boolean.TRUE.equals(setting(PatchSettings.GOOGLE_SANS)));
        if (!updated.equals(options)) {
            // Utka G-Patch owns dock restarts, including when no hotseat is attached.
            boolean reload = options != null && options.googleSans() != updated.googleSans()
                    && options.enabled() == updated.enabled() && options.swipe() == updated.swipe()
                    && options.stacked() == updated.stacked();
            options = updated;
            if (enabled && !updated.enabled()) releaseWidget();
            enabled = updated.enabled();
            swipe = enabled && updated.swipe();
            stacked = enabled && updated.stacked();
            blockedDrops.clear();
            for (var entry : bars.entrySet()) {
                var bar = entry.getValue();
                bar.allowSwipe = swipe && !stacked;
                bar.resetSearch();
                entry.getKey().requestLayout();
            }
            if (reload) {
                main.removeCallbacks(reloadLauncher);
                main.postDelayed(reloadLauncher, LAUNCHER_RELOAD_DELAY_MS);
            }
        }
        if (enabled) {
            ViewGroup view = pendingHotseat.get();
            if (view != null) view.requestLayout();
        }
    }

    private record DockOptions(boolean enabled, boolean swipe, boolean stacked, boolean googleSans) { }

    private java.lang.ref.WeakReference<ViewGroup> pendingHotseat = new java.lang.ref.WeakReference<>(null);

    private void restartLauncher() {
        ViewGroup hotseat = pendingHotseat.get();
        if (hotseat == null || !hotseat.isAttachedToWindow()) return;
        Context context = hotseat.getContext();
        while (!(context instanceof android.app.Activity)) {
            if (!(context instanceof android.content.ContextWrapper wrapper)
                    || wrapper.getBaseContext() == context) return;
            context = wrapper.getBaseContext();
        }
        var launcher = (android.app.Activity) context;
        if (launcher.isFinishing() || launcher.isDestroyed() || !host(launcher.getPackageName())) return;
        Log.i("UtkaTS", "Restarting the complete launcher process after changing dock settings");
        android.os.Process.killProcess(android.os.Process.myPid());
    }

    private void retrySoon() {
        if (retries >= 8 || main.hasCallbacks(retry)) return;
        main.postDelayed(retry, Math.min(4_000, 350L << Math.min(retries++, 4)));
    }

    private void layout(ViewGroup hotseat, View shortcuts, View dots, Rect horizontalBounds,
                        boolean horizontal, Method removeChild)
            throws ReflectiveOperationException {
        pendingHotseat = new java.lang.ref.WeakReference<>(hotseat);
        SearchBar bar = bars.get(hotseat);
        ViewGroup parent = stacked && hotseat.getParent() instanceof FrameLayout container ? container : hotseat;
        if (bar != null && (!enabled || !horizontal || bar.shortcuts != shortcuts)) {
            bar.restore();
            if (bar.getParent() == hotseat) detachBar(hotseat, bar, removeChild);
            else if (bar.getParent() instanceof ViewGroup oldParent) oldParent.removeView(bar);
            bars.remove(hotseat);
            bar = null;
        }
        int margin = dp(hotseat, FALLBACK_SIDE_MARGIN_DP);
        int x = horizontalBounds == null ? margin : horizontalBounds.left;
        int width = horizontalBounds == null ? hotseat.getWidth() - margin * 2 : horizontalBounds.width();
        if (!enabled || !horizontal || shortcuts == null || width < dp(hotseat, 180)
                || shortcuts.getHeight() < dp(hotseat, 36)) return;

        if (bar == null) {
            var users = app.getSystemService(UserManager.class);
            if (users != null && !users.isUserUnlocked()) {
                retrySoon();
                return;
            }
            bar = new SearchBar(hotseat, shortcuts);
            bars.put(hotseat, bar);
            hotseat.removeOnAttachStateChangeListener(dockLifecycle);
            hotseat.addOnAttachStateChangeListener(dockLifecycle);
        }
        if (bar.widget == null) {
            AppWidgetHostView widget = createWidget(hotseat.getContext(), false);
            if (widget == null) retrySoon();
            else {
                bar.attachWidget(widget);
                SearchBar current = bar;
                current.postDelayed(() -> {
                    if (bars.get(hotseat) != current || !enabled || current.widgetReady) return;
                    current.requestWidgetUpdate();
                    current.postDelayed(() -> {
                        if (bars.get(hotseat) != current || !enabled || current.widgetReady) return;
                        AppWidgetHostView rebound = createWidget(hotseat.getContext(), true);
                        if (rebound != null) current.attachWidget(rebound);
                    }, 3_000);
                }, 1_250);
                retries = 0;
            }
        }
        if (bar.getParent() != parent) {
            if (bar.getParent() == hotseat) detachBar(hotseat, bar, removeChild);
            else if (bar.getParent() instanceof ViewGroup oldParent) oldParent.removeView(bar);
            bar.setTranslationX(0f);
            parent.addView(bar, parent == hotseat
                    ? new ViewGroup.LayoutParams(0, 0) : new FrameLayout.LayoutParams(0, 0));
        }
        bar.allowSwipe = swipe && !stacked;
        bar.setIndicator(parent != hotseat ? dots : null);
        int height = Math.min(dp(hotseat, 52), shortcuts.getHeight());
        int y = shortcuts.getTop() + (shortcuts.getHeight() - height) / 2;
        if (parent != hotseat) {
            x += hotseat.getLeft();
            y = Math.max(0, hotseat.getTop() + shortcuts.getTop() - height - dp(hotseat, 6));
            var params = (FrameLayout.LayoutParams) bar.getLayoutParams();
            if (params.width != width || params.height != height || params.leftMargin != x || params.topMargin != y) {
                params.width = width;
                params.height = height;
                params.leftMargin = x;
                params.topMargin = y;
                bar.setLayoutParams(params);
            }
            bar.setVisibility(hotseat.getVisibility());
            bar.setAlpha(hotseat.getAlpha());
            shortcuts.setVisibility(bar.originalVisibility);
        } else if (!bar.showingApps && !bar.returningToSearch) {
            shortcuts.setVisibility(View.INVISIBLE);
        }
        bar.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        bar.layout(x, y, x + width, y + height);
    }

    private static boolean isWithin(View view, View ancestor) {
        for (var current = view; current != null;
                current = current.getParent() instanceof View parent ? parent : null) {
            if (current == ancestor) return true;
        }
        return false;
    }

    private static boolean matchesPackage(SearchBar bar, Class<?> item, Method component, String packageName)
            throws ReflectiveOperationException {
        if (!(bar.shortcuts instanceof ViewGroup icons)) return false;
        for (int index = 0; index < icons.getChildCount(); index++) {
            Object tag = icons.getChildAt(index).getTag();
            if (item.isInstance(tag) && component.invoke(tag) instanceof ComponentName name
                    && name.getPackageName().equals(packageName)) return true;
        }
        return false;
    }

    // Resource IDs and component packages change between Google builds.
    // Avoid the voice-only third-party provider and unrelated Glance widgets.
    private static ComponentName searchProvider(Context context, AppWidgetManager manager) {
        try {
            var resources = context.getPackageManager().getResourcesForApplication(LaunchRequest.GOOGLE);
            ComponentName match = null;
            boolean ambiguous = false;
            for (var info : manager.getInstalledProvidersForPackage(
                    LaunchRequest.GOOGLE, android.os.Process.myUserHandle())) {
                if ((info.widgetCategory & AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN)==0) continue;
                if (GOOGLE_WIDGET.equals(info.provider)) return info.provider;
                if (info.initialLayout == 0) continue;
                try {
                    String name = resources.getResourceEntryName(info.initialLayout);
                    if (!name.startsWith("googleapp_search_widget_initial_layout")) continue;
                    if (match != null) ambiguous = true;
                    match = info.provider;
                } catch (android.content.res.Resources.NotFoundException ignored) { }
            }
            if (!ambiguous && match != null) return match;
        } catch (android.content.pm.PackageManager.NameNotFoundException | RuntimeException e) {
            Log.d("UtkaTS", "Google widget discovery unavailable", e);
        }
        return GOOGLE_WIDGET;
    }

    private AppWidgetHostView createWidget(Context context, boolean replace) {
        int allocated = -1;
        try {
            Context app = context.getApplicationContext();
            AppWidgetManager manager = AppWidgetManager.getInstance(app);
            if (manager == null) return null;
            if (host == null) {
                host = new AppWidgetHost(app, HOST_ID) {
                    @Override
                    protected AppWidgetHostView onCreateView(Context context, int id, AppWidgetProviderInfo info) {
                        AppWidgetHostView nativeView = transition == null ? null : transition.createView(context, info);
                        return nativeView == null ? super.onCreateView(context, id, info) : nativeView;
                    }
                };
                if (transition != null) transition.install(host);
            }
            var state = app.getSharedPreferences(STORE, Context.MODE_PRIVATE);
            ComponentName provider = searchProvider(app, manager);
            String key = WIDGET_ID;
            int id = state.getInt(key, -1);
            int oldId = id;
            AppWidgetProviderInfo info = id == -1 ? null : manager.getAppWidgetInfo(id);
            if (replace || info == null || !provider.equals(info.provider)) {
                id = host.allocateAppWidgetId();
                allocated = id;
                var options = new android.os.Bundle();
                options.putInt(AppWidgetManager.OPTION_APPWIDGET_HOST_CATEGORY,
                        AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN);
                if (!manager.bindAppWidgetIdIfAllowed(id, provider, options)) {
                    return null;
                }
                info = manager.getAppWidgetInfo(id);
            }
            if (info == null) return null;
            AppWidgetHostView widget;
            AppWidgetProviderInfo launchInfo = transition == null ? info : transition.providerInfo(context, info);
            try {
                widget = host.createView(context, id, launchInfo);
            } catch (RuntimeException e) {
                if (launchInfo == info) throw e;
                Log.d("UtkaTS", "Using the Android widget host", e);
                widget = host.createView(context, id, info);
            }
            widget.setPadding(0, 0, 0, 0);
            host.startListening();
            if (allocated != -1) {
                if (!state.edit().putInt(key, id).commit()) return null;
                allocated = -1;
                deleteWidgetId(oldId);
                if (replace) Log.i("UtkaTS", "Google dock rebound the widget after missing provider content");
            }
            Log.d("UtkaTS", "Mounted the official Google Search widget in the dock");
            return widget;
        } catch (RuntimeException e) {
            Log.w("UtkaTS", "Google Search widget unavailable", e);
            return null;
        } finally {
            deleteWidgetId(allocated);
        }
    }

    private void deleteWidgetId(int id) {
        if (id == -1 || host == null) return;
        try {
            host.deleteAppWidgetId(id);
        } catch (RuntimeException e) {
            Log.w("UtkaTS", "Could not release the stale Google widget ID", e);
        }
    }

    private void releaseWidget() {
        try {
            if (host != null) {
                host.stopListening();
                host = null;
            }
        } catch (RuntimeException e) {
            Log.w("UtkaTS", "Could not release the Google widget", e);
        }
    }

    private static int dp(View view, int value) {
        return Math.round(value * view.getResources().getDisplayMetrics().density);
    }

    private static final class DesktopGrid {
        private final Method getWorkspace;
        private final Class<?> cellLayout;
        private final Method countX;
        private final Method cellWidth;
        private final Method cellToRect;
        private final Method deviceProfile;
        private final Method iconProfile;
        private final Method iconSize;
        private final Method gridChildren;
        private final int[] workspaceLocation = new int[2];
        private final int[] hotseatLocation = new int[2];

        static DesktopGrid create(Class<?> launcher, Method workspace, Class<?> cellLayout) {
            try {
                return new DesktopGrid(launcher, workspace, cellLayout);
            } catch (ReflectiveOperationException | RuntimeException e) {
                Log.d("UtkaTS", "Workspace icon bounds unavailable", e);
                return null;
            }
        }

        private DesktopGrid(Class<?> launcher, Method workspace, Class<?> cellLayout)
                throws ReflectiveOperationException {
            getWorkspace = workspace;
            this.cellLayout = cellLayout;
            countX = cellLayout.getMethod("getCountX");
            cellWidth = cellLayout.getMethod("getCellWidth");
            cellToRect = Members.variant(cellLayout, "cellToRect",
                    new Class<?>[]{int.class,int.class,int.class,int.class,Rect.class},
                    new Class<?>[]{Rect.class,int.class,int.class,int.class,int.class});
            deviceProfile = launcher.getMethod("getDeviceProfile");
            Method profile=null, size, children=null;
            try {
                Method getter = deviceProfile.getReturnType().getMethod("icon");
                size = getter.getReturnType().getMethod("getIconSizePx");
                profile = getter;
            } catch (NoSuchMethodException moved) {
                // In 17.5 the profile is obfuscated. Ask an actual desktop icon for its size.
                children = cellLayout.getMethod("getShortcutsAndWidgets");
                size = Platform.resolve(launcher.getClassLoader(),"com.android.launcher3.BubbleTextView")
                        .getMethod("getIconSize");
            }
            iconProfile=profile;
            iconSize=size;
            gridChildren=children;
        }

        private int size(View page, Context launcher) throws ReflectiveOperationException {
            if (iconProfile!=null) return (int)iconSize.invoke(iconProfile.invoke(deviceProfile.invoke(launcher)));
            if (gridChildren.invoke(page) instanceof ViewGroup grid) {
                for (int i=0;i<grid.getChildCount();i++) {
                    View v=grid.getChildAt(i);
                    if (iconSize.getDeclaringClass().isInstance(v)) return (int)iconSize.invoke(v);
                }
            }
            return 0;
        }

        Rect bounds(View hotseat) {
            Context launcher = hotseat.getContext();
            while (!getWorkspace.getDeclaringClass().isInstance(launcher)) {
                if (!(launcher instanceof android.content.ContextWrapper wrapper)
                        || wrapper.getBaseContext() == launcher) return null;
                launcher = wrapper.getBaseContext();
            }
            try {
                if (!(getWorkspace.invoke(launcher) instanceof ViewGroup workspace)) return null;
                for (int i = 0; i < workspace.getChildCount(); i++) {
                    View page = workspace.getChildAt(i);
                    if (!cellLayout.isInstance(page) || page.getWidth() <= 0) continue;
                    int columns = (int) countX.invoke(page);
                    if (columns <= 0) continue;
                    var bounds = new Rect();
                    if (cellToRect.getParameterTypes()[0]==Rect.class) cellToRect.invoke(page,bounds,0,0,columns,1);
                    else cellToRect.invoke(page,0,0,columns,1,bounds);
                    int size = size(page,launcher);
                    int cell = (int) cellWidth.invoke(page);
                    int iconInset = Math.max(0, (cell - size) / 2);
                    if (size <= 0 || cell <= 0) continue;
                    workspace.getLocationInWindow(workspaceLocation);
                    hotseat.getLocationInWindow(hotseatLocation);
                    // Use the viewport so page swipes and empty cells do not move the bar.
                    bounds.offset(workspaceLocation[0] - hotseatLocation[0]
                            + (workspace.getWidth() - page.getWidth()) / 2, 0);
                    bounds.left = Math.max(0, bounds.left + iconInset);
                    bounds.right = Math.min(hotseat.getWidth(), bounds.right - iconInset);
                    if (bounds.width() >= dp(hotseat, 180)) return bounds;
                }
            } catch (ReflectiveOperationException | RuntimeException e) {
                Log.d("UtkaTS", "Could not measure the workspace icon grid", e);
            }
            return null;
        }
    }

    private static final class DockWidgetTransition {
        private final Method getHost;
        private final Method createView;
        private final Class<?> widgetType;
        private final Method castInfo;
        private final Method keepNoPadding;
        private final Method getTransition;
        private final Method launchOptions;
        private final java.lang.reflect.Field options;
        private final Method handler;
        private final Class<?> interaction;
        private final Method resolve;
        private final Method start;
        private final Method taskService;
        private final Method remoteAdapter;
        private final Method registerAnimation;
        private final Method backAnimationRunning;
        private final Method dockReturnRunning;
        private DockMenu dockMenu;
        private final WeakHashMap<AppWidgetHostView, Boolean> dockViews = new WeakHashMap<>();

        private static DockWidgetTransition create(XposedModule module, Class<?> launcher, ClassLoader loader) {
            try {
                return new DockWidgetTransition(module, launcher, loader);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                Log.d("UtkaTS", "Launcher widget transition unavailable", e);
                return null;
            }
        }

        private DockWidgetTransition(XposedModule module, Class<?> launcher, ClassLoader loader)
                throws ReflectiveOperationException {
            getHost = launcher.getMethod("getAppWidgetHost");
            Method factory;
            try { factory = getHost.getReturnType().getMethod("createViewOnly",Context.class); }
            catch (NoSuchMethodException missing) { factory = null; }
            createView = factory;
            var customHost = Platform.resolve(loader,"com.android.launcher3.widget.CustomLauncherAppWidgetHostView");
            widgetType = customHost;
            keepNoPadding = customHost.getMethod("setKeeNoNeedPadding", boolean.class);
            castInfo = Platform.resolve(loader,"com.android.launcher3.widget.LauncherAppWidgetProviderInfo")
                    .getMethod("fromProviderInfo", Context.class, AppWidgetProviderInfo.class);
            getTransition = Platform.resolve(loader,"com.android.launcher3.uioverrides.QuickstepLauncher","com.android.launcher3.Launcher")
                    .getMethod("getAppTransitionManager");
            launchOptions = Members.variant(getTransition.getReturnType(), "getActivityLaunchOptions",
                    new Class<?>[]{View.class},new Class<?>[]{View.class,android.os.Bundle.class});
            backAnimationRunning = getTransition.getReturnType().getMethod("isBackAnimationRunning");
            Method dockReturn;
            try {
                dockReturn = getTransition.getReturnType().getMethod("isIconToHotSeatAnimRunning");
            } catch (NoSuchMethodException e) {
                dockReturn = null;
            }
            dockReturnRunning = dockReturn;
            options = launchOptions.getReturnType().getField("options");
            interaction = Class.forName("android.widget.RemoteViews$InteractionHandler");
            var response = Class.forName("android.widget.RemoteViews$RemoteResponse");
            handler = AppWidgetHost.class.getMethod("setInteractionHandler", interaction);
            resolve = response.getMethod("getLaunchOptions", View.class);
            start = RemoteViews.class.getMethod("startPendingIntent", View.class, PendingIntent.class, Pair.class);
            taskService = Class.forName("android.app.ActivityTaskManager").getMethod("getService");
            remoteAdapter = ActivityOptions.class.getMethod("getRemoteAnimationAdapter");
            registerAnimation = taskService.getReturnType().getMethod("registerRemoteAnimationForNextActivityStart",
                    String.class, remoteAdapter.getReturnType(), android.os.IBinder.class);
            Method longClick = Members.find(customHost,"onLongClick",View.class);
            if (factory != null) {
                var resetScale = customHost.getMethod("resetScale");
                module.hook(Members.find(customHost,"scaleFirstChildIfNeeded"))
                        .setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain -> {
                            Object result = chain.proceed();
                            if (dockViews.containsKey(chain.getThisObject())) resetScale.invoke(chain.getThisObject());
                            return result;
                        });
            } else {
                // In 17.5 the scaling code was inlined in onLayout.
                var child = customHost.getMethod("getWidgetChild");
                var layout = Members.find(customHost,"onLayout",boolean.class,int.class,int.class,int.class,int.class);
                module.hook(layout).setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain -> {
                    Object result = chain.proceed();
                    Object view = chain.getThisObject();
                    if (dockViews.containsKey(view) && child.invoke(view) instanceof View content) {
                        content.setScaleX(1f);
                        content.setScaleY(1f);
                    }
                    return result;
                });
            }
            module.hook(longClick)
                    .setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain -> {
                        var view = (View) chain.getThisObject();
                        if (!dockViews.containsKey(view)) return chain.proceed();
                        // The dock widget has no workspace ItemInfo or editable grid cell.
                        view.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                        try {
                            if (dockMenu==null) dockMenu = new DockMenu(module,loader);
                            dockMenu.open((AppWidgetHostView)view, launcherContext(view.getContext()));
                        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                            Log.w("UtkaTS","Native dock menu unavailable",error);
                        }
                        return true;
                    });
        }

        AppWidgetProviderInfo providerInfo(Context context, AppWidgetProviderInfo original) {
            Context launcher = launcherContext(context);
            if (launcher == null) return original;
            try {
                Object result = castInfo.invoke(null, launcher, original);
                return result instanceof AppWidgetProviderInfo converted ? converted : original;
            } catch (ReflectiveOperationException | RuntimeException e) {
                Log.d("UtkaTS", "Using the Android widget provider information", e);
                return original;
            }
        }

        AppWidgetHostView createView(Context context, AppWidgetProviderInfo info) {
            if (!castInfo.getReturnType().isInstance(info)) return null;
            Context launcher = launcherContext(context);
            if (launcher == null) return null;
            try {
                // Calling the launcher's onCreateView would register a foreign ID in its own host.
                var view = (AppWidgetHostView) (createView == null
                        ? widgetType.getConstructor(Context.class).newInstance(launcher)
                        : createView.invoke(getHost.invoke(launcher), launcher));
                keepNoPadding.invoke(view, true);
                dockViews.put(view, true);
                return view;
            } catch (ReflectiveOperationException | RuntimeException e) {
                Log.d("UtkaTS", "Using the Android widget host", e);
                return null;
            }
        }

        private Context launcherContext(Context context) {
            while (!getTransition.getDeclaringClass().isInstance(context)) {
                if (!(context instanceof android.content.ContextWrapper wrapper)
                        || wrapper.getBaseContext() == context) return null;
                context = wrapper.getBaseContext();
            }
            return context;
        }

        boolean isBackAnimationRunning(Object launcher) {
            return animationRunning(launcher, backAnimationRunning);
        }

        boolean isDockReturnRunning(Object launcher) {
            return animationRunning(launcher, dockReturnRunning) || isBackAnimationRunning(launcher);
        }

        private boolean animationRunning(Object launcher, Method check) {
            if (check == null) return false;
            try {
                Object manager = getTransition.invoke(launcher);
                return manager != null && Boolean.TRUE.equals(check.invoke(manager));
            } catch (ReflectiveOperationException | RuntimeException e) {
                return false;
            }
        }

        void install(AppWidgetHost host) {
            try {
                Object proxy = java.lang.reflect.Proxy.newProxyInstance(interaction.getClassLoader(),
                        new Class<?>[] {interaction}, (object, method, args) -> {
                            if (!"onInteraction".equals(method.getName())) {
                                return switch (method.getName()) {
                                    case "equals" -> object == args[0];
                                    case "hashCode" -> System.identityHashCode(object);
                                    case "toString" -> "Google Dock widget interactions";
                                    default -> null;
                                };
                            }
                            View source = (View) args[0];
                            var intent = (PendingIntent) args[1];
                            if (intent == null || args[2] == null) return false;
                            ViewParent parent = source.getParent();
                            while (parent != null && !(parent instanceof SearchBar)) parent = parent.getParent();
                            var bar = parent instanceof SearchBar searchBar ? searchBar : null;
                            try {
                                Pair<?, ?> response = (Pair<?, ?>) resolve.invoke(args[2], source);
                                Pair<?, ?> selected = response;
                                boolean nativeAnimation = bar != null && LaunchRequest.GOOGLE.equals(intent.getCreatorPackage())
                                        && widgetType.isInstance(bar.widget);
                                if (nativeAnimation) {
                                    try {
                                        Object manager = getTransition.invoke(launcherContext(bar.getContext()));
                                        var animation = (ActivityOptions) options.get(launchOptions.getParameterCount()==1 ? launchOptions.invoke(manager,bar.widget) : launchOptions.invoke(manager,bar.widget,new android.os.Bundle()));
                                        if (intent.isActivity()) {
                                            // Keep the widget's visible-host launch opt-in with the native animation.
                                            animation.setPendingIntentBackgroundActivityStartMode(
                                                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_IF_VISIBLE);
                                            selected = Pair.create(response.first, animation);
                                        } else {
                                            Object adapter = remoteAdapter.invoke(animation);
                                            nativeAnimation = adapter != null;
                                            if (nativeAnimation) registerAnimation.invoke(taskService.invoke(null),
                                                    intent.getCreatorPackage(), adapter, null);
                                        }
                                    } catch (ReflectiveOperationException | RuntimeException e) {
                                        nativeAnimation = false;
                                        Log.d("UtkaTS", "Using the widget launch transition", e);
                                    }
                                }
                                boolean launched = Boolean.TRUE.equals(start.invoke(null, source, intent, selected));
                                if (bar != null) bar.openedFromWidget = launched && nativeAnimation;
                                if (launched && nativeAnimation) Log.d("UtkaTS", "Google dock used the launcher widget transition");
                                return launched;
                            } catch (ReflectiveOperationException | RuntimeException e) {
                                Log.w("UtkaTS", "Google dock widget action could not launch", e);
                                return false;
                            }
                        });
                handler.invoke(host, proxy);
            } catch (ReflectiveOperationException | RuntimeException e) {
                Log.d("UtkaTS", "Using direct widget interactions", e);
            }
        }
    }

    private static final class SearchBar extends FrameLayout {
        private final ViewGroup hotseat;
        private final View shortcuts;
        private final int originalVisibility;
        private AppWidgetHostView widget;
        private final View fallback;
        private static final java.lang.reflect.Field VIEW_MODE = widgetViewMode();
        private boolean widgetReady;
        private final android.view.animation.Interpolator interpolator;
        private final Runnable returnToSearch = this::showSearch;
        private final Runnable checkHomeTransition = this::finishHomeReturn;
        private final Runnable abandonHomeTransition = this::abandonHomeReturn;
        private final Rect touchBounds = new Rect();
        private boolean allowSwipe;
        private boolean showingApps;
        private boolean returningToSearch;
        private boolean dragging;
        private boolean openedFromWidget;
        private boolean ownsGesture;
        private boolean homeReturnPending;
        private volatile long backWithoutDockIconUntil;
        private boolean homeReturnHandled;
        private boolean interruptedLaunch;
        private long launchClosingUntil;
        private long homeTransitionDeadline;
        private BooleanSupplier nativeCloseRunning;
        private float downX;
        private float downY;
        private int previousWidth;
        private int previousHeight;
        private View indicator;
        private float indicatorAlpha;
        private int indicatorAccessibility;
        private final android.view.ViewTreeObserver.OnPreDrawListener followHotseat = this::followHotseat;

        // ColorOS reapplies the workspace cell scale (e.g. 13/14) after a tap,
        // outside onLayout. Only normalize the content, leaving host animations intact.
        private void restoreDockScale(View target) {
            if (target == null) return;
            if (target.getScaleX() != 1f) target.setScaleX(1f);
            if (target.getScaleY() != 1f) target.setScaleY(1f);
        }

        private boolean followHotseat() {
            refreshWidgetVisibility();
            if (widgetReady && widget != null) {
                restoreDockScale(widget.getChildAt(0));
                blur.draw(widget);
            }
            if (getParent() != hotseat) {
                setVisibility(hotseat.getVisibility());
                setAlpha(hotseat.getAlpha());
                setTranslationX(hotseat.getTranslationX());
                setTranslationY(hotseat.getTranslationY());
                if (indicator != null) indicator.setAlpha(0f);
            }
            return true;
        }

        SearchBar(ViewGroup hotseat, View shortcuts) {
            super(shortcuts.getContext());
            this.hotseat = hotseat;
            this.shortcuts = shortcuts;
            originalVisibility = shortcuts.getVisibility();
            interpolator = AnimationUtils.loadInterpolator(getContext(), android.R.interpolator.fast_out_slow_in);
            var search = new android.widget.TextView(getContext());
            search.setText("Google");
            search.setContentDescription("Google Поиск");
            search.setTextSize(16);
            search.setGravity(android.view.Gravity.CENTER_VERTICAL);
            search.setPaddingRelative(dp(this, 16), 0, dp(this, 16), 0);
            boolean dark = (getResources().getConfiguration().uiMode & 0x30) == 0x20;
            search.setTextColor(dark ? 0xffe8eaed : 0xff303134);
            var background = new android.graphics.drawable.GradientDrawable();
            background.setColor(dark ? 0xff303134 : 0xfff1f3f4);
            background.setCornerRadius(dp(this, 28));
            search.setBackground(background);
            search.setOnClickListener(view -> {
                try {
                    getContext().startActivity(new Intent(Intent.ACTION_WEB_SEARCH)
                            .setPackage(LaunchRequest.GOOGLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                } catch (RuntimeException e) {
                    Log.w("UtkaTS", "Google dock fallback search unavailable", e);
                }
            });
            fallback = search;
            addView(fallback, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        }

        void attachWidget(AppWidgetHostView view) {
            if (widget != null) removeView(widget);
            widget = view;
            blur.bind(view);
            addView(view, 0, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
            widget.setVisibility(INVISIBLE);
            if (previousWidth > 0 && previousHeight > 0) updateWidgetSize();
            refreshWidgetVisibility();
        }

        private final DockBlur blur = new DockBlur();


        // This runs inside the LSPosed launcher hook, with a fallback for firmware without the field.
        @android.annotation.SuppressLint("SoonBlockedPrivateApi")
        private static java.lang.reflect.Field widgetViewMode() {
            try {
                var mode = AppWidgetHostView.class.getDeclaredField("mViewMode");
                mode.setAccessible(true);
                return mode;
            } catch (ReflectiveOperationException | RuntimeException e) {
                Log.w("UtkaTS", "Cannot inspect Google widget load state", e);
                return null;
            }
        }

        // Some providers publish a Glance root with only empty FrameLayouts.
        private static boolean hasContent(View v) {
            if (v.getVisibility() == GONE) return false;
            if (v instanceof android.widget.ImageView image && image.getDrawable()!=null) return true;
            if (v instanceof android.widget.TextView label && label.length()>0) return true;
            if (v instanceof ViewGroup group) {
                for (int i=0;i<group.getChildCount();i++) if(hasContent(group.getChildAt(i))) return true;
            }
            return false;
        }

        private void refreshWidgetVisibility() {
            if (widget == null) return;
            boolean ready = widget.getChildCount() > 0 && hasContent(widget.getChildAt(0));
            try {
                // AppWidgetHostView uses mode 1 for provider content and other modes for placeholders.
                if (VIEW_MODE != null) ready &= VIEW_MODE.getInt(widget) == 1;
            } catch (IllegalAccessException ignored) { }
            if (ready != widgetReady) {
                widgetReady = ready;
                fallback.setVisibility(ready ? GONE : VISIBLE);
                Log.i("UtkaTS", ready ? "Google dock received widget content" : "Google dock using fallback search");
            }
            if (widget.getVisibility() != (ready ? VISIBLE : INVISIBLE)) {
                widget.setVisibility(ready ? VISIBLE : INVISIBLE);
            }
        }

        boolean isSearchTouch(MotionEvent event) {
            if (event == null || !acceptsSearchTouch()) return false;
            getHitRect(touchBounds);
            return touchBounds.contains((int) event.getX(), (int) event.getY());
        }

        private boolean acceptsSearchTouch() {
            return !showingApps && !returningToSearch && getVisibility() == VISIBLE;
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                // Returning false gives the hotseat a chance to hit-test the app row.
                if (!acceptsSearchTouch()) return false;
                if (allowSwipe) {
                    ownsGesture = true;
                    downX = event.getX();
                    downY = event.getY();
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
            }
            boolean handled = super.dispatchTouchEvent(event);
            if (ownsGesture && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL
                    || action == MotionEvent.ACTION_DOWN && !handled)) {
                ownsGesture = false;
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
            }
            return handled;
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent event) {
            return handleSwipe(event) || super.onInterceptTouchEvent(event);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            return handleSwipe(event) || ownsGesture || super.onTouchEvent(event);
        }

        private boolean trackingReturn;
        private float returnX, returnY;

        // The search bar is invisible here. Let the hotseat cancel its child
        // only after a deliberate vertical move, preserving taps and drags.
        boolean interceptReturn(MotionEvent event) {
            if (!allowSwipe || !showingApps || dragging || event.getPointerCount() != 1) {
                trackingReturn = false;
                return false;
            }
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    deferReturn();
                    returnX = event.getX();
                    returnY = event.getY();
                    trackingReturn = returnX >= 0 && returnX < hotseat.getWidth()
                            && returnY >= 0 && returnY < hotseat.getHeight();
                    // Keep the launcher's pull-down notification gesture from
                    // stealing the stream before the hotseat sees the move.
                    if (trackingReturn && hotseat.getParent() != null)
                        hotseat.getParent().requestDisallowInterceptTouchEvent(true);
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (!trackingReturn) break;
                    float dy = event.getY() - returnY;
                    float dx = Math.abs(event.getX() - returnX);
                    int slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
                    if (dx > slop && dx >= Math.abs(dy)) trackingReturn = false;
                    if (trackingReturn && Math.abs(dy) > slop && Math.abs(dy) > dx) {
                        trackingReturn = false;
                        showSearch(dy > 0 ? 1 : -1);
                        return true;
                    }
                    break;
                default:
                    trackingReturn = false;
            }
            return false;
        }

        private boolean handleSwipe(MotionEvent event) {
            if (!ownsGesture || event.getActionMasked() != MotionEvent.ACTION_MOVE) return false;
            float delta = Math.abs(downY - event.getY());
            if (delta <= ViewConfiguration.get(getContext()).getScaledTouchSlop()
                    || delta <= Math.abs(event.getX() - downX)) return false;
            revealApps(event.getY() > downY ? 1 : -1);
            return true;
        }

        void revealApps() { revealApps(-1); }

        void revealApps(int direction) {
            if (!allowSwipe) return;
            if (!showingApps) {
                showingApps = true;
                returningToSearch = false;
                animate().cancel();
                shortcuts.animate().cancel();
                shortcuts.setVisibility(originalVisibility);
                shortcuts.setAlpha(0f);
                trackingReturn = false;
                shortcuts.setTranslationY(-direction * dp(this, 18));
                shortcuts.animate().alpha(1f).translationY(0f).setDuration(330)
                        .setInterpolator(interpolator).start();
                animate().setUpdateListener(frame -> blur.progress()).alpha(0f).translationY(direction * dp(this, 22)).setDuration(290)
                        .setInterpolator(interpolator).withEndAction(() -> {
                            if (showingApps) setVisibility(INVISIBLE);
                        }).start();
            }
            deferReturn();
        }

        void closeAfterDockLaunch() {
            clearHomeReturn();
            homeReturnHandled = false;
            launchClosingUntil = SystemClock.uptimeMillis() + DOCK_LAUNCH_DELAY_MS + SHOW_SEARCH_DURATION_MS;
            scheduleSearch(DOCK_LAUNCH_DELAY_MS);
            Log.d("UtkaTS", "Dock app launched; search return scheduled in 200 ms");
        }

        boolean hasVisibleDockIcons() {
            return shortcuts.getVisibility() == VISIBLE && shortcuts.getAlpha() >= 1f
                    && (getVisibility() != VISIBLE || getAlpha() == 0f);
        }

        void revealAppsForReturn(BooleanSupplier closeRunning) {
            if (homeReturnPending || homeReturnHandled) return;
            removeCallbacks(returnToSearch);
            homeReturnPending = true;
            long now = SystemClock.uptimeMillis();
            interruptedLaunch = now < launchClosingUntil;
            launchClosingUntil = 0;
            nativeCloseRunning = closeRunning;
            homeTransitionDeadline = now + CANCELLED_RETURN_TIMEOUT_MS;
            showingApps = true;
            returningToSearch = false;
            animate().cancel();
            shortcuts.animate().cancel();
            setVisibility(INVISIBLE);
            setAlpha(0f);
            setTranslationY(-dp(this, 22));
            shortcuts.setVisibility(originalVisibility);
            shortcuts.setAlpha(1f);
            shortcuts.setTranslationY(0f);
            postDelayed(abandonHomeTransition, CANCELLED_RETURN_TIMEOUT_MS);
            confirmHomeReturn();
        }

        void confirmHomeReturn() {
            if (!homeReturnPending || !hasWindowFocus()) return;
            removeCallbacks(checkHomeTransition);
            post(checkHomeTransition);
        }

        private void finishHomeReturn() {
            if (!homeReturnPending || !hasWindowFocus()) return;
            if (!interruptedLaunch && SystemClock.uptimeMillis() < homeTransitionDeadline
                    && nativeCloseRunning.getAsBoolean()) {
                postOnAnimation(checkHomeTransition);
                return;
            }
            long delay = interruptedLaunch ? IDLE_MS : HOME_RETURN_DELAY_MS;
            clearHomeReturn();
            homeReturnHandled = true;
            scheduleSearch(delay);
            Log.d("UtkaTS", "Home return confirmed; search return scheduled in " + delay + " ms");
        }

        private void abandonHomeReturn() {
            if (!homeReturnPending) return;
            if (hasWindowFocus()) {
                finishHomeReturn();
                return;
            }
            resetSearch();
            hotseat.requestLayout();
        }

        private void clearHomeReturn() {
            removeCallbacks(checkHomeTransition);
            removeCallbacks(abandonHomeTransition);
            homeReturnPending = false;
            nativeCloseRunning = null;
        }

        @Override
        public void onWindowFocusChanged(boolean hasFocus) {
            super.onWindowFocusChanged(hasFocus);
            if (hasFocus) {
                blur.resume();
                confirmHomeReturn();
                if (!showingApps && !openedFromWidget) refreshWidgetVisibility();
            }
        }

        void deferReturn() {
            clearHomeReturn();
            scheduleSearch(IDLE_MS);
        }

        private void scheduleSearch(long delay) {
            removeCallbacks(returnToSearch);
            if (!dragging) postDelayed(returnToSearch, delay);
        }

        void showSearch() { showSearch(getTranslationY() > 0 ? -1 : 1); }

        void showSearch(int direction) {
            removeCallbacks(returnToSearch);
            if (!showingApps) return;
            showingApps = false;
            returningToSearch = true;
            animate().cancel();
            shortcuts.animate().cancel();
            refreshWidgetVisibility();
            if (getVisibility() != VISIBLE) setTranslationY(-direction * dp(this, 22));
            setVisibility(VISIBLE);
            animate().setUpdateListener(frame -> blur.progress()).alpha(1f).translationY(0f).setDuration(SHOW_SEARCH_DURATION_MS)
                    .setInterpolator(interpolator).start();
            shortcuts.animate().alpha(0f).translationY(direction * dp(this, 18)).setDuration(SHOW_SEARCH_DURATION_MS)
                    .setInterpolator(interpolator).withEndAction(() -> {
                        if (!showingApps && getParent() == hotseat) {
                            returningToSearch = false;
                            shortcuts.setVisibility(INVISIBLE);
                            shortcuts.setAlpha(1f);
                            shortcuts.setTranslationY(0f);
                        }
                    }).start();
        }

        void setIndicator(View dots) {
            if (indicator != dots) {
                if (indicator != null) {
                    indicator.setAlpha(indicatorAlpha);
                    indicator.setImportantForAccessibility(indicatorAccessibility);
                }
                indicator = dots;
                if (dots != null) {
                    indicatorAlpha = dots.getAlpha();
                    indicatorAccessibility = dots.getImportantForAccessibility();
                }
            }
            if (dots != null) {
                dots.setAlpha(0f);
                dots.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            }
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if (widget != null) blur.bind(widget);
            getViewTreeObserver().addOnPreDrawListener(followHotseat);
        }

        @Override
        protected void onDetachedFromWindow() {
            blur.clear();
            getViewTreeObserver().removeOnPreDrawListener(followHotseat);
            super.onDetachedFromWindow();
        }

        void restore() {
            resetSearch();
            setIndicator(null);
            shortcuts.setVisibility(originalVisibility);
        }

        void resetSearch() {
            clearHomeReturn();
            homeReturnHandled = false;
            launchClosingUntil = 0;
            removeCallbacks(returnToSearch);
            showingApps = false;
            returningToSearch = false;
            dragging = false;
            openedFromWidget = false;
            animate().cancel();
            shortcuts.animate().cancel();
            setVisibility(VISIBLE);
            refreshWidgetVisibility();
            setAlpha(1f);
            setTranslationY(0f);
            shortcuts.setAlpha(1f);
            shortcuts.setTranslationY(0f);
        }

        @Override
        protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
            super.onSizeChanged(width, height, oldWidth, oldHeight);
            float density = getResources().getDisplayMetrics().density;
            int widthDp = Math.round(width / density);
            int heightDp = Math.round(height / density);
            if (widthDp <= 0 || heightDp <= 0 || (widthDp == previousWidth && heightDp == previousHeight)) return;
            previousWidth = widthDp;
            previousHeight = heightDp;
            updateWidgetSize();
        }

        private void updateWidgetSize() {
            if (widget == null) return;
            try {
                widget.updateAppWidgetSize(new android.os.Bundle(),
                        java.util.List.of(new android.util.SizeF(previousWidth, previousHeight)));
            } catch (RuntimeException e) {
                Log.w("UtkaTS", "Could not update Google dock widget size", e);
            }
        }

        void requestWidgetUpdate() {
            if (widget == null) return;
            try {
                AppWidgetManager manager = AppWidgetManager.getInstance(getContext());
                if (manager == null) return;
                var options = new android.os.Bundle();
                options.putLong(REFRESH_WIDGET, android.os.SystemClock.elapsedRealtime());
                manager.updateAppWidgetOptions(widget.getAppWidgetId(), options);
                Log.d("UtkaTS", "Requested fresh Google dock widget content");
            } catch (RuntimeException e) {
                Log.w("UtkaTS", "Could not refresh the Google dock widget", e);
            }
        }
    }
}
