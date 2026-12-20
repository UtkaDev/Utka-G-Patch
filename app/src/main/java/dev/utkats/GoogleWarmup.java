package dev.utkats;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.IBinder;
import android.util.Log;

final class GoogleWarmup {
    private static final String TAG = "UtkaTS";
    private final String process;
    private final String action;
    private final ComponentName component;
    private long lastBind;
    private static final long CONNECTION_TIMEOUT_MS = 4_000;
    private final Handler handler;
    private WarmConnection active;
    private Context application;
    private boolean enabled;
    private long reconnectDelay = 500;
    private final Runnable reconnect = () -> {
        if (enabled && application != null) connect(application);
    };

    GoogleWarmup(Handler handler, boolean search) {
        process = LaunchRequest.GOOGLE + (search ? ":search" : ":googleapp");
        action = search ? "com.google.android.ssb.action.SSB_SERVICE"
                : "com.google.android.apps.gsa.publicsearch.IPublicSearchService";
        component = new ComponentName(LaunchRequest.GOOGLE, search
                ? "com.google.android.ssb.service.SsbService"
                : "com.google.android.apps.gsa.publicsearch.classicless.ClassicLessPublicSearchService");
        this.handler = handler;
    }

    void prepare(Context context) {
        application = context.getApplicationContext();
        enabled = true;
        connect(context);
    }

    // A fresh bind lets ColorOS thaw the UID during the gesture, before voice invocation.
    void refresh() {
        if (!enabled || application == null || android.os.SystemClock.elapsedRealtime() - lastBind < 10000) return;
        WarmConnection previous = active;
        active = null;
        if (connect(application) == null) active = previous;
        else if (previous != null) previous.disconnect();
    }

    void release() {
        enabled = false;
        handler.removeCallbacks(reconnect);
        if (active != null) active.disconnect();
    }

    private WarmConnection connect(Context context) {
        if (active != null) return active;
        try {
            var service = context.getPackageManager().getServiceInfo(component, 0);
            if (!service.exported || !process.equals(service.processName)) return null;
            // SystemUI owns the binding so Google survives ordinary idle process cleanup.
            var connection = new WarmConnection(context);
            int flags = Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT | Context.BIND_NOT_FOREGROUND;
            if (context.bindService(new Intent(action).setComponent(component), connection, flags)) {
                active = connection;
                lastBind = android.os.SystemClock.elapsedRealtime();
                Log.d(TAG, "Requested the Google overlay process for background warmup");
                handler.postDelayed(connection.timeout, CONNECTION_TIMEOUT_MS);
                return connection;
            }
            connection.disconnect();
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            Log.d(TAG, "Google background warmup unavailable", e);
        }
        return null;
    }

    private final class WarmConnection implements ServiceConnection {
        private final Context context;
        private final Runnable timeout = this::disconnect;

        WarmConnection(Context context) {
            this.context = context;
        }

        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            reconnectDelay = 500;
            handler.removeCallbacks(timeout);
            Log.d(TAG, process + " bound to SystemUI");
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            handler.postDelayed(timeout, CONNECTION_TIMEOUT_MS);
        }

        @Override
        public void onBindingDied(ComponentName name) {
            disconnect();
        }

        @Override
        public void onNullBinding(ComponentName name) {
            disconnect();
        }

        private void disconnect() {
            if (active == this) active = null;
            handler.removeCallbacks(timeout);
            try {
                context.unbindService(this);
            } catch (IllegalArgumentException e) {
                Log.d(TAG, "Google warmup connection was already released");
            }
            if (enabled && active == null) retryConnection();
        }

    }

    private void retryConnection() {
        if (!enabled || handler.hasCallbacks(reconnect)) return;
        handler.postDelayed(reconnect, reconnectDelay);
        reconnectDelay = Math.min(30_000, reconnectDelay * 2);
    }
}
