package dev.utkats;

import android.util.Log;
import io.github.libxposed.api.XposedModule;

final class StockGoogleSearch {

    static void install(XposedModule module, ClassLoader loader, android.content.pm.ApplicationInfo google) throws ReflectiveOperationException {
        if(Safety.blocked(PatchSettings.TRANSLATE))return;
        var settings = new ProcessFlag(module, PatchSettings.TRANSLATE);
        try {
            ScrollTranslate.install(module, loader, google.sourceDir, settings);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w("UtkaTS", "Scroll to Translate implementation unavailable", e);
        }
        try {
            TranslationOverlay.install(module, loader, settings);
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w("UtkaTS", "Live translation capture exclusion unavailable", e);
        }
        Log.i("UtkaTS", "Stock Google Search hooks installed");
    }
}
