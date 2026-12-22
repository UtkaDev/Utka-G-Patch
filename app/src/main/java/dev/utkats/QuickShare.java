package dev.utkats;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.util.Log;
import android.widget.LinearLayout;
import android.widget.Toast;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import io.github.libxposed.api.XposedModule;
import java.io.File;
import java.util.LinkedHashSet;
import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.FindMethod;
import org.luckypray.dexkit.query.matchers.MethodMatcher;

final class QuickShare {
    static final String GMS = "com.google.android.gms";
    static final String KEY = "quick_share";
    private static final String ACTION = GMS + ".settings.SHARING";
    private static final String PREFIX = GMS + ".nearby.sharing.";
    private static final String STATE = "/data/adb/utka-guard/quick-share";
    private static final String RESTORE = "if [ -f " + STATE + "/restore ]; then sh " + STATE + "/restore; fi";
    private static final String FLAG = "sharing_supports_latchsky";

    static void installHook(XposedModule module, ClassLoader loader, String apk) {
        try {
            var setting = new ProcessFlag(module, KEY);
            System.load(new File(module.getModuleApplicationInfo().nativeLibraryDir,
                    System.mapLibraryName("dexkit")).getAbsolutePath());
            try (var dex = DexKitBridge.create(apk)) {
                var methods = dex.findMethod(FindMethod.create().matcher(MethodMatcher.create()
                        .returnType(boolean.class).paramCount(0).usingStrings(FLAG)));
                if (methods.size() != 1) return;
                var method = methods.get(0).getMethodInstance(loader);
                module.hook(method).setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE)
                        .intercept(c -> setting.enabledAfterUnlock() ? Boolean.TRUE : c.proceed());
                Log.i("UtkaTS", "Quick Share regional flag hook ready");
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w("UtkaTS", "Quick Share regional flag unavailable", e);
        }
    }

