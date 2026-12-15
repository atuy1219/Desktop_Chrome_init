package com.atuy.chromemobilecompat;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import com.atuy.chromemobilecompat.compat.XC_MethodHook;
import com.atuy.chromemobilecompat.compat.XposedBridge;
import io.github.libxposed.api.XposedInterface.HookHandle;
import io.github.libxposed.api.XposedModule;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

final class PhoneCompatibility {
    static final String PREFS = "chrome_compat";
    static final String ENABLE_DEVTOOLS = "phone_devtools";
    static final String BLOCK_LONG_PRESS = "block_touch_long_press";
    private static final String HOST = "com.android.chrome";
    private static XposedModule module;
    private static boolean settingsLoaded, devTools = true, blockLongPress;
    private static boolean devToolsInstalled, touchInstalled;

    private PhoneCompatibility() {}
    static void setModule(XposedModule m) { module = m; }

    private static void readSettings() {
        if (settingsLoaded || module == null) return;
        try {
            SharedPreferences p = module.getRemotePreferences(PREFS);
            devTools = p.getBoolean(ENABLE_DEVTOOLS, true);
            blockLongPress = p.getBoolean(BLOCK_LONG_PRESS, false);
        } catch (RuntimeException | LinkageError e) {
            XposedBridge.log("Phone settings unavailable; using safe defaults: " + e);
        }
        settingsLoaded = true;
    }

    static void install(PatchRuntime runtime) {
        ExternalIntentCompatibility.install(runtime, module);
        readSettings();
        if (devTools && !devToolsInstalled) installDevTools(runtime);
        else if (!devTools) ChromeCompatibilityStatus.patch(PhoneFingerprints.DEVTOOLS, "無効");
        if (blockLongPress && !touchInstalled) installTouchMenu(runtime);
        else if (!blockLongPress) ChromeCompatibilityStatus.patch(PhoneFingerprints.CONTEXT, "無効");
    }

    private static Activity phoneActivity(Object input) {
        Context context = input instanceof Context ? (Context) input : null;
        for (int i = 0; i < 8 && context != null; i++) {
            if (context instanceof Activity activity) {
                int width = activity.getResources().getConfiguration().smallestScreenWidthDp;
                return HOST.equals(activity.getPackageName()) && width > 0 && width < 600 ? activity : null;
            }
            if (!(context instanceof android.content.ContextWrapper wrapper)) break;
            Context next = wrapper.getBaseContext();
            if (next == context) break;
            context = next;
        }
        return null;
    }

