package com.atuy.chromemobilecompat;

import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.FindMethod;
import org.luckypray.dexkit.query.matchers.MethodMatcher;
import org.luckypray.dexkit.result.MethodData;
import org.luckypray.dexkit.result.FieldData;
import org.luckypray.dexkit.result.FieldUsingType;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.List;
import java.util.Map;

/** Chrome source semantics only. No R8 names, resource numbers, or version tables. */
final class PatchFingerprints {
    static final int SCHEMA = 3;
    static final String GUARD = "Extensions guard";
    static final String CORE = "Extensions";
    static final String OMNIBOX = "Omnibox";
    static final String IME = "IME";
    static final String TABLET = "org.chromium.chrome.browser.toolbar.top.ToolbarTablet";
    static final String POPUP = "Extension popup";
    static final String FAVICON = "Favicon";
    static final String TABBED = "org.chromium.chrome.browser.ChromeTabbedActivity";
    static final String MATCH = "org.chromium.components.omnibox.AutocompleteMatch";

    record Result(int count, Map<String, String> targets, String reason) {}
    interface Search { Result find(DexKitBridge bridge); }

    static List<MethodData> methods(DexKitBridge bridge, MethodMatcher matcher) {
        return bridge.findMethod(FindMethod.create().matcher(matcher));
    }

    static boolean sig(MethodData method, boolean stat, String result, String... params) {
        return method.isMethod() && Modifier.isStatic(method.getModifiers()) == stat
                && method.getReturnTypeName().equals(result)
                && method.getParamTypeNames().equals(java.util.Arrays.asList(params));
    }

    static Result choose(List<Map<String, String>> results, String reason) {
        List<Map<String, String>> distinct = results.stream().distinct().collect(java.util.stream.Collectors.toList());
        return new Result(distinct.size(), distinct.size() == 1 ? distinct.get(0) : values(), reason);
    }

    static List<MethodData> menuHandlers(DexKitBridge bridge) {
        return methods(bridge, MethodMatcher.create().declaredClass(TABBED)
                        .paramTypes("int", "boolean", "android.os.Bundle", null)
                        .returnType("boolean").usingEqStrings("MobileMenuExtensionsMenu"))
                .stream().filter(m -> !Modifier.isStatic(m.getModifiers())
                        && object(m.getParamTypeNames().get(3))).collect(java.util.stream.Collectors.toList());
    }

    static Result guard(DexKitBridge bridge) {
        var candidates = menuHandlers(bridge);
        if (candidates.isEmpty()) {
            // Older builds can inline/strip the metric. Without it, accept only
            // an unambiguous browser command override and retain the resource gate.
            candidates = methods(bridge, MethodMatcher.create().declaredClass(TABBED)
                            .paramTypes("int", "boolean", "android.os.Bundle", null)
                            .returnType("boolean"))
                    .stream().filter(m -> !Modifier.isStatic(m.getModifiers())
                            && object(m.getParamTypeNames().get(3))).collect(java.util.stream.Collectors.toList());
            return choose(candidates.stream().map(m -> values("menu", m.getDescriptor())).collect(java.util.stream.Collectors.toList()),
                    "unique browser command signature; runtime resource gate");
        }
        return choose(candidates.stream().map(m -> values("menu", m.getDescriptor())).collect(java.util.stream.Collectors.toList()),
                "Extensions menu metric + tabbed command signature");
    }

    static Result omnibox(DexKitBridge bridge) {
        var picks = new ArrayList<Map<String, String>>();
        for (MethodData metric : methods(bridge,
                MethodMatcher.create().usingEqStrings("Omnibox.EditUrlSuggestion.Tap"))) {
            for (MethodData eligibility : methods(bridge, MethodMatcher.create()
                    .declaredClass(metric.getClassName()).paramTypes(MATCH, "int").returnType("boolean"))) {
                if (!sig(eligibility, false, "boolean", MATCH, "int")) continue;
                for (MethodData capability : eligibility.getInvokes()) {
                    if (!sig(capability, true, "boolean", "android.content.Context")) continue;
                    boolean named = capability.getClassName().equals(
                            "org.chromium.components.omnibox.OmniboxCapabilities")
                            && capability.getName().equals("hasDesktopExperience");
                    boolean device = capability.getInvokes().stream().anyMatch(m ->
                            m.getClassName().equals("org.chromium.base.DeviceInfo")
                            && sig(m, true, "boolean"));
                    boolean form = capability.getInvokes().stream().anyMatch(m ->
                            m.getClassName().endsWith(".DeviceFormFactor")
                            && sig(m, true, "boolean", "android.content.Context"));
                    if (named || (device && form)) {
                        picks.add(values("eligibility", eligibility.getDescriptor(),
                                         "capability", capability.getDescriptor()));
                    }
                }
            }
        }
        return choose(picks, "Tap metric owner + eligibility signature + direct device capability call");
    }

