package dev.utkats;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.*;
import com.google.android.material.button.MaterialButton;

final class Community {
    private final Activity host;
    private Community(Activity a) { host = a; }
    static void add(Activity a, LinearLayout content) {
        var ui = new Community(a);
        var updates = new MaterialButton(a, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
        updates.setText("Проверить обновления Google");
        updates.setAllCaps(false);
        updates.setOnClickListener(v -> {
            try {
                a.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + LaunchRequest.GOOGLE))
                        .setPackage("com.android.vending").addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP));
            } catch (RuntimeException e) {
                ui.open("https://play.google.com/store/apps/details?id=" + LaunchRequest.GOOGLE);
            }
        });
        content.addView(updates,new LinearLayout.LayoutParams(-1,-2));
        var row = new LinearLayout(a);
        row.setGravity(Gravity.CENTER);
        row.setPadding(0, ui.dp(8),0,ui.dp(16));
        var source = ui.button("Исходный код",R.drawable.ic_github);
        source.setOnClickListener(v -> {
            String url = a.getString(R.string.source_url);
            if(url.matches("https://github[.]com/[A-Za-z0-9-]+/[A-Za-z0-9_.-]+/?")) ui.open(url);
            else ui.message("Репозиторий пока не опубликован");
        });
        row.addView(source);
        content.addView(row,new LinearLayout.LayoutParams(-1,-2));
    }
    private int dp(int n){return Math.round(host.getResources().getDisplayMetrics().density*n);}
    private MaterialButton button(String text,int icon){
        var b = new MaterialButton(host,null,com.google.android.material.R.attr.borderlessButtonStyle);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(13);
        b.setIconResource(icon);
        b.setIconSize(dp(19));
        b.setIconPadding(dp(6));
        b.setMinWidth(0);
        b.setMinimumHeight(dp(48));
        b.setPadding(dp(8),dp(6),dp(8),dp(6));
        return b;
    }
    private void message(String text){Toast.makeText(host,text,Toast.LENGTH_SHORT).show();}
    private void open(String url){
        try {host.startActivity(new Intent(Intent.ACTION_VIEW,Uri.parse(url)));}
        catch(android.content.ActivityNotFoundException e){message("Нет приложения для этой ссылки");}
    }
}
