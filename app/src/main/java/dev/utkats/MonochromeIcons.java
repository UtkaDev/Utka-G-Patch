package dev.utkats;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.app.Notification;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.graphics.drawable.AdaptiveIconDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.os.Process;
import android.service.notification.StatusBarNotification;
import android.util.Log;
import android.util.SparseArray;
import android.view.View;
import android.widget.ImageView;
import io.github.libxposed.api.XposedModule;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.WeakHashMap;

final class MonochromeIcons {
    private static final String TAG = "UtkaTS";
    private static final String EXTERA = "com.exteragram.messenger";
    private boolean exteraReported;
    private final Experiment experiment;
    private final Method entryIcons;
    private final Method entryNotification;
    private final Method statusIconView;
    private final Method getDescriptor;
    private final Method setDescriptor;
    private final Method updateDrawable;
    private final Method setColorable;
    private final Method copyDescriptor;
    private final Method loadForUser;
    private final Method notificationUser;
    private final Field icon;
    private final Field preloadedIcon;
    private final Field colorable;
    private final Method grayscale;
    private final Method systemTint;
    private final Method staticColor;
    private final Method getStaticColor;
    private final Field tintAreas;
    private final Field iconTint;
    private final WeakHashMap<View, StatusBarNotification> icons = new WeakHashMap<>();
    private final java.util.Map<View, Original> originals =
            java.util.Collections.synchronizedMap(new WeakHashMap<>());
    private final SparseArray<Object> dispatchers = new SparseArray<>();
    private final Set<String> loggedIconSources = new HashSet<>();
    private final Set<String> loggedIconConversions = new HashSet<>();
    private final Set<String> loggedIconFallbacks = new HashSet<>();
    private final Set<String> loggedSystemPackages = new HashSet<>();
    private Context context;
    private boolean enabled;
    private boolean reported;

    private record Original(Object stock, Object replacement, boolean colorable, int color, ColorStateList tint) { }

    static void install(XposedModule module, ClassLoader loader) {
        try {
            new MonochromeIcons(module, loader).hook(module, loader);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w(TAG, "Monochrome status icons rolled back: unsupported SystemUI", e);
        }
    }

    private MonochromeIcons(XposedModule module, ClassLoader loader) throws ReflectiveOperationException {
        String statusbar = "com.android.systemui.statusbar.";
        Class<?> entry = Platform.resolve(loader,statusbar + "notification.collection.NotificationEntry");
        Class<?> view = Platform.resolve(loader,statusbar + "StatusBarIconView");
        entryIcons = entry.getMethod("getIcons");
        entryNotification = entry.getMethod("getSbn");
        statusIconView = entryIcons.getReturnType().getMethod("getStatusBarIcon");
        getDescriptor = view.getMethod("getStatusBarIcon");
        Class<?> descriptor = getDescriptor.getReturnType();
        setDescriptor = view.getMethod("set", descriptor);
        updateDrawable = Members.find(view,"updateDrawable",boolean.class);
        updateDrawable.setAccessible(true);
        setColorable = view.getMethod("setIsIconColorable", boolean.class);
        copyDescriptor = descriptor.getMethod("clone");
        loadForUser = Icon.class.getMethod("loadDrawableAsUser", Context.class, int.class);
        notificationUser = StatusBarNotification.class.getMethod("getUserId");
        icon = field(descriptor, "icon");
        preloadedIcon = field(descriptor, "preloadedIcon");
        colorable = field(view, "mIsIconColorable");
        var util = Platform.resolve(loader,"com.oplus.systemui.utils.OplusContrastColorUtil");
        grayscale = Platform.resolve(loader,"com.oplus.systemui.statusbar.notification.util.OpNotificationUtils")
                .getDeclaredMethod("isGrayscaleOplus", ImageView.class, util, Notification.class, Boolean.class);
        Class<?> dispatcher = Platform.resolve(loader,statusbar + "phone.DarkIconDispatcherImpl");
        tintAreas = field(dispatcher, "mTintAreas");
        iconTint = field(dispatcher, "mIconTint");
        systemTint = loader.loadClass("com.android.systemui.plugins.DarkIconDispatcher")
                .getMethod("getTint", Collection.class, View.class, int.class);
        staticColor = view.getMethod("setStaticDrawableColor", int.class);
        getStaticColor = view.getMethod("getStaticDrawableColor");
        experiment = new Experiment(module, PatchSettings.MONO_ICONS, this::refresh);
    }

