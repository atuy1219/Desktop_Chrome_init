package com.atuy.chromemobilecompat;

import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.util.Log;

import com.atuy.chromemobilecompat.compat.XC_MethodHook;
import com.atuy.chromemobilecompat.compat.XposedBridge;

import java.lang.reflect.Method;

/**
 * Narrow Omnibox compatibility fixes for Chrome Desktop Android APKs
 * installed on phones that do not advertise android.hardware.type.pc.
 *
 * Do not spoof DeviceInfo.isDesktop() globally: doing so changes many
 * unrelated Chrome features and can trigger additional desktop-only paths.
 */
final class ChromeInputCompatibility {
    private static final String TAG = "ChromeMobileCompat";
    private static final String TARGET = "com.android.chrome";
    private static final String PC_FEATURE = "android.hardware.type.pc";
    private static volatile boolean desktopExperienceHooked;
    private static volatile boolean editUrlProcessorHooked;
    private static final ThreadLocal<Integer> EDIT_URL_DEPTH = new ThreadLocal<>();
    private static volatile boolean keyboardDebounceHooked;

    private ChromeInputCompatibility() {}

    static synchronized void install(PatchRuntime runtime) {
        installOmnibox(runtime);
        installIme(runtime);
    }

    private static void installOmnibox(PatchRuntime runtime) {
        String id = PatchFingerprints.OMNIBOX;
        if (desktopExperienceHooked && editUrlProcessorHooked) return;
        var targets = runtime.resolve(id, PatchFingerprints::omnibox, hits -> {
            Method eligibility = runtime.method(hits, "eligibility", false);
            Method capability = runtime.method(hits, "capability", true);
            if (eligibility.getReturnType() != boolean.class || capability.getReturnType() != boolean.class
                    || eligibility.getParameterCount() != 2
                    || eligibility.getParameterTypes()[1] != int.class
                    || capability.getParameterCount() != 1
                    || capability.getParameterTypes()[0] != Context.class) {
                throw new NoSuchMethodException("invalid Omnibox method signatures");
            }
        });
        if (targets == null) return;
        try {
            Method eligibility = runtime.method(targets, "eligibility", false);
            Method capability = runtime.method(targets, "capability", true);
                if (!editUrlProcessorHooked) {
                    XposedBridge.hookMethod(eligibility, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            Integer depth = EDIT_URL_DEPTH.get();
                            EDIT_URL_DEPTH.set(depth == null ? 1 : depth + 1);
                        }

                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Integer depth = EDIT_URL_DEPTH.get();
                            if (depth == null || depth <= 1) EDIT_URL_DEPTH.remove();
                            else EDIT_URL_DEPTH.set(depth - 1);
                        }
                    });
                    editUrlProcessorHooked = true;
                }
                if (!desktopExperienceHooked) {
                    XposedBridge.hookMethod(capability, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (param.args == null || param.args.length != 1
                                    || !(param.args[0] instanceof Context)) return;
                            Context context = (Context) param.args[0];
                            if (!shouldUseMobileOmnibox(context)) return;
                            Integer depth = EDIT_URL_DEPTH.get();
                            // Never change the original focus/device result outside
                            // the edit-card eligibility call.
                            if (depth != null && depth > 0) param.setResult(false);
                        }
                    });
                    desktopExperienceHooked = true;
                }
            ChromeCompatibilityStatus.patch(id, "対応済み");
            log("Scoped Omnibox compatibility hooks installed");
        } catch (Throwable t) {
            ChromeCompatibilityStatus.patch(id, "Hook失敗");
            log("Omnibox compatibility unresolved; no broad capability override: " + t);
        }
    }

    private static void installIme(PatchRuntime runtime) {
        String id = PatchFingerprints.IME;
        if (keyboardDebounceHooked) return;
        var targets = runtime.resolve(id, PatchFingerprints::ime, hits -> {
            boolean global = !hits.containsKey("flag");
            Method accessor = runtime.method(hits, "accessor", global);
            if (accessor.getReturnType() != boolean.class || accessor.getParameterCount() != 0) {
                throw new NoSuchMethodException("IME flag signature");
            }
            if (!global && runtime.field(hits, "flag", true).getType() != accessor.getDeclaringClass()) {
                throw new NoSuchFieldException("IME flag receiver mismatch");
            }
        });
        if (targets == null) return;
        try {
            boolean global = !targets.containsKey("flag");
            Method accessor = runtime.method(targets, "accessor", global);
            java.lang.reflect.Field flag = global ? null : runtime.field(targets, "flag", true);
            if (flag != null) flag.setAccessible(true);
            XposedBridge.hookMethod(accessor, new XC_MethodHook() {
                private volatile Object exactFlag;

                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    // The inlined form shares the flag accessor with other features.
                    // Only the one resolved feature object may be overridden.
                    if (flag != null) {
                        try {
                            Object exact = exactFlag;
                            if (exact == null) {
                                exact = flag.get(null);
                                if (exact != null) exactFlag = exact;
                            }
                            if (exact == null || exact != param.thisObject) return;
                        } catch (Throwable ignored) { return; }
                    }
                    if (shouldApplyFix(ChromeInitHook.getCurrentChromeApplicationForInputFix())) {
                        param.setResult(false);
                    }
                }
            });
            keyboardDebounceHooked = true;
            ChromeCompatibilityStatus.patch(id, "対応済み");
            log("Omnibox IME debounce compatibility hook installed");
        } catch (Throwable t) {
            ChromeCompatibilityStatus.patch(id, "Hook失敗");
            log("Omnibox IME debounce hook unavailable: " + t);
        }
    }

    private static boolean shouldUseMobileOmnibox(Context context) {
        if (!shouldApplyFix(context)) return false;
        // Leave genuine tablet/desktop configurations to Chromium.
        Configuration config = context.getResources().getConfiguration();
        int smallestWidth = config.smallestScreenWidthDp;
        return smallestWidth > 0 && smallestWidth < 600;
    }

    private static boolean shouldApplyFix(Context context) {
        if (context == null || !TARGET.equals(context.getPackageName())) return false;
        try {
            PackageManager pm = context.getPackageManager();
            if (pm.hasSystemFeature(PC_FEATURE)) return false;
            // Only act on the Desktop Chrome variant containing the Extensions
            // app menu entry. Avoid modifying ordinary mobile Chrome.
            return context.getResources().getIdentifier(
                    "extensions_menu_menu_id", "id", TARGET) != 0;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void log(String message) {
        Log.i(TAG, message);
        XposedBridge.log(TAG + ": " + message);
    }
}
