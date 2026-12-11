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
    private static String result = "Checking compatibility…";
    private static String pendingToast;
    private static boolean toastShown;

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

    static void report(boolean coreInstalled, String detail, String optional) {
        MAIN.post(() -> {
            result = coreInstalled ? "Extensions: compatible" : "Extensions: hook failed";
            if (detail != null && !detail.isEmpty()) result += "\n" + detail;
            if (optional != null && !optional.isEmpty()) result += "\n" + optional;
            if (!coreInstalled) {
                pendingToast = "ChromeMobileCompat: Extensions hook failed";
            } else if (optional != null && !optional.isEmpty()) {
                pendingToast = "ChromeMobileCompat: Omnibox/IME hook incomplete";
            }
            try {
                if (dialog != null && dialog.isShowing()) dialog.setMessage(message());
            } catch (Throwable ignored) {
                // Diagnostics must never crash Chrome.
            }
            showPending();
        });
    }

    private static String message() {
        return "Chrome " + (versionName == null ? "" : versionName + " ")
                + "(" + version + ")\nPrevious version code: " + previousVersion
                + "\n\n" + result;
    }

    private static void showPending() {
        Activity activity = foreground.get();
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        try {
            if (updatePending) {
                AlertDialog next = new AlertDialog.Builder(activity)
                        .setTitle("Chrome updated")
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
            if (pendingToast != null && !toastShown) {
                Toast.makeText(activity, pendingToast, Toast.LENGTH_LONG).show();
                toastShown = true;
                pendingToast = null;
            }
        } catch (Throwable t) {
            com.atuy.chromemobilecompat.compat.XposedBridge.log(
                    "Startup compatibility notification failed: " + t.getClass().getSimpleName());
        }
    }
}
