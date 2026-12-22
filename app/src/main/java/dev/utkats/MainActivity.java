package dev.utkats;

import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import androidx.core.content.FileProvider;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.shape.MaterialShapeDrawable;
import com.google.android.material.shape.ShapeAppearanceModel;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.os.Bundle;
import android.provider.Settings;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.color.DynamicColors;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.materialswitch.MaterialSwitch;

public final class MainActivity extends AppCompatActivity {
    private final androidx.activity.result.ActivityResultLauncher<String[]> soundArchive =
        registerForActivityResult(new androidx.activity.result.contract.ActivityResultContracts.OpenDocument(),
            uri -> { if(uri!=null) PixelSounds.importPack(this,uri); });

    void chooseSounds() {
        soundArchive.launch(new String[]{"application/zip","application/x-zip-compressed","application/octet-stream"});
    }

    private static final long SCOPE_RECONNECT_MS = 5_000;
    private final java.util.Map<String, MaterialSwitch> dockModeSwitches = new java.util.HashMap<>();
    private TextView assistantStatus;
    private TextView phoneAudioStatus;
    private LinearLayout permissionsCard;
    private LinearLayout features;
    private TextView rootStatus;
    private TextView scopeStatus;
    private MaterialButton checkButton;
    private boolean checking;
    private boolean rootGranted;
    private boolean foreground;
    private long scopeUnavailableSince = -1;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable checkScope = () -> refreshAccess(false);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        DynamicColors.applyToActivityIfAvailable(this);
        super.onCreate(savedInstanceState);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        getWindow().setStatusBarColor(android.graphics.Color.TRANSPARENT);
        getWindow().setNavigationBarColor(android.graphics.Color.TRANSPARENT);
        getWindow().setNavigationBarContrastEnforced(false);
        boolean lightBars = (getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                != android.content.res.Configuration.UI_MODE_NIGHT_YES;
        var bars = WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        bars.setAppearanceLightStatusBars(lightBars);
        bars.setAppearanceLightNavigationBars(lightBars);
        PatchSettings.migrate(this);
        PatchSettings.grantPhoneAccess(this);

        var scroll = new ScrollView(this);
        scroll.setId(R.id.settings_scroll);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setBackgroundColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurface, 0));
        var content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(16), dp(12), dp(16), dp(20));
        scroll.addView(content);
        setContentView(scroll);
        ViewCompat.setOnApplyWindowInsetsListener(scroll, (view, insets) -> {
            Insets safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return insets;
        });

        addHeader(content);
        permissionsCard = addCard(content);
        addAccessGate();
        features = new LinearLayout(this);
        features.setOrientation(LinearLayout.VERTICAL);
        rootGranted = Diagnostics.previouslyAuthorized(this);
        boolean previouslyReady = rootGranted && getPreferences(MODE_PRIVATE)
                .getBoolean("access_verified", Diagnostics.hasPreviousCapture(this));
        setAccessVisible(previouslyReady);
        content.addView(features);
        var cardLayout = addCard(features);

        addToggle(cardLayout, "Circle to Search", PatchSettings.CTS);
        addSpaced(cardLayout, label("Удерживайте полоску жестов, чтобы искать по содержимому экрана.", 14, false));
        assistantStatus = label("", 14, true);
        addSpaced(cardLayout, assistantStatus);
        var settings = new MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
        settings.setText("Настройки помощника");
        settings.setOnClickListener(view -> {
            try {
                startActivity(new Intent(Settings.ACTION_VOICE_INPUT_SETTINGS));
            } catch (ActivityNotFoundException ignored) {
                Toast.makeText(this, "Выберите Google в настройках приложений по умолчанию.",
                        Toast.LENGTH_LONG).show();
            }
        });
        addSpaced(cardLayout, settings);



        separator(cardLayout);
        addToggle(cardLayout, "Scroll to Translate", PatchSettings.TRANSLATE);
        addSpaced(cardLayout, label("Включает штатный перевод с прокруткой в совместимых сборках Google. При запуске Android запрашивает захват всего экрана.", 14, false));
        var dockCard = addCard(features);
        addToggle(dockCard, "Поиск Google в доке", PatchSettings.GOOGLE_DOCK);
        addSpaced(dockCard, label("Показывает виджет приложения Google в доке. При выключении ярлыки возвращаются на свои места.", 14, false));
        separator(dockCard);
        addToggle(dockCard, "Google Swipe Dock-to-Dock", PatchSettings.DOCK_SWIPE);
        addSpaced(dockCard, label("Свайп вверх или вниз переключает поиск и ярлыки. Через 4 секунды бездействия поиск вернётся сам.", 14, false));
        addToggle(dockCard, "Google Dock & Stock Apps Dock", PatchSettings.DOCK_STACKED);
        addSpaced(dockCard, label("Показывает поиск над штатным рядом ярлыков и скрывает точки страниц.", 14, false));
        var phoneCard = addCard(features);
        addToggle(phoneCard, "Phone Audio Emoji", PatchSettings.PHONE_AUDIO);
        phoneAudioStatus = label("", 14, false);
        addSpaced(phoneCard, phoneAudioStatus);

        var fontCard = addCard(features);
        addToggle(fontCard, "System Google Sans Font", PatchSettings.GOOGLE_SANS);
        addSpaced(fontCard, label("На поддерживаемой ColorOS меняет системный шрифт через root. В остальных случаях шрифт применяется в выбранных приложениях LSPosed.", 14, false));
        var iconsCard = addCard(features);
        addToggle(iconsCard, "Google Monochrome Status Bar Icons", PatchSettings.MONO_ICONS);
        addSpaced(iconsCard, label("Эксперимент. Показывает маленькие значки уведомлений рядом с часами в системном цвете.", 14, false));
        var quickShareCard = addCard(features);
        QuickShare.add(this, quickShareCard);
        addSpaced(quickShareCard, label("Отправка и приём файлов с устройств поблизости через Google Quick Share.", 14, false));
        var pixelSoundsCard = addCard(features);
        PixelSounds.add(this, pixelSoundsCard);
        addSpaced(pixelSoundsCard, label("Заменяет системные звуки на звуки Pixel и добавляет мелодии Pixel в настройки ColorOS.", 14, false));
        addLogs();
        Safety.add(this,content);
        Community.add(this,content);
    }

    @Override
    protected void onResume() {
        super.onResume();
        foreground = true;
        scopeUnavailableSince = -1;
        refreshAccess(true);
        String assistant = Settings.Secure.getString(getContentResolver(), "assistant");
        assistantStatus.setText(LaunchRequest.isGoogle(assistant)
                ? "Выбран помощник Google" : "Выберите Google как помощника");
        try {
            getPackageManager().getPackageInfo(StockPhoneAudio.PHONE, 0);
            phoneAudioStatus.setText("Включает штатные звуковые эмодзи в совместимой сборке. Добавьте «Телефон Google» в область действия LSPosed и перезапустите его после смены настройки.");
        } catch (PackageManager.NameNotFoundException e) {
            phoneAudioStatus.setText("Установите «Телефон Google» со штатными звуковыми эмодзи.");
        }
    }

    @Override
    protected void onPause() {
        foreground = false;
        handler.removeCallbacks(checkScope);
        super.onPause();
    }

    private void addHeader(LinearLayout parent) {
        int badgeInset = dp(12);
        int headerInset = dp(20);
        var card = newCard(com.google.android.material.R.attr.colorPrimaryContainer);
        var panel = new FrameLayout(this);
        card.addView(panel);
        addShape(panel, 68, 25, 18, 12, 25, com.google.android.material.R.attr.colorTertiaryContainer);
        addShape(panel, 42, 21, 61, 8, -12, com.google.android.material.R.attr.colorSecondaryContainer);
        var copy = new LinearLayout(this);
        copy.setOrientation(LinearLayout.VERTICAL);
        copy.setGravity(Gravity.START);
        copy.setPaddingRelative(headerInset, dp(24), headerInset, dp(20));
        panel.addView(copy, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        int color = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnPrimaryContainer, 0);
        var title = label("Utka G-Patch", 32, true);
        title.setTextColor(color);
        copy.addView(title);
        var subtitle = label("For ColorOS 16+", 16, false);
        subtitle.setTextColor(color);
        copy.addView(subtitle);
        String version = "";
        try {
            version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException ignored) {
            // PackageManager always resolves the running application.
        }
        var badge = label(version, 12, true);
        badge.setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSecondaryContainer, color));
        badge.setPaddingRelative(badgeInset, dp(6), badgeInset, dp(6));
        var badgeShape = new MaterialShapeDrawable(ShapeAppearanceModel.builder().setAllCornerSizes(dp(20)).build());
        badgeShape.setFillColor(ColorStateList.valueOf(MaterialColors.getColor(this,
                com.google.android.material.R.attr.colorSecondaryContainer, 0)));
        badge.setBackground(badgeShape);
        var badgeRow = new FrameLayout(this);
        badgeRow.addView(badge, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END));
        var rowParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowParams.topMargin = dp(16);
        copy.addView(badgeRow, rowParams);
        parent.addView(card, new LinearLayout.LayoutParams(-1, -2));
    }

    private void addShape(FrameLayout panel, int size, int corner, int top, int end,
            float rotation, int color) {
        var view = new View(this);
        var shape = new MaterialShapeDrawable(ShapeAppearanceModel.builder().setAllCornerSizes(dp(corner)).build());
        shape.setFillColor(ColorStateList.valueOf(MaterialColors.getColor(this, color, 0)));
        view.setBackground(shape);
        view.setRotation(rotation);
        var params = new FrameLayout.LayoutParams(dp(size), dp(size), Gravity.TOP | Gravity.END);
        params.topMargin = dp(top);
        params.setMarginEnd(dp(end));
        panel.addView(view, params);
    }

    private MaterialCardView newCard(int background) {
        var card = new MaterialCardView(this);
        card.setRadius(dp(24));
        card.setStrokeWidth(0);
        card.setCardElevation(0);
        card.setCardBackgroundColor(MaterialColors.getColor(this, background, 0));
        return card;
    }

    private LinearLayout addCard(LinearLayout parent) {
        var card = newCard(com.google.android.material.R.attr.colorSurfaceContainer);
        var body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(18), dp(12), dp(18), dp(16));
        card.addView(body);
        var params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(12);
        parent.addView(card, params);
        return body;
    }

    private void separator(LinearLayout parent) {
        var divider = new com.google.android.material.divider.MaterialDivider(this);
        addSpaced(parent, divider);
    }

    private void addAccessGate() {
        permissionsCard.addView(label("Настройка доступа", 23, true));
        rootStatus = label("Root · проверка", 16, false);
        scopeStatus = label("LSPosed · проверка", 16, false);
        addSpaced(permissionsCard, rootStatus);
        addSpaced(permissionsCard, scopeStatus);
        addSpaced(permissionsCard, label("Разрешите root для Utka G-Patch. В LSPosed включите модуль и отметьте указанные пункты.", 14, false));
        checkButton = new MaterialButton(this);
        checkButton.setText("Проверить доступ");
        checkButton.setOnClickListener(view -> refreshAccess(true));
        addSpaced(permissionsCard, checkButton);
    }

    private void refreshAccess(boolean checkRoot) {
        if (checking || !foreground) return;
        checking = true;
        handler.removeCallbacks(checkScope);
        checkButton.setEnabled(false);
        boolean hadRoot = rootGranted;
        UtkaApplication.BACKGROUND.execute(() -> {
            boolean root = checkRoot ? Diagnostics.checkRoot(this) : hadRoot;
            if(root && checkRoot) Safety.ensure(this);
            var missing = UtkaApplication.checkScope(this);
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                checking = false;
                rootGranted = root;
                checkButton.setEnabled(true);
                rootStatus.setText(root ? "Root · выдан" : "Root · требуется");
                scopeStatus.setText(missing == null ? "LSPosed · ожидается подключение" : missing.isEmpty() ? "LSPosed · настроен" :
                        "LSPosed · отметьте в области действия\n" + String.join("\n", missing));
                boolean wasOpen = features.getVisibility() == View.VISIBLE;
                long now = SystemClock.elapsedRealtime();
                if (missing != null) scopeUnavailableSince = -1;
                else if (scopeUnavailableSince < 0) scopeUnavailableSince = now;
                boolean verified = root && missing != null && missing.isEmpty();
                boolean access = verified || root && wasOpen && missing == null
                        && now - scopeUnavailableSince < SCOPE_RECONNECT_MS;
                if (!access || verified) {
                    getPreferences(MODE_PRIVATE).edit().putBoolean("access_verified", verified).apply();
                }
                setAccessVisible(access);
                if (verified && (checkRoot || !wasOpen)) {
                    DiagnosticsService.ensureRunning(this);
                    updateInstalledFont();
                }
                if (foreground) handler.postDelayed(checkScope, verified ? 10_000 : 1_000);
            });
        });
    }

    private void setAccessVisible(boolean access) {
        ((View) permissionsCard.getParent()).setVisibility(access ? View.GONE : View.VISIBLE);
        features.setVisibility(access ? View.VISIBLE : View.GONE);
    }

    private void addLogs() {
        var card = addCard(features);
        var enabled = new MaterialSwitch(this);
        enabled.setText("Logs");
        enabled.setTextSize(18);
        enabled.setChecked(Diagnostics.optedIn(this));
        enabled.setOnCheckedChangeListener((v,on) -> Diagnostics.setOptIn(this,on));
        card.addView(enabled, new LinearLayout.LayoutParams(-1, dp(48)));
        addSpaced(card, label("Локальная запись по желанию. Открытие или отправка создаёт снимок журнала.", 14, false));
        var buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        var open = new MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
        open.setText("Open Logs");
        open.setOnClickListener(view -> prepareLogs(false));
        buttons.addView(open, new LinearLayout.LayoutParams(0, -2, 1));
        var send = new MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
        send.setIconResource(R.drawable.ic_send);
        send.setIconPadding(0);
        send.setContentDescription("Send Logs");
        send.setOnClickListener(view -> prepareLogs(true));
        var params = new LinearLayout.LayoutParams(dp(64), -2);
        params.setMarginStart(dp(8));
        buttons.addView(send, params);
        addSpaced(card, buttons);
    }

    private void prepareLogs(boolean send) {
        UtkaApplication.BACKGROUND.execute(() -> {
            try {
                var file = Diagnostics.snapshot(this, !send);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed() || !foreground) return;
                    if (send) showSendOptions(file);
                    else openLogFolder();
                });
            } catch (java.io.IOException e) {
                runOnUiThread(() -> Toast.makeText(this, "Не удалось открыть журнал", Toast.LENGTH_SHORT).show());
            }
        });
    }

    private void openLogFolder() {
        var files = new java.util.ArrayList<java.io.File>();
        for (int index = 0; index < Diagnostics.FILE_COUNT; index++) {
            var file = new java.io.File(Diagnostics.exports(this), Diagnostics.fileName(index));
            if (file.isFile()) files.add(file);
        }
        String[] names = files.stream().map(java.io.File::getName).toArray(String[]::new);
        new MaterialAlertDialogBuilder(this).setTitle("Utka G-Patch Logs")
                .setItems(names, (dialog, which) -> openLog(files.get(which)))
                .setNegativeButton("Закрыть", null).show();
    }

    private void openLog(java.io.File file) {
        UtkaApplication.BACKGROUND.execute(() -> {
            try {
                String log = new String(java.nio.file.Files.readAllBytes(file.toPath()),
                        java.nio.charset.StandardCharsets.UTF_8);
                runOnUiThread(() -> {
                    if (!foreground || isDestroyed()) return;
                    var text = label(log, 12, false);
                    text.setTypeface(Typeface.MONOSPACE);
                    text.setTextIsSelectable(true);
                    var scroll = new ScrollView(this);
                    scroll.setPadding(dp(16), dp(12), dp(16), dp(12));
                    scroll.addView(text);
                    new MaterialAlertDialogBuilder(this).setTitle(file.getName()).setView(scroll)
                            .setNeutralButton("Назад к логам", (dialog, which) -> openLogFolder())
                            .setPositiveButton("Закрыть", null).show();
                });
            } catch (java.io.IOException e) {
                runOnUiThread(() -> Toast.makeText(this, "Не удалось открыть журнал", Toast.LENGTH_SHORT).show());
            }
        });
    }

    private void showSendOptions(java.io.File file) {
        new MaterialAlertDialogBuilder(this).setTitle("Send Logs")
                .setMessage("Проверьте журнал на личные данные перед передачей. Получателя выбираете вы.")
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Прикрепить", (dialog, which) -> shareLog(file))
                .show();
    }

    private void shareLog(java.io.File file) {
        var intent = new Intent(Intent.ACTION_SEND);
        Uri uri = FileProvider.getUriForFile(this, "dev.utkats.logfiles", file);
        intent.setType("text/plain").putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        intent.setClipData(ClipData.newRawUri(file.getName(), uri));
        try {
            startActivity(Intent.createChooser(intent, "Utka G-Patch Logs"));
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, "Приложение для открытия лога недоступно", Toast.LENGTH_SHORT).show();
        }
    }

    private TextView label(String text, int size, boolean bold) {
        var view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        if (size <= 14 && !bold) {
            view.setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant, 0));
        }
        if (bold) view.setTypeface(null, Typeface.BOLD);
        return view;
    }

    private void updateInstalledFont() {
        if (Safety.blocked(PatchSettings.GOOGLE_SANS) || !ColorOsFont.supportedDevice() || !PatchSettings.local(this, PatchSettings.GOOGLE_SANS)) return;
        var upgrades = getSharedPreferences("font_upgrades", MODE_PRIVATE);
        if (upgrades.getBoolean("compact_metrics", false)) return;
        new Thread(() -> {
            synchronized (ColorOsFont.class) {
                if (!upgrades.getBoolean("compact_metrics", false)
                        && PatchSettings.local(this, PatchSettings.GOOGLE_SANS) && ColorOsFont.prepare(this, true)) {
                    upgrades.edit().putBoolean("compact_metrics", true).apply();
                }
            }
        }, "UtkaFontUpgrade").start();
    }

    private void addToggle(LinearLayout layout, String title, String key) {
        var toggle = new MaterialSwitch(this);
        toggle.setText(title);
        toggle.setTextSize(17);
        toggle.setMinHeight(dp(48));
        toggle.setChecked(PatchSettings.local(this, key));
        String otherDockMode = PatchSettings.otherDockMode(key);
        if (otherDockMode != null) dockModeSwitches.put(key, toggle);
        toggle.setOnCheckedChangeListener((button, checked) -> {
            if (checked == PatchSettings.local(this, key)) return;
            if (checked && !Boolean.TRUE.equals(toggle.getTag())) {
                toggle.setEnabled(false);
                UtkaApplication.BACKGROUND.execute(() -> {
                    boolean armed=Safety.arm(this,key);
                    runOnUiThread(() -> {
                        if(isDestroyed())return;
                        toggle.setChecked(false);
                        toggle.setEnabled(true);
                        if(armed){
                            toggle.setTag(Boolean.TRUE);
                            toggle.setChecked(true);
                            toggle.setTag(null);
                        } else Toast.makeText(this,"Проверьте root и блокировки в разделе восстановления",Toast.LENGTH_LONG).show();
                    });
                });
                return;
            }
            if (!PatchSettings.set(this, key, checked)) {
                toggle.setChecked(!checked);
                Toast.makeText(this, "Не удалось сохранить настройку", Toast.LENGTH_SHORT).show();
                return;
            }
            if (PatchSettings.GOOGLE_DOCK.equals(key) || otherDockMode != null) {
                LauncherRestart.request(getApplicationContext());
            }
            if (checked && otherDockMode != null) {
                MaterialSwitch other = dockModeSwitches.get(otherDockMode);
                if (other != null) other.setChecked(false);
            }
            if (PatchSettings.GOOGLE_SANS.equals(key) && ColorOsFont.supportedDevice()) {
                toggle.setEnabled(false);
                new Thread(() -> {
                    boolean ready = ColorOsFont.prepare(this, checked);
                    runOnUiThread(() -> {
                        toggle.setEnabled(true);
                        if (!ready) {
                            Toast.makeText(this, "Для системной смены шрифта нужен root и свободный профиль шрифта ColorOS",
                                    Toast.LENGTH_LONG).show();
                            return;
                        }
                    });
                }, "UtkaPrepareFont").start();
            }
        });
        if (!PatchSettings.CTS.equals(key)) {
            addSpaced(layout, toggle);
        } else {
            layout.addView(toggle, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
    }

    private void addSpaced(LinearLayout layout, android.view.View view) {
        var params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(14);
        layout.addView(view, params);
    }

    int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}

