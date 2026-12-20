package dev.utkats;

import android.appwidget.AppWidgetHostView;
import android.appwidget.AppWidgetManager;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.widget.ImageView;
import io.github.libxposed.api.XposedModule;
import java.io.File;
import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.FindClass;
import org.luckypray.dexkit.query.matchers.ClassMatcher;

final class DockBlur {
    private static final String TAG = "UtkaDock";
    private static final String KEY = "BACKGROUND_BLUR_SUPPORT";
    private static final String MARK = "dev.utkats.dock.blur";
    private static final String MODE = "BLUR_BACKGROUND_MODE";
    private AppWidgetHostView host;
    private ImageView back;
    private Drawable effect, background;
    private java.lang.reflect.Method setRadius;
    private int maxRadius, radius=-1, height;
    private boolean requested;
    private int backId;
    private final Runnable check = this::readModes;

    static void install(XposedModule module, ClassLoader loader, String apk) throws ReflectiveOperationException {
        System.load(new File(module.getModuleApplicationInfo().nativeLibraryDir,
                System.mapLibraryName("dexkit")).getAbsolutePath());
        try (var dex = DexKitBridge.create(apk)) {
            var classes = dex.findClass(FindClass.create().matcher(ClassMatcher.create()
                    .usingStrings(KEY, MODE)));
            if (classes.size()!=1) return;
            var provider=classes.get(0).getInstance(loader);
            var publisher=java.util.Arrays.stream(provider.getDeclaredMethods())
                    .filter(method -> method.getReturnType()==boolean.class && java.util.Arrays.equals(
                            method.getParameterTypes(),new Class<?>[]{int.class,Bundle.class,boolean.class}))
                    .findFirst().orElseThrow();
            for (var m : provider.getDeclaredMethods()) {
                if (m.getReturnType()!=boolean.class || !java.util.Arrays.equals(m.getParameterTypes(),
                        new Class<?>[]{Bundle.class,boolean.class,boolean.class})) continue;
                module.hook(m).setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain->{
                    if (chain.getArg(0) instanceof Bundle b && b.getBoolean(MARK) && b.getInt(KEY)==100) {
                        // Advertise blur to the host only. The RemoteViews renderer must
                        // still supply Google's own theme and background opacity.
                        boolean publishing=false;
                        for(var frame:Thread.currentThread().getStackTrace()){
                            if(provider.getName().equals(frame.getClassName())
                                    && publisher.getName().equals(frame.getMethodName())){
                                publishing=true;
                                break;
                            }
                        }
                        if(!publishing)return chain.proceed();
                        Object[] args=chain.getArgs().toArray();
                        args[2]=true;
                        return chain.proceed(args);
                    }
                    return chain.proceed();
                });
                Log.i(TAG,"Google widget blur capability hook installed");
            }
        }
    }

    void bind(AppWidgetHostView view) {
        clear();
        host=view;
        attempts=0;
        requestModes();
    }

    private int attempts;
    private long lastCheck;

    void resume(){
        if(host==null || requested || android.os.SystemClock.elapsedRealtime()-lastCheck<5000)return;
        attempts=0;
        host.removeCallbacks(check);
        host.post(check);
    }

    private void requestModes(){
        if(host==null)return;
        attempts++;
        lastCheck=android.os.SystemClock.elapsedRealtime();
        try {
            var manager=AppWidgetManager.getInstance(host.getContext());
            var options=new Bundle();
            options.putBoolean(MARK,true);
            options.putInt(KEY,100);
            options.putLong("dev.utkats.dock.bind",lastCheck);
            manager.updateAppWidgetOptions(host.getAppWidgetId(),options);
        } catch(RuntimeException e){Log.w(TAG,"Widget options unavailable",e);}
        host.removeCallbacks(check);
        host.postDelayed(check, Math.min(15000,600L << Math.min(5,attempts-1)));
    }

    // After a cold boot Google may publish its modes only after user unlock.
    private void readModes(){
        if(host==null)return;
        lastCheck=android.os.SystemClock.elapsedRealtime();
        try {
            var opts=AppWidgetManager.getInstance(host.getContext()).getAppWidgetOptions(host.getAppWidgetId());
            requested="AUTO_DETECT_AND_HIDE".equals(opts.getString(MODE))
                    && "BLUR_WITH_LIGHT_THEME".equals(opts.getString("LIGHT_BACKGROUND_RENDER_MODE"))
                    && "BLUR_WITH_DARK_THEME".equals(opts.getString("DARK_BACKGROUND_RENDER_MODE"));
            if(requested){
                Log.i(TAG,"Provider blur request confirmed");
                host.invalidate();
                return;
            }
        }catch(RuntimeException e){Log.w(TAG,"Widget modes unavailable",e);}
        if(attempts<9)requestModes();
    }

    void draw(AppWidgetHostView view){
        if(!requested || view==null || view!=host || view.getChildCount()==0)return;
        try {
            if(backId==0){
                var res=view.getChildAt(0).getResources();
                backId=res.getIdentifier("googleapp_search_widget_background","id",LaunchRequest.GOOGLE);
            }
            if(back==null || !back.isAttachedToWindow()){
                restore();
                back=view.findViewById(backId);
            }
            if(back==null || back.getHeight()==0)return;
            if(effect==null){
                var root=View.class.getMethod("getViewRootImpl").invoke(view);
                if(root==null)return;
                Drawable d=(Drawable)root.getClass().getMethod("createBackgroundBlurDrawable").invoke(root);
                var type=d.getClass();
                setRadius=type.getMethod("setBlurRadius",int.class);
                maxRadius=Math.round(16*view.getResources().getDisplayMetrics().density);
                background=back.getBackground();
                effect=d;
                Log.i(TAG,"Dock blur attached");
            }
            if(height!=back.getHeight()){
                height=back.getHeight();
                effect.getClass().getMethod("setCornerRadius",float.class).invoke(effect,height/2f);
            }
            // Google owns the image layers, their colors and transparency.
            if(back.getBackground()!=effect)back.setBackground(effect);
            progress();
        } catch(ReflectiveOperationException|RuntimeException|LinkageError e){
            Log.w(TAG,"Widget blur unsupported",e);
            clear();
        }
    }

    // SurfaceFlinger blur regions do not inherit the dock's animated view alpha.
    void progress(){
        if(effect==null)return;
        float opacity=1f;
        for(View v=back;v!=null;v=v.getParent() instanceof View parent ? parent : null){
            if(v.getVisibility()!=View.VISIBLE){opacity=0f;break;}
            opacity*=v.getAlpha();
        }
        opacity=Math.max(0f,Math.min(1f,opacity));
        int next=Math.round(maxRadius*opacity);
        try {
            if(next!=radius)setRadius.invoke(effect,radius=next);
            int alpha=Math.round(255*opacity);
            if(effect.getAlpha()!=alpha)effect.setAlpha(alpha);
        }catch(ReflectiveOperationException|RuntimeException e){
            Log.w(TAG,"Dock fade unavailable",e);
            clear();
        }
    }

    private void restore(){
        if(back!=null && effect!=null){
            effect.setAlpha(0);
            if(back.getBackground()==effect)back.setBackground(background);
        }
        back=null;effect=background=null;
        setRadius=null;radius=-1;height=0;
    }

    void clear(){
        if(host!=null)host.removeCallbacks(check);
        restore();
        host=null;requested=false;
    }
}
