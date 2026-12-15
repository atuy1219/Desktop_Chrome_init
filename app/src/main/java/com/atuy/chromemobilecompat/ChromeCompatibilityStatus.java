package com.atuy.chromemobilecompat;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import java.lang.ref.WeakReference;

/** Browser-process-only, version-keyed startup diagnostics. No browsing data. */
final class ChromeCompatibilityStatus {
    private static final String PREF = "chromemobilecompat_startup_status";
    private static final String VERSION = "lastShownChromeVersion";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static Application application;
    private static SharedPreferences prefs;
    private static long previousVersion = -1;
    private static long version = -1;
    private static String versionName;
    private static boolean updatePending;
    private static WeakReference<Activity> foreground = new WeakReference<>(null);
    private static AlertDialog dialog;
    private static final java.util.Map<String, String> states = new java.util.LinkedHashMap<>();
    static {
        for (String name : new String[]{PatchFingerprints.GUARD, PatchFingerprints.CORE,
                PatchFingerprints.POPUP, PatchFingerprints.OMNIBOX, PatchFingerprints.IME, PatchFingerprints.FAVICON,
                PhoneFingerprints.DEVTOOLS, PhoneFingerprints.CONTEXT,
                ExtraUiFingerprints.LENS, ExtraUiFingerprints.SITES, ExternalIntentCompatibility.ID}) {
            states.put(name, "解析中");
        }
    }
    private static String pendingToast;
    private static final java.util.Set<String> notified = new java.util.HashSet<>();

    private ChromeCompatibilityStatus() {}

    static synchronized void start(Application app) {
        if (app == null || !"com.android.chrome".equals(app.getPackageName())
                || application != null) return;
        try {
            PackageInfo info = app.getPackageManager().getPackageInfo(app.getPackageName(), 0);
            SharedPreferences state = app.getSharedPreferences(PREF, Context.MODE_PRIVATE);
            long current = info.getLongVersionCode();
            // Migrate the previous module's discovery version before its worker
            // replaces the old value. A fresh install establishes a baseline.
            long previous = state.getLong(VERSION, -1);
            if (previous == -1) {
                previous = app.getSharedPreferences("chromemobilecompat_ui_discovery",
                        Context.MODE_PRIVATE).getLong("chromeVersionCode", current);
                if (previous < 0) previous = current;
                state.edit().putLong(VERSION, previous).apply();
            }
            prefs = state;
            previousVersion = previous;
            version = current;
            versionName = info.versionName;
            updatePending = previous != current;
            application = app;
            app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
                @Override public void onActivityCreated(Activity a, Bundle b) {}
                @Override public void onActivityStarted(Activity a) {}
                @Override public void onActivityResumed(Activity a) {
                    foreground = new WeakReference<>(a);
                    showPending();
                }
                @Override public void onActivityPaused(Activity a) {
                    if (foreground.get() == a) foreground.clear();
                }
                @Override public void onActivityStopped(Activity a) {}
                @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
                @Override public void onActivityDestroyed(Activity a) {
                    if (foreground.get() == a) foreground.clear();
                    if (dialog != null && dialog.getOwnerActivity() == a) {
                        dialog.dismiss();
                        dialog = null;
                    }
                }
            });
        } catch (Throwable t) {
            com.atuy.chromemobilecompat.compat.XposedBridge.log(
                    "Startup compatibility UI unavailable: " + t.getClass().getSimpleName());
        }
    }

    static void patch(String name, String state) {
        MAIN.post(() -> {
            states.put(name, state);
            if (("Hook失敗".equals(state) || "候補が複数存在".equals(state) || "対象なし".equals(state))
                    && notified.add(name)) {
                pendingToast = pendingToast == null ? name : pendingToast + "、" + name;
            }
            try {
                if (dialog != null && dialog.isShowing()) dialog.setMessage(message());
            } catch (Throwable ignored) {}
            showPending();
        });
    }

    private static String message() {
        StringBuilder text = new StringBuilder(versionName == null ? Long.toString(version) : versionName);
        for (var state : states.entrySet()) {
            text.append('\n').append(state.getKey()).append(": ").append(state.getValue());
        }
        return text.toString();
    }

    private static void showPending() {
        Activity activity = foreground.get();
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        try {
            if (updatePending) {
                AlertDialog next = new AlertDialog.Builder(activity)
                        .setTitle("Chrome更新対応")
                        .setMessage(message())
                        .setPositiveButton(android.R.string.ok, null)
                        .create();
                next.setOwnerActivity(activity);
                next.setOnDismissListener(ignored -> {
                    if (dialog == next) dialog = null;
                });
                next.show();
                dialog = next;
                // Persist only after the update screen was actually displayed.
                prefs.edit().putLong(VERSION, version).apply();
                updatePending = false;
            }
            if (pendingToast != null) {
                Toast.makeText(activity, "Chrome互換化: " + pendingToast, Toast.LENGTH_LONG).show();
                pendingToast = null;
            }
        } catch (Throwable t) {
            com.atuy.chromemobilecompat.compat.XposedBridge.log(
                    "Startup compatibility notification failed: " + t.getClass().getSimpleName());
        }
    }
}