    private static List<FieldData> reads(MethodData method) {
        return method.getUsingFields().stream()
                .filter(f -> f.getUsingType() == FieldUsingType.Read).map(f -> f.getField()).collect(java.util.stream.Collectors.toList());
    }

    private static boolean managerInitializer(MethodData method) {
        var p = method.getParamTypeNames();
        return method.isMethod() && !Modifier.isStatic(method.getModifiers())
                && method.getReturnTypeName().equals("void") && p.size() >= 8 && p.size() <= 12
                && p.indexOf("java.lang.Runnable") == 2
                && p.indexOf("android.view.View$OnClickListener") == 3;
    }

    static Result extensions(DexKitBridge bridge) {
        var picks = new ArrayList<Map<String, String>>();
        var keyDispatch = methods(bridge, MethodMatcher.create().declaredClass(TABBED)
                .name("dispatchKeyEvent").paramTypes("android.view.KeyEvent").returnType("boolean"));
        var keyFields = new HashSet<String>();
        for (var key : keyDispatch) for (var field : reads(key)) keyFields.add(field.getDescriptor());
        for (var menu : menuHandlers(bridge)) for (var field : reads(menu)) {
            if (!keyFields.contains(field.getDescriptor()) || Modifier.isStatic(field.getModifiers())) continue;
            var managerGetters = menu.getInvokes().stream().filter(m -> sig(m, false, field.getClassName())
                    && (m.getClassName().equals(TABBED)
                        || menu.getDeclaredClass().getSuperClass() != null
                            && m.getClassName().equals(menu.getDeclaredClass().getSuperClass().getName())
                        || m.getClassName().equals("org.chromium.chrome.browser.app.ChromeActivity")))
                    .map(MethodData::getDescriptor).distinct().collect(java.util.stream.Collectors.toList());
            if (managerGetters.size() != 1) continue;
            for (var writer : field.getWriters()) {
                if (!writer.getClassName().equals(field.getClassName()) || !managerInitializer(writer)) continue;
                var factories = methods(bridge, MethodMatcher.create().declaredClass(field.getTypeName())
                        .returnType(field.getTypeName()));
                for (var factory : factories) {
                    var args = factory.getParamTypeNames();
                    if (!Modifier.isStatic(factory.getModifiers()) || args.size() < 8
                            || !args.contains("android.view.ViewStub")
                            || !args.contains("org.chromium.ui.base.WindowAndroid")
                            || !args.contains("org.chromium.chrome.browser.profiles.Profile")) continue;
                    for (var get : factory.getCallers()) {
                        if (!get.getName().equals("get")
                                || !sig(get, false, "java.lang.Object")) continue;
                        var owner = get.getDeclaredClass();
                        if (owner == null || owner.getFields().stream()
                                .noneMatch(f -> f.getTypeName().equals(field.getClassName()))
                                || owner.getFields().stream()
                                .noneMatch(f -> f.getTypeName().equals("android.view.ViewStub"))) continue;
                        var result = new LinkedHashMap<String, String>();
                        result.put("menu", menu.getDescriptor());
                        result.put("coordinator", field.getDescriptor());
                        result.put("managerGetter", managerGetters.get(0));
                        result.put("initializer", writer.getDescriptor());
                        result.put("supplier", get.getDescriptor());
                        var tablet = bridge.getClassData(TABLET);
                        if (get.getOpNames().contains("check-cast") && tablet != null) {
                            var tabletTypes = new HashSet<String>();
                            for (var ancestor = tablet; ancestor != null && tabletTypes.add(ancestor.getName());
                                    ancestor = ancestor.getSuperClass()) {}
                            var toolbarFields = reads(get).stream().filter(f -> f.getClassName()
                                    .equals(field.getClassName()) && tabletTypes.contains(f.getTypeName()))
                                    .map(FieldData::getDescriptor).distinct().collect(java.util.stream.Collectors.toList());
                            if (toolbarFields.size() != 1) continue;
                            result.put("tablet", TABLET);
                            result.put("toolbarField", toolbarFields.get(0));
                        } else continue;
                        var task = methods(bridge, MethodMatcher.create().returnType("void")
                                .usingEqStrings("ChromeActivity.initializeChromeAndroidTask")).stream()
                                .filter(m -> !Modifier.isStatic(m.getModifiers()) && m.isMethod()).collect(java.util.stream.Collectors.toList());
                        if (task.size() == 1) result.put("task", task.get(0).getDescriptor());
                        picks.add(result);
                    }
                }
            }
        }
        return choose(picks, "same coordinator field read by menu and key dispatch, written by toolbar init, with factory/supplier edge");
    }

