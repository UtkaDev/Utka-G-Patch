package dev.utkats;

import android.app.Application;
import android.content.Context;
import android.util.Log;
import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;

public final class UtkaApplication extends Application implements XposedServiceHelper.OnServiceListener {
    static final String PREFERENCE_GROUP = "google_features";
    private static XposedService service;
    static final java.util.concurrent.ExecutorService BACKGROUND =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    static final java.util.List<String> REQUIRED_SCOPE = java.util.List.of(
            "com.android.systemui", LaunchRequest.GOOGLE, GoogleDock.LAUNCHER, StockPhoneAudio.PHONE, "system");

    @Override
    public void onCreate() {
        super.onCreate();
        if(!Diagnostics.optedIn(this) && Diagnostics.hasPreviousCapture(this)) Diagnostics.setOptIn(this,false);
        XposedServiceHelper.registerListener(this);
    }

    @Override
    public void onServiceBind(XposedService bound) {
        synchronized (UtkaApplication.class) {
            service = bound;
            sync(this);
        }
        BACKGROUND.execute(() -> {
            try {
                DexProfiles.prepare(this,bound.getRemotePreferences(PREFERENCE_GROUP));
            } catch (RuntimeException | LinkageError e) {
                Log.w("UtkaTS","Launcher profile sync unavailable",e);
            }
            if (Diagnostics.previouslyAuthorized(this) && missingScope(this).isEmpty()) {
                DiagnosticsService.ensureRunning(this);
            }
        });
    }

    static java.util.List<String> missingScope(Context context) {
        var missing = checkScope(context);
        return missing == null ? REQUIRED_SCOPE : missing;
    }

    // A missing binder can be temporary while LSPosed reconnects to this process.
    static synchronized java.util.List<String> checkScope(Context context) {
        var required = new java.util.ArrayList<>(REQUIRED_SCOPE);
        var home = context.getPackageManager().resolveActivity(
                new android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_HOME),0);
        if(home!=null && home.activityInfo!=null && GoogleDock.host(home.activityInfo.packageName)){
            required.set(required.indexOf(GoogleDock.LAUNCHER),home.activityInfo.packageName);
        }
        try {
            context.getPackageManager().getPackageInfo(StockPhoneAudio.PHONE, 0);
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
            required.remove(StockPhoneAudio.PHONE);
        }
        if (service == null) return null;
        try {
            var scope = service.getScope();
            return required.stream().filter(name -> !scope.contains(name)).toList();
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Override
    public void onServiceDied(XposedService dead) {
        synchronized (UtkaApplication.class) {
            if (service == dead) service = null;
        }
    }

    static synchronized void sync(Context context) {
        if (service == null) return;
        try {
            var prefs = service.getRemotePreferences(PREFERENCE_GROUP);
            var edit = prefs.edit();
            boolean changed = prefs.contains("quick_share");
            if (changed) edit.remove("quick_share");
            for (String key : PatchSettings.REMOTE_KEYS) {
                boolean value = PatchSettings.local(context, key);
                if (prefs.getBoolean(key, !value) == value) continue;
                edit.putBoolean(key, value);
                changed = true;
            }
            for (String key : PatchSettings.EXPERIMENTS) {
                long generation = PatchSettings.experimentGeneration(context, key);
                if (prefs.getLong(key, -1) == generation) continue;
                edit.putLong(key, generation);
                changed = true;
            }
            if (changed && edit.commit()) {
                Log.i("UtkaTS", "Google feature settings synchronized with LSPosed");
            }
        } catch (RuntimeException e) {
            Log.w("UtkaTS", "LSPosed settings synchronization unavailable", e);
        }
    }
}
