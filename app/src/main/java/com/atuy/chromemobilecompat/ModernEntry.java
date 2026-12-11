package com.atuy.chromemobilecompat;

import android.app.Application;
import android.content.pm.ApplicationInfo;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.atuy.chromemobilecompat.compat.XposedBridge;
import com.atuy.chromemobilecompat.compat.callbacks.XC_LoadPackage;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam;
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam;
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam;

/**
 * Modern libxposed API 102 entry point.
 *
 * Installation is retried because Chrome browser classes may arrive through
 * split APK class loaders at different lifecycle phases. No obfuscated Chrome
 * class name is used as a readiness probe.
 */
public final class ModernEntry extends XposedModule {
    private static final String TAG = "ChromeMobileCompat";
    private static final String TARGET_PACKAGE = "com.android.chrome";
    private static final long RETRY_INTERVAL_MS = 250L;
    private static final int MAX_RETRY_COUNT = 240;

    private volatile String processName;
    private volatile ClassLoader latestClassLoader;
    private volatile ApplicationInfo latestApplicationInfo;
    private volatile boolean installed;
    private volatile boolean stopped;
    private volatile boolean retryScheduled;
    private int retryCount;

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        processName = param.getProcessName();
        Log.e(TAG, "BOOT onModuleLoaded process=" + processName);
        XposedBridge.attach(this);
        e("onModuleLoaded process=" + processName
                + " api=" + getApiVersion());

