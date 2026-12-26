package dev.utkats;

import android.app.Activity;
import android.content.Context;
import android.widget.*;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import java.util.concurrent.TimeUnit;

final class Safety {
    private static final String DIR="/data/adb/utka-guard";
    private static final String RUN="sh "+DIR+"/guard.sh ";
    private static volatile boolean ready;
    private static String snapshot;
    private static long checked;
    private static final java.util.Set<String> initialized=new java.util.HashSet<>();

    static synchronized boolean first(String host) { return initialized.add(host); }
    static String code(String key) {
        return switch(key) {
            case PatchSettings.CTS -> "c";
            case PatchSettings.TRANSLATE -> "t";
            case PatchSettings.MONO_ICONS -> "i";
            case PatchSettings.GOOGLE_SANS -> "f";
            case PatchSettings.GOOGLE_DOCK -> "d";
            case PatchSettings.DOCK_SWIPE -> "w";
            case PatchSettings.DOCK_STACKED -> "s";
            case PatchSettings.PHONE_AUDIO -> "p";
            case "pixel" -> "a";
            default -> throw new IllegalArgumentException(key);
        };
    }
    static synchronized boolean blocked(String key) {
        long now=android.os.SystemClock.elapsedRealtime();
        if(snapshot==null || now-checked>1500) {
            snapshot=Platform.property("debug.utkagpatch.block");
            checked=now;
        }
        return "all".equals(snapshot)||snapshot.contains(code(key));
    }
    static boolean root(String cmd) {
        Process p=null;
        try {
            p=new ProcessBuilder("su","-c","nsenter -t 1 -m -- sh -c "+quote(cmd))
                .redirectOutput(ProcessBuilder.Redirect.to(new java.io.File("/dev/null")))
                .redirectErrorStream(true).start();
            p.getOutputStream().close();
            return p.waitFor(120,TimeUnit.SECONDS) && p.exitValue()==0;
        }catch(Exception e){
            if(e instanceof InterruptedException)Thread.currentThread().interrupt();
            return false;
        }finally{if(p!=null && p.isAlive())p.destroyForcibly();}
    }
    private static String quote(String s){return "'"+s.replace("'","'\"'\"'")+"'";}
    static synchronized boolean ensure(Context ctx) {
        if(ready)return true;
        String apk=quote(ctx.getApplicationInfo().sourceDir);
        ready=root("set -e;umask 077;mkdir -p "+DIR+";cd "+DIR+";"+
                "unzip -p "+apk+" assets/guard.sh > guard.new;sh -n guard.new;"+
                "test -s guard.new;mv guard.new guard.sh;if [ -f quick-share/restore ];then sh quick-share/restore;fi;"+
                "if [ -f /data/adb/utka-pixel-audio/active ];then "+
                "unzip -p "+apk+" assets/pixel/control.sh > control.new;sh -n control.new;"+
                "mv control.new /data/adb/utka-pixel-audio/control.sh;"+
                "/system/bin/sh /data/adb/utka-pixel-audio/control.sh status || :;fi;"+RUN+"install");
        return ready;
    }
    static boolean arm(Context ctx,String key) {
        String k=code(key);
        return ensure(ctx) && root("case $(getprop debug.utkagpatch.block) in all|*"+k+"*) exit 1;;esac;"+RUN+"arm "+k);
    }
    static void add(Activity a,LinearLayout content) {
        var b=new MaterialButton(a,null,com.google.android.material.R.attr.materialButtonOutlinedStyle);
        b.setText("Восстановление");
        b.setOnClickListener(v -> new MaterialAlertDialogBuilder(a)
            .setTitle("Безопасный запуск")
            .setMessage("Приостановить хуки и снять подмены шрифта и звуков. После смены режима перезагрузите устройство. Системные шрифты и звуки включаются заново вручную.")
            .setNegativeButton("Отмена",null)
            .setNeutralButton("Снять блокировки",(d,i)->change(a,b,false))
            .setPositiveButton("Безопасный режим",(d,i)->change(a,b,true)).show());
        content.addView(b);
    }
    private static void change(Activity a,MaterialButton button,boolean safe) {
        button.setEnabled(false);
        UtkaApplication.BACKGROUND.execute(()->{
            boolean ok=ensure(a)&&root(RUN+(safe?"safe":"clear"));
            if(ok && safe) PatchSettings.set(a,PatchSettings.GOOGLE_SANS,false);
            a.runOnUiThread(()->{
                if(a.isDestroyed())return;
                button.setEnabled(true);
                Toast.makeText(a,ok?"Перезагрузите устройство":"Ошибка восстановления. Проверьте root.",Toast.LENGTH_LONG).show();
                if(ok)a.recreate();
            });
        });
    }
}