    static Result ime(DexKitBridge bridge) {
        String flag = "OmniboxDebounceKeyboardVisibility";
        var direct = methods(bridge, MethodMatcher.create().name("isDebounceKeyboardVisibilityEnabled")
                .paramCount(0).returnType("boolean")).stream()
                .filter(m -> sig(m, true, "boolean") && m.getClassName().endsWith(".OmniboxFeatures"))
                .map(m -> values("accessor", m.getDescriptor())).collect(java.util.stream.Collectors.toList());
        if (!direct.isEmpty()) return choose(direct, "source debounce accessor signature");
        var owners = methods(bridge, MethodMatcher.create().name("<clinit>").usingEqStrings(flag));
        var byPair = new HashMap<Map<String,String>,Set<String>>();
        for (var delayed : methods(bridge, MethodMatcher.create()
                .paramTypes("boolean").returnType("void").usingNumbers(150))) {
            if (!sig(delayed, false, "void", "boolean")
                    || delayed.getInvokes().stream().noneMatch(m -> m.getName().equals("postDelayed")
                        && m.getParamTypeNames().equals(java.util.Arrays.asList("java.lang.Runnable", "long")))) continue;
            for (var field : reads(delayed)) {
                if (!Modifier.isStatic(field.getModifiers()) || owners.stream()
                        .noneMatch(m -> m.getClassName().equals(field.getClassName()))) continue;
                for (var m : delayed.getInvokes()) {
                    if (sig(m, false, "boolean") && m.getClassName().equals(field.getTypeName())) {
                        var pair = values("accessor", m.getDescriptor(), "flag", field.getDescriptor());
                        byPair.computeIfAbsent(pair, ignored -> new HashSet<>()).add(delayed.getDescriptor());
                    }
                }
            }
        }
        return choose(byPair.entrySet().stream().filter(e -> e.getValue().size() >= 2)
                .map(Map.Entry::getKey).collect(java.util.stream.Collectors.toList()),
                "flag initializer literal + two 150ms delay readers + receiver-specific flag accessor");
    }

    static Result popup(DexKitBridge bridge) {
        var targets = methods(bridge, MethodMatcher.create()
                .declaredClass("org.chromium.chrome.browser.ui.extensions.ExtensionsToolbarBridge")
                .name("triggerPopup").returnType("void")
                .paramTypes("java.lang.String", null, "boolean")).stream()
                .filter(m -> !Modifier.isStatic(m.getModifiers()) && object(m.getParamTypeNames().get(1)))
                .map(m -> values("popup", m.getDescriptor())).collect(java.util.stream.Collectors.toList());
        return choose(targets, "Chromium JNI ABI and popup contents signature");
    }

