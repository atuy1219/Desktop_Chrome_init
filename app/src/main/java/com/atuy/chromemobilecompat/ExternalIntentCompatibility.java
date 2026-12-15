package com.atuy.chromemobilecompat;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.Bundle;
import android.content.Intent;

import com.atuy.chromemobilecompat.compat.XC_MethodHook;
import com.atuy.chromemobilecompat.compat.XposedBridge;

import io.github.libxposed.api.XposedInterface.HookHandle;
import io.github.libxposed.api.XposedModule;

import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;

/** Preserve ordinary web VIEW intents during startup without replaying them. */
final class ExternalIntentCompatibility {
    static final String ID = "External URL startup";
    private static final String FLAG = "IgnoreNewIntentsDuringStartup";
    private static boolean installed;
    private static boolean frameworkTraceInstalled;

    private ExternalIntentCompatibility() {}

    private static boolean isWebViewIntent(Intent intent) {
        if (intent == null || !Intent.ACTION_VIEW.equals(intent.getAction())
                || intent.getData() == null) return false;
        String scheme = intent.getData().getScheme();
        return "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
    }

    private static boolean tabbedActivity(Activity activity) {
        for (Class<?> type = activity.getClass(); type != null; type = type.getSuperclass()) {
            if (PatchFingerprints.TABBED.equals(type.getName())) return true;
        }
        return false;
    }

    private static String state(Activity activity, Intent incoming) {
        Intent current = activity.getIntent();
        return " activity=" + Integer.toHexString(System.identityHashCode(activity))
                + " task=" + activity.getTaskId()
                + " web=" + isWebViewIntent(incoming)
                + " currentWeb=" + isWebViewIntent(current)
                + " sameData=" + (current != null && incoming != null
                        && java.util.Objects.equals(current.getData(), incoming.getData()))
                + " finishing=" + activity.isFinishing()
                + " destroyed=" + activity.isDestroyed();
    }

    // Install before Chrome's Activity is created, even if DEX resolution fails.
    // Observe only tabbed Activity lifecycle and intent delivery; never log URLs,
    // Intent extras, referrer, action strings or other browsing content.
    static void installFrameworkTrace() {
        if (frameworkTraceInstalled) return;
        frameworkTraceInstalled = true;
        int count = 0;
        for (Method method : Instrumentation.class.getDeclaredMethods()) {
            String name = method.getName();
            Class<?>[] types = method.getParameterTypes();
            if (types.length == 0 || types[0] != Activity.class) continue;
            boolean delivery = name.equals("callActivityOnNewIntent")
                    && types.length >= 2 && Intent.class.isAssignableFrom(types[1]);
            boolean create = name.equals("callActivityOnCreate")
                    && types.length >= 2 && types[1] == Bundle.class;
            boolean resume = name.equals("callActivityOnResume") && types.length == 1;
            if (!delivery && !create && !resume) continue;
            try {
                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        if (!(param.args[0] instanceof Activity activity)
                                || !tabbedActivity(activity)) return;
                        Intent incoming = delivery && param.args[1] instanceof Intent intent
                                ? intent : activity.getIntent();
                        XposedBridge.log("External URL trace: framework " + name
                                + (delivery ? " input=" + types[1].getSimpleName() : "")
                                + (create ? " restored=" + (param.args[1] != null) : "")
                                + state(activity, incoming));
                    }
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        if (!(param.args[0] instanceof Activity activity)
                                || !tabbedActivity(activity)) return;
                        XposedBridge.log("External URL trace: framework " + name
                                + " returned exception=" + (param.getThrowable() != null));
                    }
                });
                count++;
            } catch (Throwable failure) {
                XposedBridge.log("External URL trace: unavailable " + name, failure);
            }
        }
        XposedBridge.log("External URL trace: framework hooks=" + count);
    }

    static void install(PatchRuntime runtime, XposedModule module) {
        if (installed || module == null) return;
        var hits = runtime.resolve(ID, PatchFingerprints::externalIntent, h -> {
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
                    if (!FLAG.equals(param.args[0]) || stack == null || stack.isEmpty()) return;
                    XposedBridge.log("External URL trace: flag original=" + param.getResult()
                            + " eligible=" + Boolean.TRUE.equals(stack.peek())
                            + " exception=" + (param.getThrowable() != null));
                    if (!Boolean.TRUE.equals(stack.peek()) || param.getThrowable() != null
                            || !Boolean.TRUE.equals(param.getResult())) return;
                    param.setResult(false);
                    XposedBridge.log("External URL startup: prevented startup-only VIEW intent discard");
                }
            }));
            handles.add(XposedBridge.hookMethod(entry, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    var stack = scopes.get();
                    if (stack == null) { stack = new ArrayDeque<>(); scopes.set(stack); }
                    boolean eligible = tabbed.isInstance(param.thisObject)
                            && param.thisObject instanceof Activity activity
                            && !activity.isFinishing() && !activity.isDestroyed()
                            && param.args[0] instanceof Intent intent && isWebViewIntent(intent)
                            && (activity.getIntent() == null || !java.util.Objects.equals(
                                    activity.getIntent().getData(), intent.getData()));
                    stack.push(eligible);
                    if (param.thisObject instanceof Activity a && tabbed.isInstance(a)) {
                        XposedBridge.log("External URL trace: Chrome onNewIntent eligible=" + eligible
                                + state(a, (Intent) param.args[0]));
                    }
                }
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    var stack = scopes.get();
                    if (param.thisObject instanceof Activity a && tabbed.isInstance(a)) {
                        XposedBridge.log("External URL trace: Chrome onNewIntent returned exception="
                                + (param.getThrowable() != null));
                    }
                    if (stack != null && !stack.isEmpty()) stack.pop();
                    if (stack == null || stack.isEmpty()) scopes.remove();
                }
            }));
            // Report the actual libxposed deoptimization result, not just exceptions.
            boolean deoptimized = module.deoptimize(entry);
            XposedBridge.log("External URL trace: entry deoptimized=" + deoptimized);
            if (!deoptimized) {
                XposedBridge.log("External URL trace: entry deoptimization not confirmed; override remains conditional");
            }
            // The unique same-owner two-Intent delegate was also part of the
            // fingerprint. Observe it only when the reflection shape is unique.
            var delegates = new ArrayList<Method>();
            for (Method m : entry.getDeclaringClass().getDeclaredMethods()) {
                if (!java.lang.reflect.Modifier.isStatic(m.getModifiers())
                        && m.getReturnType() == void.class
                        && java.util.Arrays.equals(m.getParameterTypes(), new Class<?>[]{Intent.class, Intent.class})) {
                    delegates.add(m);
                }
            }
            if (delegates.size() == 1) {
                try {
                    handles.add(XposedBridge.hookMethod(delegates.get(0), new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam param) {
                            if (!(param.thisObject instanceof Activity a) || !tabbed.isInstance(a)) return;
                            XposedBridge.log("External URL trace: two-Intent delegate first"
                                    + state(a, (Intent) param.args[0]) + " secondWeb="
                                    + isWebViewIntent((Intent) param.args[1]));
                        }
                    }));
                } catch (Throwable failure) {
                    XposedBridge.log("External URL trace: delegate hook unavailable", failure);
                }
            } else {
                XposedBridge.log("External URL trace: delegate candidates=" + delegates.size());
            }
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
