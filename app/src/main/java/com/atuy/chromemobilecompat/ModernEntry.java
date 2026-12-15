package com.atuy.chromemobilecompat;

import android.app.Activity;
import android.app.Application;
import android.app.Instrumentation;
import android.os.Bundle;
import android.os.PersistableBundle;

import com.atuy.chromemobilecompat.compat.XC_MethodHook;
import com.atuy.chromemobilecompat.compat.XposedBridge;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam;
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam;

/** Browser process only. Prefer real Application / Activity split-loader events over polling. */
public final class ModernEntry extends XposedModule {
    private static final String TARGET = "com.android.chrome";
    private String processName;

    @Override public void onModuleLoaded(ModuleLoadedParam param) {
        processName = param.getProcessName();
        if (!TARGET.equals(processName)) return;
        XposedBridge.attach(this);
        ExternalIntentCompatibility.installFrameworkTrace();
        PatchRuntime.setModule(getModuleApplicationInfo());
        PhoneCompatibility.setModule(this);
        try { OmniboxIcons.initialize(getModuleApplicationInfo()); }
        catch (Throwable t) { XposedBridge.log("Omnibox asset initialization failed: " + t); }
        try { ChromeNativeProbe.start(getModuleApplicationInfo(), "module-loaded"); }
        catch (Throwable t) { XposedBridge.log("NATIVE_PROBE bootstrap unavailable: " + t); }
        ChromeInitHook.installApplicationAttachBootstrap();
        installActivityBootstrap(Bundle.class);
        installActivityBootstrap(Bundle.class, PersistableBundle.class);
    }

    @Override public void onPackageReady(PackageReadyParam param) {
        if (!TARGET.equals(processName) || !param.isFirstPackage()
                || !TARGET.equals(param.getPackageName())) return;
        Application app = ChromeInitHook.getCurrentChromeApplicationForInputFix();
        if (app != null) ChromeInitHook.initializeChromeHooks(param.getClassLoader(),
                app.getApplicationInfo(), app, "package-ready");
    }

    private void installActivityBootstrap(Class<?>... state) {
        try {
            Class<?>[] params = new Class<?>[state.length + 1];
            params[0] = Activity.class;
            System.arraycopy(state, 0, params, 1, state.length);
            XposedBridge.hookMethod(Instrumentation.class.getDeclaredMethod("callActivityOnCreate", params),
                    new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam param) {
                            if (!(param.args[0] instanceof Activity activity)
                                    || !TARGET.equals(activity.getPackageName())) return;
                            Application app = activity.getApplication();
                            ChromeInitHook.initializeChromeHooks(activity.getClass().getClassLoader(),
                                    activity.getApplicationInfo(), app, "activity-before-create");
                        }
                    });
        } catch (Throwable t) { XposedBridge.log("Activity loader event unavailable: " + t); }
    }
}
