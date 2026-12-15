package com.atuy.chromemobilecompat;

import android.app.Activity;
import android.content.Intent;

import com.atuy.chromemobilecompat.compat.XC_MethodHook;
import com.atuy.chromemobilecompat.compat.XposedBridge;

import io.github.libxposed.api.XposedInterface.HookHandle;
import io.github.libxposed.api.XposedModule;
import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.matchers.MethodMatcher;

import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Map;

/** Preserve ordinary web VIEW intents during startup without replaying them. */
final class ExternalIntentCompatibility {
    static final String ID = "External URL startup";
    private static final String FLAG = "IgnoreNewIntentsDuringStartup";
    private static boolean installed;

    private ExternalIntentCompatibility() {}

    // Chrome 160.0.8195.35 has the exact flag literal inside the Android
    // onNewIntent(Intent) override, followed by an instance (String)boolean
    // feature lookup and the two-Intent delegate. Never guess R8 names.
    static PatchFingerprints.Result fingerprint(DexKitBridge bridge) {
        var matches = new ArrayList<Map<String, String>>();
        var tabbed = bridge.getClassData(PatchFingerprints.TABBED);
        if (tabbed == null) return PatchFingerprints.choose(matches, "Tabbed activity unavailable");
        var owners = new java.util.HashSet<String>();
        for (var type = tabbed; type != null && owners.add(type.getName());
                type = type.getSuperClass()) {}
        for (var entry : PatchFingerprints.methods(bridge, MethodMatcher.create()
                .name("onNewIntent").paramTypes("android.content.Intent").returnType("void")
                .usingEqStrings(FLAG))) {
            if (!owners.contains(entry.getClassName())
                    || !PatchFingerprints.sig(entry, false, "void", "android.content.Intent")) continue;
            var calls = entry.getInvokes();
            if (calls.stream().noneMatch(m -> m.getName().equals("getIntent")
                    && PatchFingerprints.sig(m, false, "android.content.Intent"))) continue;
            if (calls.stream().noneMatch(m -> m.getClassName().equals(entry.getClassName())
                    && PatchFingerprints.sig(m, false, "void", "android.content.Intent",
                            "android.content.Intent"))) continue;
            for (var accessor : calls) {
                if (PatchFingerprints.sig(accessor, false, "boolean", "java.lang.String")
                        || PatchFingerprints.sig(accessor, true, "boolean", "java.lang.String")) {
                    matches.add(Map.of("entry", entry.getDescriptor(), "accessor",
                            accessor.getDescriptor(), "static",
                            Boolean.toString(java.lang.reflect.Modifier.isStatic(accessor.getModifiers()))));
                }
            }
        }
        return PatchFingerprints.choose(matches,
                "tabbed ancestor lifecycle override + exact startup flag + two-Intent delegate + unique string feature lookup");
    }

    private static boolean isWebViewIntent(Intent intent) {
        if (intent == null || !Intent.ACTION_VIEW.equals(intent.getAction())
                || intent.getData() == null) return false;
        String scheme = intent.getData().getScheme();
        return "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
    }

    static void install(PatchRuntime runtime, XposedModule module) {
        if (installed || module == null) return;
        var hits = runtime.resolve(ID, ExternalIntentCompatibility::fingerprint, h -> {
            Method entry = runtime.method(h, "entry", false);
            Method accessor = runtime.method(h, "accessor", Boolean.parseBoolean(h.get("static")));
            Class<?> tabbed = runtime.type(PatchFingerprints.TABBED);
            if (!entry.getName().equals("onNewIntent")
                    || !entry.getDeclaringClass().isAssignableFrom(tabbed)
                    || entry.getReturnType() != void.class
                    || !java.util.Arrays.equals(entry.getParameterTypes(), new Class<?>[]{Intent.class})
                    || accessor.getReturnType() != boolean.class
                    || !java.util.Arrays.equals(accessor.getParameterTypes(), new Class<?>[]{String.class})) {
                throw new NoSuchMethodException("startup intent signatures");
            }
        });
        if (hits == null) return;
        var handles = new ArrayList<HookHandle>();
        var scopes = new ThreadLocal<ArrayDeque<Boolean>>();
        try {
            Class<?> tabbed = runtime.type(PatchFingerprints.TABBED);
            Method entry = runtime.method(hits, "entry", false);
            Method accessor = runtime.method(hits, "accessor", Boolean.parseBoolean(hits.get("static")));
            handles.add(XposedBridge.hookMethod(accessor, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    var stack = scopes.get();
                    if (stack == null || !Boolean.TRUE.equals(stack.peek())
                            || !FLAG.equals(param.args[0]) || param.getThrowable() != null
                            || !Boolean.TRUE.equals(param.getResult())) return;
                    param.setResult(false);
                    XposedBridge.log("External URL startup: prevented startup-only VIEW intent discard");
                }
            }));
            handles.add(XposedBridge.hookMethod(entry, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    var stack = scopes.get();
                    if (stack == null) { stack = new ArrayDeque<>(); scopes.set(stack); }
                    stack.push(tabbed.isInstance(param.thisObject)
                            && param.thisObject instanceof Activity activity
                            && !activity.isFinishing() && !activity.isDestroyed()
                            && param.args[0] instanceof Intent intent && isWebViewIntent(intent));
                }
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    var stack = scopes.get();
                    if (stack != null && !stack.isEmpty()) stack.pop();
                    if (stack == null || stack.isEmpty()) scopes.remove();
                }
            }));
            // The flag call may otherwise be inlined by ART. If deoptimization
            // cannot be requested, leave the original Chrome behavior intact.
            module.deoptimize(entry);
            installed = true;
            ChromeCompatibilityStatus.patch(ID, "対応済み");
            XposedBridge.log("External URL startup: scoped feature lookup hook installed");
        } catch (Throwable failure) {
            for (HookHandle handle : handles) {
                try { handle.unhook(); } catch (RuntimeException ignored) {}
            }
            ChromeCompatibilityStatus.patch(ID, "Hook失敗");
            XposedBridge.log("External URL startup install failed", failure);
        }
    }
}