    static Result favicon(DexKitBridge bridge) {
        var picks = new ArrayList<Map<String, String>>();
        final String bitmap = "android.graphics.Bitmap", url = "org.chromium.url.GURL";
        for (var method : methods(bridge, MethodMatcher.create()
                .returnType(bitmap).paramTypes((String) null, "boolean"))) {
            var args = method.getParamTypeNames();
            if (!sig(method, true, bitmap, args.get(0), "boolean") || !object(args.get(0))) continue;
            String tab = args.get(0), owner = method.getClassName();
            var members = method.getDeclaredClass().getMethods();
            if (members.stream().filter(m -> sig(m, true, "void", tab, bitmap, url)).count() != 1) continue;
            var getters = members.stream().filter(m -> sig(m, true, owner, tab)).collect(java.util.stream.Collectors.toList());
            if (getters.size() < 2) continue;
            var parent = method.getDeclaredClass().getSuperClass();
            var from = getters.stream().filter(m -> m.getOpNames().contains("new-instance")
                    && (m.getInvokes().stream().anyMatch(v -> v.isConstructor()
                            && v.getClassName().equals(owner))
                        || parent != null && m.getInvokes().stream().anyMatch(v -> v.isConstructor()
                            && v.getClassName().equals(parent.getName()))
                            && m.getInvokes().stream().anyMatch(v -> !v.getDescriptor().equals(m.getDescriptor())
                                && sig(v, true, owner, tab))
                            && m.getUsingFields().stream().anyMatch(f ->
                                f.getUsingType() == FieldUsingType.Write
                                && f.getField().getClassName().equals(owner))))
                    .collect(java.util.stream.Collectors.toList());
            if (from.size() != 1) continue;
            var pair = new LinkedHashMap<String,String>();
            pair.put("bitmap", method.getDescriptor());
            pair.put("from", from.get(0).getDescriptor());
            var async = methods(bridge, MethodMatcher.create().declaredClass(owner).paramCount(0)
                    .usingEqStrings("Not eligible for favicon")).stream()
                    .filter(m -> m.isMethod() && !Modifier.isStatic(m.getModifiers())
                            && object(m.getReturnTypeName())).collect(java.util.stream.Collectors.toList());
            if (async.size() == 1) {
                pair.put("async", async.get(0).getDescriptor());
                var local = async.get(0).getInvokes().stream().filter(m -> {
                    var q = m.getParamTypeNames();
                    return q.size() == 5 && q.get(0).equals("org.chromium.chrome.browser.profiles.Profile")
                        && q.get(1).equals(url) && q.get(2).equals("int") && q.get(3).equals("boolean")
                        && object(q.get(4)) && sig(m, false, "boolean", q.toArray(new String[0]));
                }).collect(java.util.stream.Collectors.toList());
                if (local.size() == 1) {
                    var cls = local.get(0).getDeclaredClass();
                    var close = cls.getMethods().stream().filter(m -> sig(m, false, "void"))
                            .collect(java.util.stream.Collectors.toList());
                    if (close.size() == 1 && cls.getMethods().stream().filter(m ->
                            m.isConstructor() && m.getParamCount() == 0).count() == 1
                            && cls.getFields().stream().anyMatch(f -> f.getTypeName().equals("long"))) {
                        pair.put("local", local.get(0).getDescriptor());
                        pair.put("close", close.get(0).getDescriptor());
                    }
                }
            }
            picks.add(pair);
        }
        return choose(picks, "bitmap/callback/factory signatures and constructor edge; local helper only from actual async call");
    }

    static boolean object(String type) {
        return type.indexOf('.') >= 0 || type.length() > 1 && !type.endsWith("[]")
                && !java.util.Arrays.asList("void", "int", "long", "byte", "char", "float", "double",
                            "short", "boolean").contains(type);
    }

    private static Map<String,String> values(String... entries) {
        var result = new LinkedHashMap<String,String>();
        for (int i = 0; i < entries.length; i += 2) result.put(entries[i], entries[i+1]);
        return result;
    }

    // Chrome 160.0.8195.35 has the exact flag literal inside the Android
    // onNewIntent(Intent) override, followed by an instance (String)boolean
    // feature lookup and the two-Intent delegate. Never guess R8 names.
    static Result externalIntent(DexKitBridge bridge) {
        var matches = new ArrayList<Map<String, String>>();
        var tabbed = bridge.getClassData(TABBED);
        if (tabbed == null) return choose(matches, "Tabbed activity unavailable");
        var owners = new java.util.HashSet<String>();
        for (var type = tabbed; type != null && owners.add(type.getName());
                type = type.getSuperClass()) {}
        for (var entry : methods(bridge, MethodMatcher.create()
                .name("onNewIntent").paramTypes("android.content.Intent").returnType("void")
                .usingEqStrings("IgnoreNewIntentsDuringStartup"))) {
            if (!owners.contains(entry.getClassName())
                    || !sig(entry, false, "void", "android.content.Intent")) continue;
            var calls = entry.getInvokes();
            if (calls.stream().noneMatch(m -> m.getName().equals("getIntent")
                    && m.getParamTypeNames().isEmpty()
                    && m.getReturnTypeName().equals("android.content.Intent"))) continue;
            if (calls.stream().noneMatch(m -> m.getClassName().equals(entry.getClassName())
                    && sig(m, false, "void", "android.content.Intent",
                            "android.content.Intent"))) continue;
            for (var accessor : calls) {
                if (sig(accessor, false, "boolean", "java.lang.String")
                        || sig(accessor, true, "boolean", "java.lang.String")) {
                    matches.add(Map.of("entry", entry.getDescriptor(), "accessor",
                            accessor.getDescriptor(), "static",
                            Boolean.toString(java.lang.reflect.Modifier.isStatic(accessor.getModifiers()))));
                }
            }
        }
        return choose(matches,
                "tabbed ancestor lifecycle override + exact startup flag + two-Intent delegate + unique string feature lookup");
    }

    private PatchFingerprints() {}
}