        if (TARGET_PACKAGE.equals(processName)) {
            try { OmniboxIcons.initialize(getModuleApplicationInfo()); }
            catch (Throwable t) { e("Omnibox asset initialization failed: " + t.getClass().getSimpleName()); }
            startNativeProbe("module-loaded");
            scheduleRetry(0L);
        }
    }

    @Override
    public void onPackageLoaded(PackageLoadedParam param) {
        if (!isTarget(param.getPackageName(), param.isFirstPackage())) {
            return;
        }

        latestClassLoader = param.getDefaultClassLoader();
        latestApplicationInfo = param.getApplicationInfo();
        e("onPackageLoaded loader=" + latestClassLoader
                + " appInfo=" + (latestApplicationInfo != null));
        tryInstall("onPackageLoaded");
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!isTarget(param.getPackageName(), param.isFirstPackage())) {
            return;
        }

        latestClassLoader = param.getClassLoader();
        latestApplicationInfo = param.getApplicationInfo();
        e("onPackageReady loader=" + latestClassLoader
                + " appInfo=" + (latestApplicationInfo != null));
        startNativeProbe("package-ready");
        tryInstall("onPackageReady");
    }

    private void startNativeProbe(String phase) {
        try {
            // libxposed API 102 provides the real module APK and native paths.
            // No package-visibility lookup or classloader string guessing.
            ChromeNativeProbe.start(getModuleApplicationInfo(), phase);
        } catch (Throwable t) {
            e("NATIVE_PROBE bootstrap unavailable: " + t.getClass().getSimpleName());
        }
    }

    private boolean isTarget(String packageName, boolean firstPackage) {
        return firstPackage
                && TARGET_PACKAGE.equals(packageName)
                && TARGET_PACKAGE.equals(processName);
    }

    private void scheduleRetry(long delayMs) {
        if (installed || stopped || retryScheduled || retryCount >= MAX_RETRY_COUNT) {
            return;
        }

        retryScheduled = true;
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            retryScheduled = false;
            if (installed || stopped) {
                return;
            }

            retryCount++;
            tryInstall("poll#" + retryCount);

            if (stopped || installed) return;
            if (retryCount < MAX_RETRY_COUNT) {
                scheduleRetry(RETRY_INTERVAL_MS);
            } else if (!installed) {
                e("gave up installing full Chrome hooks after "
                        + retryCount + " retries");
                finishFailure("Hook installation retry limit reached");
            }
        }, delayMs);
    }

    private synchronized void tryInstall(String phase) {
        // 'stopped' ends polling, not real package lifecycle callbacks.
        if (installed || !TARGET_PACKAGE.equals(processName)) {
            return;
        }

        XposedBridge.attach(this);

        Application app = currentApplication();
        ChromeCompatibilityStatus.start(app);
        ClassLoader loader = resolveUsableClassLoader();
        if (loader == null) {
            d(phase + ": ChromeTabbedActivity not loadable yet");
            scheduleRetry(RETRY_INTERVAL_MS);
            return;
        }

        ApplicationInfo appInfo = app != null && loader == app.getClassLoader()
                ? app.getApplicationInfo() : latestApplicationInfo;
        if (appInfo == null && app != null) appInfo = app.getApplicationInfo();

        XC_LoadPackage.LoadPackageParam compat =
                new XC_LoadPackage.LoadPackageParam();
        compat.packageName = TARGET_PACKAGE;
        compat.processName = processName;
        compat.classLoader = loader;
        compat.appInfo = appInfo;

        try {
            d(phase + ": attempting generic hook install"
                    + " loader=" + loader
                    + " appInfo=" + (compat.appInfo != null));
            new ChromeInitHook().handleLoadPackage(compat);

            boolean guard =
                    ChromeInitHook.isExtensionsMenuGuardInstalled();
            boolean full =
                    ChromeInitHook.isFullFeatureHooksInstalled();

            if (full) {
                installed = true;
                latestClassLoader = loader;
                e(phase + ": full generic Chrome hooks confirmed"
                        + " guard=" + guard);
                ChromeCompatibilityStatus.report(true, "", ChromeInputCompatibility.unresolvedHooks());
            } else if (ChromeInitHook.isStructuralResolutionTerminal()) {
                finishFailure("Chrome DEX structure changed");
            } else {
                e(phase + ": hook install incomplete"
                        + " guard=" + guard
                        + " full=" + full
                        + "; retrying");
                scheduleRetry(RETRY_INTERVAL_MS);
            }
        } catch (Throwable t) {
            d(phase + ": hook installation threw " + t);
            log(Log.ERROR, null, phase + ": hook installation failed", t);
            scheduleRetry(RETRY_INTERVAL_MS);
        }
    }

    private void finishFailure(String fallback) {
        if (stopped || installed) return;
        stopped = true;
        String detail = ChromeInitHook.coreHookFailure();
        if (detail == null || detail.isEmpty()) detail = fallback;
        e("Compatibility check failed: " + detail);
        ChromeCompatibilityStatus.report(false, detail, ChromeInputCompatibility.unresolvedHooks());
    }

    private ClassLoader resolveUsableClassLoader() {
        ClassLoader loader = latestClassLoader;
        if (canLoadChromeActivity(loader)) {
            return loader;
        }

        Application app = currentApplication();
        if (app != null) {
            loader = app.getClassLoader();
            if (canLoadChromeActivity(loader)) {
                latestClassLoader = loader;
                return loader;
            }
        }

        loader = Thread.currentThread().getContextClassLoader();
        if (canLoadChromeActivity(loader)) {
            latestClassLoader = loader;
            return loader;
        }

        return null;
    }

    private static boolean canLoadChromeActivity(ClassLoader loader) {
        if (loader == null) {
            return false;
        }

        try {
            Class.forName(
                    "org.chromium.chrome.browser.ChromeTabbedActivity",
                    false,
                    loader);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Application currentApplication() {
        try {
            Class<?> activityThread =
                    Class.forName("android.app.ActivityThread");
            Method currentApplication =
                    activityThread.getDeclaredMethod("currentApplication");
            currentApplication.setAccessible(true);
            Object value = currentApplication.invoke(null);
            return value instanceof Application
                    ? (Application) value
                    : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void d(String message) {
        Log.i(TAG, message);
        try {
            log(Log.INFO, null, message);
        } catch (Throwable ignored) {
        }
    }

    private void e(String message) {
        Log.e(TAG, message);
        try {
            log(Log.ERROR, null, message);
        } catch (Throwable ignored) {
        }
    }
}
