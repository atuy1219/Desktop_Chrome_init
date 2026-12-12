package com.atuy.chromemobilecompat;

import android.app.Activity;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.WindowInsets;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;

public final class ModuleSettingsActivity extends Activity {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Executor IO = Executors.newSingleThreadExecutor();
    private static XposedService service;
    private static boolean registered;
    private static WeakReference<ModuleSettingsActivity> active = new WeakReference<>(null);
    private static final XposedServiceHelper.OnServiceListener CONNECTION =
            new XposedServiceHelper.OnServiceListener() {
                @Override public void onServiceBind(XposedService connected) {
                    MAIN.post(() -> change(connected));
                }
                @Override public void onServiceDied(XposedService disconnected) {
                    MAIN.post(() -> { if (service == disconnected) change(null); });
                }
                private void change(XposedService current) {
                    service = current;
                    var a = active.get();
                    if (a != null) a.refresh();
                }
            };
    private Switch devtools, hold;
    private TextView status;
    private SharedPreferences prefs;
    private int generation;
    private boolean drawing, busy, showDevTools = true, blockHold;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        setTitle("ChromeMobileCompat");
        ScrollView page = new ScrollView(this);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(24);
        body.setPadding(pad, pad, pad, pad);
        page.addView(body);
        if (Build.VERSION.SDK_INT >= 30) {
            page.setOnApplyWindowInsetsListener((view, insets) -> {
                var a = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                body.setPadding(pad+a.left, pad+a.top, pad+a.right, pad+a.bottom);
                return insets;
            });
        }
        TextView title = new TextView(this);
        title.setText("ChromeMobileCompat");
        title.setTextSize(24);
        title.setAccessibilityHeading(true);
        body.addView(title);
        devtools = toggle(body,"スマホでデベロッパーツール",PhoneCompatibility.ENABLE_DEVTOOLS);
        hold = toggle(body,"Webページの長押しメニューを無効化",PhoneCompatibility.BLOCK_LONG_PRESS);
        status = new TextView(this);
        status.setPadding(0, dp(12), 0, 0);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        body.addView(status);
        setContentView(page);
        render("Xposedサービスに接続中…");
    }

    @Override protected void onStart() {
        super.onStart();
        active = new WeakReference<>(this);
        if (!registered) {
            try { XposedServiceHelper.registerListener(CONNECTION); registered = true; }
            catch (RuntimeException | LinkageError ex) {
                render("この環境ではXposedの設定サービスを利用できません。");
                return;
            }
        }
        refresh();
    }

    @Override protected void onStop() {
        if (active.get() == this) active.clear();
        super.onStop();
    }

    private void refresh() {
        int request = ++generation;
        XposedService connection = service;
        prefs = null;
        busy = false;
        if (connection == null) {
            render("Xposedサービスに未接続です。Vector / LSPosedでモジュールを有効にしてください。");
            return;
        }
        render("設定を読み込み中…");
        IO.execute(() -> {
            try {
                SharedPreferences found = connection.getRemotePreferences(PhoneCompatibility.PREFS);
                boolean dev = found.getBoolean(PhoneCompatibility.ENABLE_DEVTOOLS, true);
                boolean block = found.getBoolean(PhoneCompatibility.BLOCK_LONG_PRESS, false);
                MAIN.post(() -> {
                    if (!stillCurrent(request, connection)) return;
                    prefs = found; showDevTools = dev; blockHold = block;
                    render("設定を変更したらChromeを強制停止して開き直してください。");
                });
            } catch (RuntimeException e) {
                MAIN.post(() -> {
                    if (stillCurrent(request, connection)) render("Xposedサービスから設定を取得できません。");
                });
            }
        });
    }

    private void write(String key, boolean value) {
        if (drawing || busy || prefs == null) return;
        SharedPreferences target = prefs;
        int request = generation;
        XposedService connection = service;
        busy = true;
        render("保存中…");
        IO.execute(() -> {
            boolean ok;
            try { ok = target.edit().putBoolean(key,value).commit(); }
            catch (RuntimeException e) { ok = false; }
            final boolean saved = ok;
            MAIN.post(() -> {
                if (!stillCurrent(request,connection)) return;
                busy = false;
                if (saved) {
                    if (PhoneCompatibility.ENABLE_DEVTOOLS.equals(key)) showDevTools = value;
                    else blockHold = value;
                }
                render(saved ? "保存しました。Chromeを強制停止して開き直してください。" : "設定を保存できませんでした。");
            });
        });
    }

    private boolean stillCurrent(int request, XposedService c) {
        return active.get() == this && generation == request && service == c;
    }
    private void render(String message) {
        drawing = true;
        devtools.setChecked(showDevTools); hold.setChecked(blockHold);
        devtools.setEnabled(prefs != null && !busy); hold.setEnabled(prefs != null && !busy);
        status.setText(message);
        drawing = false;
    }
    private Switch toggle(LinearLayout body,String label,String key) {
        Switch control = new Switch(this);
        control.setText(label); control.setMinHeight(dp(56));
        control.setOnCheckedChangeListener((button, checked) -> write(key,checked));
        body.addView(control,new LinearLayout.LayoutParams(-1,-2));
        return control;
    }
    private int dp(int size) {
        return Math.round(size * getResources().getDisplayMetrics().density);
    }
}