    private static boolean canRestorePreinstalled(PackageManager pm) {
        try {
            int flags = pm.getApplicationInfo(GMS, PackageManager.MATCH_UNINSTALLED_PACKAGES).flags;
            return (flags & ApplicationInfo.FLAG_SYSTEM) != 0 && (flags & ApplicationInfo.FLAG_INSTALLED) == 0;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private static Intent settings() { return new Intent(ACTION).setPackage(GMS); }

    static void add(MainActivity a, LinearLayout card) {
        var toggle = new MaterialSwitch(a);
        toggle.setText("Google Quick Share");
        toggle.setTextSize(17);
        toggle.setMinHeight(a.dp(48));
        toggle.setChecked(PatchSettings.local(a, KEY) && !Safety.blocked(KEY));
        toggle.setOnCheckedChangeListener((button, checked) -> {
            if (!checked) {
                change(a, toggle, false, new LinkedHashSet<>());
                return;
            }
            var components = discover(a.getPackageManager());
            if (!components.isEmpty()) {
                change(a, toggle, true, components);
                return;
            }
            boolean preinstalled = canRestorePreinstalled(a.getPackageManager());
            new MaterialAlertDialogBuilder(a).setTitle("Установить Google Play Services?")
                    .setMessage(preinstalled
                            ? "Система восстановит свою копию Google Play Services для этого профиля."
                            : "Для Quick Share нужны штатные компоненты Google. Откроется официальная страница установки или обновления.")
                    .setNegativeButton("Отмена", (d, w) -> a.recreate())
                    .setOnCancelListener(d -> a.recreate())
                    .setPositiveButton("Установить", (d, w) -> {
                        if (preinstalled) restorePreinstalled(a, toggle);
                        else {
                            store(a);
                            a.recreate();
                        }
                    }).show();
        });
        card.addView(toggle);
    }

    private static LinkedHashSet<ComponentName> discover(PackageManager pm) {
        int flags = PackageManager.MATCH_DISABLED_COMPONENTS;
        var components = new LinkedHashSet<ComponentName>();
        for (var result : pm.queryIntentActivities(settings(), flags)) {
            String name = result.activityInfo.name;
            if (name.startsWith(PREFIX) && !name.contains(".migration."))
                components.add(new ComponentName(GMS, name));
        }
        if (components.isEmpty()) return components;
        var send = new Intent(Intent.ACTION_SEND).setType("application/octet-stream").setPackage(GMS);
        for (var result : pm.queryIntentActivities(send, flags)) {
            if (result.activityInfo.name.startsWith(PREFIX + "main.MainActivity"))
                components.add(new ComponentName(GMS, result.activityInfo.name));
        }
        var tile = new Intent("android.service.quicksettings.action.QS_TILE").setPackage(GMS);
        for (var result : pm.queryIntentServices(tile, flags)) {
            if (result.serviceInfo.name.startsWith(PREFIX))
                components.add(new ComponentName(GMS, result.serviceInfo.name));
        }
        return components;
    }

    private static boolean enable(MainActivity a, LinkedHashSet<ComponentName> components) {
        if (!Safety.arm(a, KEY)) return false;
        if (Safety.root("test -f " + STATE + "/applied") && PatchSettings.local(a, KEY)) return true;
        int user = android.os.Process.myUserHandle().hashCode();
        var apply = new StringBuilder();
        var restore = new StringBuilder();
        for (var component : components) {
            String flat = component.flattenToString();
            if (!flat.matches("[A-Za-z0-9._/]+")) return false;
            String state = switch (a.getPackageManager().getComponentEnabledSetting(component)) {
                case PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> "enable";
                case PackageManager.COMPONENT_ENABLED_STATE_DISABLED -> "disable";
                case PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER -> "disable-user";
                case PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED -> "disable-until-used";
                default -> "default-state";
            };
            restore.append("pm ").append(state).append(" --user ").append(user).append(' ').append(flat).append(" || ok=1\n");
            apply.append("pm enable --user ").append(user).append(' ').append(flat).append(" || exit 1\n");
        }
        String script = "ok=0\n" + restore + "[ \"$ok\" = 0 ] && rm -f " + STATE + "/restore " + STATE + "/applied\n";
        if (!PatchSettings.set(a, KEY, true)) return false;
        return Safety.root("umask 077; mkdir -p " + STATE + " || exit 1\n"
                + "test ! -e " + STATE + "/restore || exit 1\n"
                + "cat >" + STATE + "/restore.new <<'UTKA_RESTORE'\n" + script + "UTKA_RESTORE\n"
                + "mv " + STATE + "/restore.new " + STATE + "/restore || exit 1\n"
                + apply + "touch " + STATE + "/applied\n");
    }

    private static void change(MainActivity a, MaterialSwitch button, boolean enabled, LinkedHashSet<ComponentName> components) {
        button.setEnabled(false);
        UtkaApplication.BACKGROUND.execute(() -> {
            boolean ok = false;
            try {
                ok = enabled ? enable(a, components) : Safety.root(RESTORE);
            } catch (RuntimeException e) {
                Log.w("UtkaTS", "Quick Share setup failed", e);
            }
            if (!enabled || !ok) PatchSettings.set(a, KEY, false);
            if (enabled && !ok) Safety.root(RESTORE);
            boolean success = ok;
            a.runOnUiThread(() -> {
                if (a.isDestroyed()) return;
                button.setEnabled(true);
                Toast.makeText(a, success ? (enabled ? "При необходимости добавьте Сервисы Google Play в область LSPosed. Плитка доступна в шторке." : "Настройки Quick Share восстановлены.")
                        : "Не удалось изменить Quick Share", Toast.LENGTH_LONG).show();
                a.recreate();
            });
        });
    }

    private static void restorePreinstalled(MainActivity activity, MaterialSwitch button) {
        button.setEnabled(false);
        UtkaApplication.BACKGROUND.execute(() -> {
            int user = android.os.Process.myUserHandle().hashCode();
            boolean ok = Safety.root("cmd package install-existing --user " + user + " " + GMS);
            activity.runOnUiThread(() -> {
                if (activity.isDestroyed()) return;
                button.setEnabled(true);
                if (ok) {
                    var components = discover(activity.getPackageManager());
                    if (!components.isEmpty()) change(activity, button, true, components);
                    else activity.recreate();
                } else {
                    store(activity);
                    activity.recreate();
                }
            });
        });
    }

    private static void store(Context context) {
        context.startActivity(new Intent(Intent.ACTION_VIEW,
                Uri.parse("https://play.google.com/store/apps/details?id=" + GMS)));
    }
}
