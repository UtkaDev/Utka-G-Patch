package dev.utkats;

import android.content.Context;
import android.content.Intent;
import android.view.View;
import android.appwidget.AppWidgetHostView;
import android.widget.Toast;
import io.github.libxposed.api.XposedModule;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.WeakHashMap;

final class DockMenu {
    private static final String POPUP = "com.android.launcher3.popup.";
    private final ThreadLocal<Object[]> pending = new ThreadLocal<>();
    private final WeakHashMap<Object, Boolean> edits = new WeakHashMap<>();
    private final Constructor<?> widget, data;
    private final Object factory;
    private final Method action;
    private final java.lang.reflect.Field title;
    private final Method show;

    DockMenu(XposedModule module, ClassLoader loader) throws ReflectiveOperationException {
        Class<?> manager = loader.loadClass(POPUP+"PopupMenuManager");
        show = manager.getMethod("showForIcon", View.class);
        Method close = manager.getMethod("closeOpenPopup", boolean.class);
        Method build = loader.loadClass(POPUP+"model.ShortcutDataBuilder").getMethod("buildPopupData", View.class);
        widget = loader.loadClass("com.android.launcher3.model.data.LauncherAppWidgetInfo")
                .getConstructor(int.class, android.content.ComponentName.class);
        Class<?> shortcut = loader.loadClass(POPUP+"OplusBaseSystemShortcut$AppEdit");
        factory = loader.loadClass(POPUP+"OplusBaseSystemShortcut").getField("APP_EDIT").get(null);
        action = factory.getClass().getMethod("getShortcut", Context.class,
                loader.loadClass("com.android.launcher3.model.data.ItemInfo"), View.class);
        title = loader.loadClass(POPUP+"SystemShortcut").getDeclaredField("mLabelResId");
        title.setAccessible(true);
        data = constructor(build.getReturnType(),8);
        Method enabled = shortcut.getDeclaredMethod("isEnabled");
        Method click = shortcut.getDeclaredMethod("onClick",View.class);
        module.hook(enabled).setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain ->
                edits.containsKey(chain.getThisObject()) ? true : chain.proceed());
        module.hook(click).setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain -> {
            if (!edits.containsKey(chain.getThisObject())) return chain.proceed();
            Context context = ((View)chain.getArg(0)).getContext();
            close.invoke(null,true);
            edit(context);
            return null;
        });
        // The dock is not a workspace cell. Supply only its edit action to the
        // normal presenter so removal and resize never touch the launcher DB.
        module.hook(build).setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object[] request = pending.get();
            if (request!=null && chain.getArg(0)==request[0]) return request[1];
            return chain.proceed();
        });
    }

    private static Constructor<?> constructor(Class<?> type,int count) throws NoSuchMethodException {
        for (var c:type.getConstructors()) if (c.getParameterCount()==count) return c;
        throw new NoSuchMethodException(type.getName());
    }

    void open(AppWidgetHostView anchor, Context launcher) throws ReflectiveOperationException {
        var res = launcher.getResources();
        String pkg = launcher.getPackageName();
        int icon = res.getIdentifier("launcher_system_shortcut_ic_app_edit","drawable",pkg);
        int label = res.getIdentifier("edit_widget_panel_title","string",pkg);
        if (icon==0 || label==0) throw new IllegalStateException("Missing launcher edit resources");
        Object info = widget.newInstance(anchor.getAppWidgetId(),anchor.getAppWidgetInfo().provider);
        info.getClass().getMethod("setSpanXY",int.class,int.class).invoke(info,4,1);
        info.getClass().getField("container").setInt(info,-101); // LauncherSettings.Favorites.CONTAINER_HOTSEAT
        Object row = action.invoke(factory,launcher,info,anchor);
        title.setInt(row,label);
        edits.put(row,true);
        var actions = new ArrayList<Object>();
        actions.add(row);
        // ColorOS creates its own foreground drag preview only for the inline
        // search container. Keep the actual AppWidget in its existing host.
        Class<?> box = launcher.getClassLoader().loadClass(
                "com.android.launcher.bottomsearch.BottomSearchBoxContainerView");
        View target = (View)box.getConstructor(Context.class).newInstance(launcher);
        box.getMethod("setSearchBoxWidgetView",AppWidgetHostView.class).invoke(target,anchor);
        target.setId(res.getIdentifier("hotseat_inline_qsb","id",pkg));
        target.setTag(info);
        Object model = data.newInstance(info,target,new ArrayList<>(),actions,
                new ArrayList<>(),new ArrayList<>(),new ArrayList<>(),0);
        android.view.ViewGroup parent = (android.view.ViewGroup)anchor.getParent();
        target.setClickable(false);
        target.setLongClickable(false);
        target.measure(View.MeasureSpec.makeMeasureSpec(anchor.getWidth(), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(anchor.getHeight(), View.MeasureSpec.EXACTLY));
        target.layout(anchor.getLeft(),anchor.getTop(),anchor.getRight(),anchor.getBottom());
        Object previous = anchor.getTag();
        pending.set(new Object[]{target,model});
        boolean attached = false;
        try {
            anchor.setTag(info);
            parent.addView(target,0,new android.widget.FrameLayout.LayoutParams(-1,-1));
            Object popup = show.invoke(null,target);
            if (popup==null) return;
            android.widget.PopupWindow window = (android.widget.PopupWindow)
                    popup.getClass().getMethod("getMPopupListWindow").invoke(popup);
            if (window==null || !window.isShowing()) return;
            window.getContentView().addOnAttachStateChangeListener(new View.OnAttachStateChangeListener(){
                public void onViewAttachedToWindow(View v) {}
                public void onViewDetachedFromWindow(View v) {
                    v.removeOnAttachStateChangeListener(this);
                    parent.removeView(target);
                }
            });
            attached = true;
        } finally {
            pending.remove();
            anchor.setTag(previous);
            if (!attached) parent.removeView(target);
        }
    }

    private static void edit(Context c) {
        try {
            c.startActivity(new Intent("com.google.android.googlequicksearchbox.action.WIDGET_CUSTOMIZATION_SETTINGS")
                    .setPackage(LaunchRequest.GOOGLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException e) {
            Toast.makeText(c,"Настройки виджета Google недоступны",Toast.LENGTH_SHORT).show();
        }
    }

}