    private void hook(XposedModule module, ClassLoader loader) throws ReflectiveOperationException {
        Class<?> manager = Platform.resolve(loader,"com.android.systemui.statusbar.notification.icon.IconManager");
        Class<?> entry = entryIcons.getDeclaringClass();
        Method create = Members.find(manager,"createIcons", entry);
        Method update = Members.find(manager,"updateIcons", entry, boolean.class);
        Class<?> dispatcher = tintAreas.getDeclaringClass();
        var createDispatcher = dispatcher.getDeclaredConstructor(int.class, Context.class,
                loader.loadClass("com.android.systemui.statusbar.phone.LightBarTransitionsController$Factory"),
                loader.loadClass("com.android.systemui.dump.DumpManager"),
                loader.loadClass("com.android.systemui.statusbar.phone.OplusDarkIconDispatcherEx"));
        // R8 renumbers applyIconTint across SystemUI builds. Match the signature too.
        var tintCallbacks = new java.util.ArrayList<Method>();
        for (Method m : dispatcher.getDeclaredMethods()) {
            if (java.lang.reflect.Modifier.isStatic(m.getModifiers()) || m.getReturnType()!=void.class) continue;
            if (m.getParameterCount()==0 && m.getName().matches("applyIconTint([$][0-9]+)?")) {
                tintCallbacks.add(m);
            }
        }
        if (tintCallbacks.isEmpty()) {
            for (Method m : dispatcher.getDeclaredMethods()) {
                if (java.lang.reflect.Modifier.isStatic(m.getModifiers()) || m.getReturnType()!=void.class
                        || m.getParameterCount()!=1) continue;
                Class<?> arg = m.getParameterTypes()[0];
                if ((m.getName().equals("applyDarkIntensity") && arg==float.class)
                        || (m.getName().equals("setIconsDarkArea") && Collection.class.isAssignableFrom(arg))) {
                    tintCallbacks.add(m);
                }
            }
        }
        Class<?> stockController = Platform.resolve(loader,
                "com.oplus.systemui.statusbar.phone.StatusBarIconControllerExImpl");
        Class<?> iconView = getDescriptor.getDeclaringClass();
        Method wrap = Members.variant(stockController, "updateStatusBarIconDrawable",
                new Class<?>[]{boolean.class, Drawable.class, iconView, StatusBarNotification.class},
                new Class<?>[]{Drawable.class, iconView, StatusBarNotification.class});
        boolean roundJob = wrap.getParameterCount() == 4;
        int viewIndex = roundJob ? 2 : 1;
        var hooks = new java.util.ArrayList<XposedModule.HookHandle>();
        try {
            // ColorOS's launcher-icon wrapper can finish after our small icon has been installed.
            hooks.add(module.hook(wrap).setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain -> {
                if (originals.containsKey(chain.getArg(viewIndex))) return false;
                return chain.proceed();
            }));
            try {
                // Block the final UI callback only while this view carries our mask.
                String suffix = roundJob ? "$scheduleRoundRectIconJob$job$1$1" : "$updateStatusBarIconDrawable$1$1";
                Class<?> deferred = loader.loadClass(stockController.getName() + suffix);
                var finishWrap = deferred.getDeclaredMethod("invokeSuspend", Object.class);
                Field wrapTarget = field(deferred, roundJob ? "$iconView" : "$statusBarIconView");
                Object completed = loader.loadClass("kotlin.Unit").getField("INSTANCE").get(null);
                hooks.add(module.hook(finishWrap).setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain -> {
                    if (originals.containsKey(wrapTarget.get(chain.getThisObject()))) return completed;
                    return chain.proceed();
                }));
            } catch (ReflectiveOperationException | LinkageError missing) {
                Log.i(TAG, "ExteraTest: no deferred ColorOS wrapper, tracking icon updates");
            }
            if (roundJob) {
                Method classify = Members.find(stockController,"updateStatusBarIconGrayScale",
                        Drawable.class, iconView, StatusBarNotification.class);
                hooks.add(module.hook(classify).setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain -> {
                    if (!(chain.getArg(1) instanceof View target) || !originals.containsKey(target))
                        return chain.proceed();
                    // SystemUI 17.99 also checks the app-icon policy even for a
                    // grayscale drawable. Mirror the two writes for our masks.
                    int tag = target.getResources().getIdentifier("icon_is_grayscale", "id", "com.android.systemui");
                    if (tag != 0) target.setTag(tag, Boolean.TRUE);
                    setColorable.invoke(target, true);
                    return null;
                }));
            }
            Log.i(TAG, "ExteraTest: wrapper=" + wrap.getParameterCount() + " viewIndex=" + viewIndex);
            hooks.add(module.hook(grayscale).setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain -> {
                if (chain.getArg(0) instanceof View view && originals.containsKey(view)) return true;
                return chain.proceed();
            }));
            hooks.add(module.hook(createDispatcher).setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object result = chain.proceed();
                dispatchers.put((int) chain.getArg(0), chain.getThisObject());
                return result;
            }));
            Log.i(TAG, "ExteraTest: tint callbacks=" + tintCallbacks);
            for (Method dispatch : tintCallbacks) hooks.add(module.hook(dispatch).setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object result = chain.proceed();
                try {
                    for (View view : patchedViews()) updateTint((ImageView) view);
                } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                    rollback(e);
                }
                return result;
            }));
            hooks.add(module.hook(create).setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object result = chain.proceed();
                track(chain.getArg(0));
                return result;
            }));
            hooks.add(module.hook(update).setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object result = chain.proceed();
                track(chain.getArg(0));
                return result;
            }));
        } catch (RuntimeException | LinkageError e) {
            for (var hook : hooks) hook.unhook();
            throw e;
        }
        Log.i(TAG, "Monochrome status bar icon hooks installed");
    }

    private void track(Object entry) {
        try {
            Object pack = entryIcons.invoke(entry);
            if (!(statusIconView.invoke(pack) instanceof View view)) return;
            if (context == null) {
                context = view.getContext().getApplicationContext();
                enabled = experiment.enabled(context);
            }
            var notification = (StatusBarNotification) entryNotification.invoke(entry);
            icons.put(view, notification);
            if (notification != null && isSystemNotification(context, notification)
                    && loggedSystemPackages.add(notification.getPackageName())) {
                Log.i(TAG, "Tracking system notification package=" + notification.getPackageName()
                        + " uid=" + notification.getUid());
            }
            if (enabled) apply(view, notification);
            else restore(view);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            rollback(e);
        }
    }

    private void refresh() {
        if (context == null) return;
        try {
            enabled = experiment.enabled(context);
            if (enabled) {
                for (var entry : icons.entrySet()) apply(entry.getKey(), entry.getValue());
            } else {
                restoreAll();
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            rollback(e);
        }
    }

    private void apply(View view, StatusBarNotification notification) throws ReflectiveOperationException {
        if (notification == null) return;
        Object current = getDescriptor.invoke(view);
        if (current == null) return;
        Original previous = originals.get(view);
        if (previous != null && current == previous.replacement()) {
            if (EXTERA.equals(notification.getPackageName())) updateTint((ImageView) view);
            return;
        }
        Icon small = null;
        try {
            small = notificationIcon(view.getContext(), notification);
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "Could not normalize the status icon for " + notification.getPackageName(), e);
        }
        if (small == null) {
            String packageName = notification.getPackageName();
            if (loggedIconFallbacks.add(packageName)) {
                Log.w(TAG, "No usable monochrome notification icon for " + packageName
                        + "; keeping the ColorOS icon");
            }
            restore(view);
            return;
        }
        boolean wasColorable = previous == null ? colorable.getBoolean(view) : previous.colorable();
        int oldColor = previous == null ? (int) getStaticColor.invoke(view) : previous.color();
        ColorStateList oldTint = previous == null ? ((ImageView) view).getImageTintList() : previous.tint();
        Object replacement = copyDescriptor.invoke(current);
        icon.set(replacement, small);
        preloadedIcon.set(replacement, null);
        originals.put(view, new Original(current, replacement, wasColorable, oldColor, oldTint));
        boolean success = Boolean.TRUE.equals(setDescriptor.invoke(view, replacement));
        originals.put(view, new Original(current, getDescriptor.invoke(view), wasColorable, oldColor, oldTint));
        if (!success || !Boolean.TRUE.equals(updateDrawable.invoke(view, true))) {
            restore(view);
            return;
        }
        setColorable.invoke(view, true);
        updateTint((ImageView) view);
        if (EXTERA.equals(notification.getPackageName())) {
            // OEM decoration can arrive after the initial descriptor update.
            Original installed = originals.get(view);
            Icon mask = small;
            view.postDelayed(() -> {
                if (!enabled || !view.isAttachedToWindow() || originals.get(view) != installed
                        || !EXTERA.equals(icons.get(view) == null ? null : icons.get(view).getPackageName())) return;
                try {
                    if (getDescriptor.invoke(view) != installed.replacement()) return;
                    ImageView image = (ImageView) view;
                    image.setImageIcon(mask);
                    updateTint(image);
                    if (!exteraReported) {
                        exteraReported = true;
                        Log.i(TAG, "ExteraTest: status mask reapplied, tint=" + (image.getImageTintList() != null));
                    }
                } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                    Log.w(TAG, "ExteraTest: delayed tint skipped", error);
                }
            }, 350);
        }
        if (loggedIconConversions.add(notification.getPackageName())) {
            Log.i(TAG, "Monochrome notification icon converted for " + notification.getPackageName());
        }
        if (!view.isAttachedToWindow()) view.post(() -> {
            if (!originals.containsKey(view)) return;
            try {
                updateTint((ImageView) view);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                rollback(e);
            }
        });
        if (!reported) {
            reported = true;
            Log.i(TAG, "Monochrome small notification icons active in the status bar");
        }
    }

    private Icon notificationIcon(Context context, StatusBarNotification event) throws ReflectiveOperationException {
        if (EXTERA.equals(event.getPackageName())) {
            try {
                var resources = context.getPackageManager().getResourcesForApplication(EXTERA);
                int id = resources.getIdentifier("notification", "drawable", EXTERA);
                if (id != 0) {
                    Icon mask = alphaMask(resources.getDrawable(id, null), context, false);
                    if (mask != null) {
                        if (loggedIconSources.add(EXTERA)) Log.i(TAG, "ExteraTest: drawable/notification selected");
                        return mask;
                    }
                }
                if (loggedIconFallbacks.add("extera-resource")) Log.w(TAG, "ExteraTest: missing glyph, using notification");
            } catch (PackageManager.NameNotFoundException | RuntimeException | LinkageError error) {
                if (loggedIconFallbacks.add("extera-resource")) Log.w(TAG, "ExteraTest: using fallback", error);
            }
        }
        var notification = event.getNotification();
        // ColorOS can replace getSmallIcon() with the launcher icon. It saves the
        // app's actual small icon in this extra before performing that replacement.
        Icon original = notification.extras == null ? null
                : notification.extras.getParcelable("oplus_small_icon", Icon.class);
        Icon source = original != null ? original : notification.getSmallIcon();
        if (source == null) return null;
        // ColorOS DownloadProvider posts its launcher tile even for completed
        // downloads. Keep real notification resources on other ROMs intact.
        boolean launcherTile = false;
        if (source.getType() == Icon.TYPE_RESOURCE && event.getPackageName().equals(source.getResPackage())) {
            try {
                var resources = context.getPackageManager().getResourcesForApplication(source.getResPackage());
                launcherTile = "mipmap".equals(resources.getResourceTypeName(source.getResId()))
                        || resources.getResourceEntryName(source.getResId()).startsWith("ic_launcher");
            } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {}
        }
        if (launcherTile && "com.android.providers.downloads".equals(event.getPackageName())) {
            int glyph = "complete".equals(notification.getChannelId())
                    ? android.R.drawable.stat_sys_download_done : android.R.drawable.stat_sys_download;
            return alphaMask(context.getDrawable(glyph), context, false);
        }
        boolean system = isSystemNotification(context, event);
        if (loggedIconSources.add(event.getPackageName())) {
            Log.i(TAG, "Preparing notification icon package=" + event.getPackageName()
                    + " system=" + system + " oplusOriginal=" + (original != null)
                    + " source=" + source);
        }
        var image = (Drawable) loadForUser.invoke(source, context, notificationUser.invoke(event));
        if (image == null) return null;
        if (image instanceof AdaptiveIconDrawable adaptive) {
            image = adaptive.getMonochrome() == null ? adaptive.getForeground() : adaptive.getMonochrome();
            if (image == null) return null;
        }
        String owner = source.getType() == Icon.TYPE_RESOURCE ? source.getResPackage() : event.getPackageName();
        boolean vendor = isColorOs(owner) || isColorOs(event.getPackageName()) || (system && launcherTile);
        Icon mask = alphaMask(image, context, system && !vendor, vendor);
        if (mask != null || !vendor) return mask;
        // A notification can use a flat launcher tile with no separable foreground.
        // Prefer the package's own monochrome layer to a solid tinted square.
        try {
            Drawable app = context.getPackageManager().getApplicationIcon(event.getPackageName());
            if (app instanceof AdaptiveIconDrawable adaptive) {
                Drawable glyph = adaptive.getMonochrome();
                if (glyph == null) glyph = adaptive.getForeground();
                if (glyph != null) return alphaMask(glyph, context, false, true);
            }
        } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {}
        return null;
    }

    private static boolean isColorOs(String pkg) {
        return pkg != null && (pkg.startsWith("com.oplus.") || pkg.startsWith("com.coloros.")
                || pkg.startsWith("com.heytap.") || pkg.startsWith("com.oppo.")
                || pkg.startsWith("com.realme.") || pkg.startsWith("com.oneplus."));
    }

    private static boolean isSystemNotification(Context context, StatusBarNotification event) {
        if (event.getUid() % 100_000 < Process.FIRST_APPLICATION_UID) return true;
        try {
            int flags = context.getPackageManager().getApplicationInfo(event.getPackageName(), 0).flags;
            return (flags & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0;
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            return false;
        }
    }

    private static Icon alphaMask(Drawable source, Context context, boolean allowDenseGlyph) {
        return alphaMask(source, context, allowDenseGlyph, false);
    }

    private static Icon alphaMask(Drawable source, Context context, boolean allowDenseGlyph, boolean vendor) {
        int size = Math.max(32, Math.min(96, Math.round(24 * context.getResources().getDisplayMetrics().density)));
        Bitmap bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Rect previous = new Rect(source.getBounds());
        try {
            int width = Math.max(1, source.getIntrinsicWidth());
            int height = Math.max(1, source.getIntrinsicHeight());
            float scale = (float) size / Math.max(width, height);
            int w = Math.round(width * scale);
            int h = Math.round(height * scale);
            int left = (size - w) / 2;
            int top = (size - h) / 2;
            source.setBounds(left, top, left + w, top + h);
            source.draw(new Canvas(bitmap));
        } finally {
            source.setBounds(previous);
        }
        int[] pixels = new int[size * size];
        bitmap.getPixels(pixels, 0, size, 0, 0, size, size);
        Rect ink = new Rect(size, size, 0, 0);
        int opaque = 0;
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                int alpha = pixels[y * size + x] >>> 24;
                if (alpha >= 32) {
                    ink.left = Math.min(ink.left, x);
                    ink.top = Math.min(ink.top, y);
                    ink.right = Math.max(ink.right, x + 1);
                    ink.bottom = Math.max(ink.bottom, y + 1);
                }
                if (alpha >= 224) opaque++;
            }
        }
        if (vendor && !ink.isEmpty() && opaque >= 0.74f * ink.width() * ink.height()
                && Math.min(ink.width(), ink.height()) >= 0.78f * Math.max(ink.width(), ink.height())) {
            int[] glyph = ColorOsGlyph.extract(pixels, size, ink.left, ink.top, ink.right, ink.bottom);
            if (glyph != null) {
                bitmap.setPixels(glyph, 0, size, 0, 0, size, size);
                ink.setEmpty();
                for (int i = 0; i < glyph.length; i++) {
                    if ((glyph[i] >>> 24) >= 32) ink.union(i % size, i / size, i % size + 1, i / size + 1);
                }
                opaque = 0;
            } else if (opaque > 0.87f * ink.width() * ink.height()) {
                bitmap.recycle();
                return null;
            }
        }
        if (ink.isEmpty() || (!allowDenseGlyph && opaque >= 0.92f * ink.width() * ink.height())) {
            bitmap.recycle();
            return null;
        }
        ink.inset(-1, -1);
        if (!ink.intersect(0, 0, size, size)) { bitmap.recycle(); return null; }
        float scale = 0.82f * size / Math.max(ink.width(), ink.height());
        float halfWidth = ink.width() * scale / 2;
        float halfHeight = ink.height() * scale / 2;
        float center = size / 2f;
        Bitmap mask = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(mask);
        canvas.drawBitmap(bitmap, ink, new android.graphics.RectF(center - halfWidth, center - halfHeight,
                center + halfWidth, center + halfHeight), new Paint(Paint.FILTER_BITMAP_FLAG));
        canvas.drawColor(Color.WHITE, PorterDuff.Mode.SRC_IN);
        bitmap.recycle();
        return Icon.createWithBitmap(mask);
    }

    private void restore(View view) throws ReflectiveOperationException {
        Original original = originals.remove(view);
        if (original == null) return;
        if (getDescriptor.invoke(view) == original.replacement()) {
            setDescriptor.invoke(view, original.stock());
            updateDrawable.invoke(view, true);
        }
        setColorable.invoke(view, original.colorable());
        staticColor.invoke(view, original.color());
        ((ImageView) view).setImageTintList(original.tint());
    }

    private void updateTint(ImageView view) throws ReflectiveOperationException {
        var display = view.getDisplay();
        if (display == null) return;
        Object dispatcher = dispatchers.get(display.getDisplayId());
        if (dispatcher == null) {
            int originalTint = (int) getStaticColor.invoke(view);
            if (Color.alpha(originalTint)!=0) view.setImageTintList(ColorStateList.valueOf(originalTint));
            return;
        }
        int tint = (int) systemTint.invoke(null, tintAreas.get(dispatcher), view, iconTint.getInt(dispatcher));
        setColorable.invoke(view, true);
        staticColor.invoke(view, tint);
        view.setImageTintList(ColorStateList.valueOf(tint));
    }

    private java.util.List<View> patchedViews() {
        synchronized (originals) {
            return new java.util.ArrayList<>(originals.keySet());
        }
    }

    private void restoreAll() {
        for (var view : patchedViews()) {
            try {
                restore(view);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                Log.w(TAG, "Could not restore one status icon", e);
            }
        }
        reported = false;
    }

    private void rollback(Throwable cause) {
        enabled = false;
        experiment.failed(cause);
        restoreAll();
    }

    private static Field field(Class<?> owner, String name) throws ReflectiveOperationException {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