    private static void installDevTools(PatchRuntime runtime) {
        String id = PhoneFingerprints.DEVTOOLS;
        var targets = runtime.resolve(id, PhoneFingerprints::devtools, hits -> {
            Method available = runtime.method(hits, "availability", true);
            Method tablet = runtime.method(hits, "tablet", true);
            Method policy = runtime.method(hits, "policyCaller", true);
            if (available.getReturnType() != boolean.class || available.getParameterCount() != 1
                    || !Context.class.isAssignableFrom(available.getParameterTypes()[0])
                    || tablet.getReturnType() != boolean.class || tablet.getParameterCount() != 1
                    || tablet.getParameterTypes()[0] != Context.class || policy.getReturnType() != boolean.class) {
                throw new NoSuchMethodException("DevTools signatures");
            }
            if (hits.containsKey("submenus")) runtime.method(hits, "submenus", true);
        });
        if (targets == null) return;
        var handles = new ArrayList<HookHandle>();
        var scopes = new ThreadLocal<ArrayDeque<Boolean>>();
        try {
            Method available = runtime.method(targets, "availability", true);
            handles.add(XposedBridge.hookMethod(runtime.method(targets,"tablet",true), new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    var stack = scopes.get();
                    if (stack != null && Boolean.TRUE.equals(stack.peek())
                            && phoneActivity(param.args[0]) != null) param.setResult(true);
                }
            }));
            handles.add(XposedBridge.hookMethod(available, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    push(scopes, phoneActivity(param.args[0]) != null);
                }
                @Override protected void afterHookedMethod(MethodHookParam param) { pop(scopes); }
            }));
            if (targets.containsKey("submenus")) {
                handles.add(XposedBridge.hookMethod(runtime.method(targets,"submenus",true), new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        if (param.getThrowable() != null || !Boolean.FALSE.equals(param.getResult())) return;
                        Activity a = phoneActivity(param.args[0]);
                        if (a == null || !available.getParameterTypes()[0].isInstance(a)) return;
                        try {
                            // Only opt into Chrome's own submenu layout if the original
                            // feature flag, with the narrowly scoped tablet check, allows it.
                            if (Boolean.TRUE.equals(available.invoke(null, a))) param.setResult(true);
                        } catch (ReflectiveOperationException ignored) {}
                    }
                }));
            }
            deoptimize(available);
            deoptimize(runtime.method(targets, "policyCaller", true));
            devToolsInstalled = true;
            ChromeCompatibilityStatus.patch(id, "対応済み");
            XposedBridge.log("Phone DevTools: scoped tablet gate installed; feature flag and native policy retained");
        } catch (Throwable t) {
            undo(handles);
            ChromeCompatibilityStatus.patch(id, "Hook失敗");
            XposedBridge.log("Phone DevTools install failed: " + t);
        }
    }

    private static void installTouchMenu(PatchRuntime runtime) {
        String id = PhoneFingerprints.CONTEXT;
        var targets = runtime.resolve(id, PhoneFingerprints::touchContext, hits -> {
            Method create = runtime.method(hits, "create", true);
            Method show = runtime.method(hits, "show", false);
            if (create.getParameterCount() != 20 || create.getParameterTypes()[15] != int.class
                    || show.getParameterCount() != 4 || show.getReturnType() != void.class
                    || show.getParameterTypes()[0] != create.getReturnType()) {
                throw new NoSuchMethodException("context menu JNI signatures");
            }
            if (builderKeys(hits).isEmpty()) throw new NoSuchMethodException("no context menu builders");
            for (String key : builderKeys(hits)) {
                Method m = runtime.method(hits,key,false);
                if (m.getParameterCount()!=0 || m.getReturnType()!=List.class)
                    throw new NoSuchMethodException("context menu builder signature");
            }
        });
        if (targets == null) return;
        var handles = new ArrayList<HookHandle>();
        Map<Object,Boolean> touch = Collections.synchronizedMap(new WeakHashMap<>());
        var scopes = new ThreadLocal<ArrayDeque<Boolean>>();
        try {
            // Leave the JNI entry point intact so Chromium still closes and frees its menu params.
            for (String key : builderKeys(targets)) {
                handles.add(XposedBridge.hookMethod(runtime.method(targets,key,false),new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        var stack = scopes.get();
                        if (stack != null && Boolean.TRUE.equals(stack.peek()))
                            param.setResult(Collections.emptyList());
                    }
                }));
            }
            Method show = runtime.method(targets,"show",false);
            handles.add(XposedBridge.hookMethod(show,new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    push(scopes, touch.remove(param.args[0]) != null);
                }
                @Override protected void afterHookedMethod(MethodHookParam param) { pop(scopes); }
            }));
            handles.add(XposedBridge.hookMethod(runtime.method(targets,"create",true),new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    Object params = param.getResult();
                    Object source = param.args[15];
                    if (params != null && (Integer.valueOf(PhoneFingerprints.LONG_PRESS).equals(source)
                            || Integer.valueOf(PhoneFingerprints.LONG_TAP).equals(source))) {
                        touch.put(params, Boolean.TRUE);
                    }
                }
            }));
            deoptimize(show);
            touchInstalled = true;
            ChromeCompatibilityStatus.patch(id, "対応済み");
        } catch (Throwable t) {
            undo(handles);
            ChromeCompatibilityStatus.patch(id, "Hook失敗");
            XposedBridge.log("Touch context menu install failed: " + t);
        }
    }

    private static List<String> builderKeys(Map<String,String> hits) {
        var ids = new ArrayList<String>();
        for (String key : hits.keySet()) if (key.startsWith("build")) ids.add(key);
        return ids;
    }
    private static void deoptimize(Method caller) {
        try { if (module != null) module.deoptimize(caller); }
        catch (RuntimeException | LinkageError e) { XposedBridge.log("DevTools/Context caller deopt unavailable: " + e); }
    }
    private static void push(ThreadLocal<ArrayDeque<Boolean>> depths, boolean enabled) {
        var stack = depths.get();
        if (stack == null) { stack = new ArrayDeque<>(); depths.set(stack); }
        stack.push(enabled);
    }
    private static void pop(ThreadLocal<ArrayDeque<Boolean>> depths) {
        var stack = depths.get();
        if (stack != null && !stack.isEmpty()) stack.pop();
        if (stack == null || stack.isEmpty()) depths.remove();
    }
    private static void undo(List<HookHandle> handles) {
        for (HookHandle h : handles) try { h.unhook(); } catch (RuntimeException ignored) {}
    }
}
