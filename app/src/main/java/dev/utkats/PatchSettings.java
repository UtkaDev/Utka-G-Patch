package dev.utkats;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.ContentObserver;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

public final class PatchSettings extends ContentProvider {
    private static final Uri URI = Uri.parse("content://dev.utkats.settings");
    static final String CTS = "cts";
    static final String GOOGLE_DOCK = "google_dock";
    static final String DOCK_SWIPE = "dock_swipe";
    static final String DOCK_STACKED = "dock_stacked";
    static final String TRANSLATE = "scroll_to_translate";
    static final String PHONE_AUDIO = "stock_phone_audio";
    static final String GOOGLE_SANS = "system_google_sans";
    static final String MONO_ICONS = "monochrome_status_icons";
    static final String[] EXPERIMENTS = {MONO_ICONS};
    static final String[] REMOTE_KEYS = {TRANSLATE, PHONE_AUDIO, GOOGLE_DOCK, DOCK_SWIPE, DOCK_STACKED,
            GOOGLE_SANS, QuickShare.KEY};

    private static android.content.SharedPreferences preferences(Context context) {
        return context.createDeviceProtectedStorageContext()
                .getSharedPreferences("patches", Context.MODE_PRIVATE);
    }

    static void migrate(Context context) {
        context.createDeviceProtectedStorageContext().moveSharedPreferencesFrom(context, "patches");
        preferences(context).edit().remove("phone_audio").remove("edge_to_edge").remove("transparent_bars").apply();
        if (local(context, DOCK_SWIPE) && local(context, DOCK_STACKED)) {
            set(context, DOCK_SWIPE, false);
        }
    }

    static void grantPhoneAccess(Context context) {
        try {
            context.grantUriPermission(StockPhoneAudio.PHONE, URI, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (IllegalArgumentException | SecurityException e) {
            Log.d("UtkaTS", "Google Phone settings access unavailable", e);
        }
    }

    static boolean local(Context context, String key) {
        return preferences(context).getBoolean(key, CTS.equals(key));
    }

    static boolean set(Context context, String key, boolean enabled) {
        var edit = preferences(context).edit().putBoolean(key, enabled);
        if (enabled && MONO_ICONS.equals(key)) {
            edit.putLong(key + "_generation", System.currentTimeMillis());
        }
        String otherMode = otherDockMode(key);
        if (enabled && otherMode != null) edit.putBoolean(otherMode, false);
        if (!edit.commit()) return false;
        if (!CTS.equals(key)) UtkaApplication.sync(context);
        context.getContentResolver().notifyChange(URI, null);
        return true;
    }

    static long experimentGeneration(Context context, String key) {
        return local(context, key) ? preferences(context).getLong(key + "_generation", 0) : 0;
    }

    static String otherDockMode(String key) {
        return switch (key) {
            case DOCK_SWIPE -> DOCK_STACKED;
            case DOCK_STACKED -> DOCK_SWIPE;
            default -> null;
        };
    }

    static void observe(Context context, Runnable refresh) {
        context.getContentResolver().registerContentObserver(URI, false,
                new ContentObserver(new Handler(Looper.getMainLooper())) {
                    @Override
                    public void onChange(boolean selfChange) {
                        refresh.run();
                    }
                });
    }

    static boolean read(Context context, String key) {
        Boolean value = readAvailable(context, key);
        return value == null ? CTS.equals(key) : value;
    }

    static Boolean readAvailable(Context context, String key) {
        try {
            Bundle result = context.getContentResolver().call(URI, "read", null, null);
            if (result != null) return result.getBoolean(key, CTS.equals(key));
        } catch (RuntimeException e) {
            Log.w("UtkaTS", "Patch settings unavailable", e);
        }
        return null;
    }

    static Long readMonochromeGeneration(Context context) {
        try {
            Bundle result = context.getContentResolver().call(URI, "read", null, null);
            return result == null || !result.containsKey(MONO_ICONS) ? null : result.getLong(MONO_ICONS);
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Override
    public android.content.res.AssetFileDescriptor openAssetFile(Uri uri,String mode)
            throws java.io.FileNotFoundException {
        String caller=getCallingPackage();
        String key=uri.getLastPathSegment();
        if(!"r".equals(mode) || key==null || !("/pixel/"+key).equals(uri.getPath())
                || !("com.oplus.camera".equals(caller) || "com.oplus.screenshot".equals(caller)
                || "com.android.nfc".equals(caller))
                || !java.util.Set.of("camera_click","VideoRecord","VideoStop","NFCSuccess","NFCFailure").contains(key)
                || android.provider.Settings.Global.getInt(getContext().getContentResolver(),"utka_pixel_sounds",0)!=1)
            throw new java.io.FileNotFoundException("Unavailable sound");
        var file=new java.io.File(PixelSounds.pack(getContext()),"ui/"+key+".ogg");
        var descriptor=android.os.ParcelFileDescriptor.open(file,android.os.ParcelFileDescriptor.MODE_READ_ONLY);
        return new android.content.res.AssetFileDescriptor(descriptor,0,descriptor.getStatSize());
    }

    @Override
    public boolean onCreate() { return true; }

    @Override
    public Bundle call(String method, String argument, Bundle extras) {
        if (!"read".equals(method)) throw new UnsupportedOperationException();
        String caller = getCallingPackage();
        if (!"com.android.systemui".equals(caller) && !LaunchRequest.GOOGLE.equals(caller)
                && !GoogleDock.host(caller) && !StockPhoneAudio.PHONE.equals(caller) && !QuickShare.GMS.equals(caller)) {
            throw new SecurityException("Patch settings are for the module's host packages");
        }
        Bundle result = new Bundle();
        result.putBoolean(QuickShare.KEY, local(getContext(), QuickShare.KEY));
        result.putBoolean(CTS, local(getContext(), CTS));
        result.putBoolean(TRANSLATE, local(getContext(), TRANSLATE));
        result.putBoolean(GOOGLE_DOCK, local(getContext(), GOOGLE_DOCK));
        result.putBoolean(DOCK_SWIPE, local(getContext(), DOCK_SWIPE));
        result.putBoolean(DOCK_STACKED, local(getContext(), DOCK_STACKED));
        result.putBoolean(PHONE_AUDIO, local(getContext(), PHONE_AUDIO));
        result.putBoolean(GOOGLE_SANS, local(getContext(), GOOGLE_SANS));
        if ("com.android.systemui".equals(caller)) {
            result.putLong(MONO_ICONS, experimentGeneration(getContext(), MONO_ICONS));
        }
        return result;
    }


    @Override
    public Cursor query(Uri uri, String[] columns, String selection, String[] args, String order) {
        throw new UnsupportedOperationException();
    }

    @Override
    public String getType(Uri uri) { return null; }

    @Override
    public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }

    @Override
    public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] args) {
        throw new UnsupportedOperationException();
    }
}
