package com.atuy.chromemobilecompat;

import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.matchers.MethodMatcher;
import org.luckypray.dexkit.result.FieldUsingType;
import java.lang.reflect.Modifier;

import java.util.ArrayList;
import java.util.Map;

final class ExtraUiFingerprints {
    static final String LENS = "Clipboard image";
    static final String SITES = "Most visited";
    static final String PROFILE = "org.chromium.chrome.browser.profiles.Profile";
    private static final String GURL = "org.chromium.url.GURL";

    static PatchFingerprints.Result lens(DexKitBridge bridge) {
        var picks = new ArrayList<Map<String, String>>();
        for (var method : PatchFingerprints.methods(bridge, MethodMatcher.create()
                .returnType("android.content.Intent").usingEqStrings("googleapp://lens",
                        "LensBitmapUriKey", "IncognitoUriKey", "com.google.android.googlequicksearchbox"))) {
            picks.add(Map.of("intent", method.getDescriptor()));
        }
        return PatchFingerprints.choose(picks, "Lens intent scheme + bitmap / incognito keys + Google app");
    }

    static PatchFingerprints.Result sites(DexKitBridge bridge) {
        var picks = new ArrayList<Map<String, String>>();
        for (var callback : PatchFingerprints.methods(bridge, MethodMatcher.create()
                .name("onURLsAvailable").paramTypes("boolean", "java.util.List").returnType("void"))) {
            if (!PatchFingerprints.sig(callback, false, "void", "boolean", "java.util.List")) continue;
            var owner = callback.getDeclaredClass();
            if (owner == null || owner.getMethods().stream().noneMatch(m ->
                    PatchFingerprints.sig(m, false, "void", GURL))) continue;
            for (var factory : owner.getMethods()) {
                var result = factory.getReturnTypeName();
                if (!factory.getName().equals("makeSiteSuggestion")
                        || !PatchFingerprints.sig(factory, true, result, "java.lang.String", GURL,
                        "int", "int", "int")) continue;
                if (factory.getInvokes().stream().noneMatch(m -> m.isConstructor()
                        && m.getClassName().equals(result)
                        && m.getParamTypeNames().equals(factory.getParamTypeNames()))) continue;
                for (var used : callback.getUsingFields()) {
                    var observer = used.getField();
                    if (used.getUsingType() != FieldUsingType.Read
                            || !observer.getClassName().equals(owner.getName())
                            || Modifier.isStatic(observer.getModifiers())) continue;
                    var observerType = bridge.getClassData(observer.getTypeName());
                    if (observerType == null) continue;
                    for (var delegate : observerType.getFields()) {
                        if (Modifier.isStatic(delegate.getModifiers())) continue;
                        var delegateType = bridge.getClassData(delegate.getTypeName());
                        if (delegateType == null) continue;
                        var links = delegateType.getFields().stream().filter(f ->
                                !Modifier.isStatic(f.getModifiers()) && f.getTypeName().equals(owner.getName())).collect(java.util.stream.Collectors.toList());
                        var profiles = delegateType.getFields().stream().filter(f ->
                                !Modifier.isStatic(f.getModifiers()) && f.getTypeName().equals(PROFILE)).collect(java.util.stream.Collectors.toList());
                        if (links.size() != 1 || profiles.size() != 1) continue;
                        picks.add(Map.of("callback", callback.getDescriptor(), "factory", factory.getDescriptor(),
                                "observer", observer.getDescriptor(), "delegate", delegate.getDescriptor(),
                                "link", links.get(0).getDescriptor(), "profile", profiles.get(0).getDescriptor()));
                    }
                }
            }
        }
        return PatchFingerprints.choose(picks, "JNI NTP callback/factory + observer delegate with bridge backreference and Profile");
    }

    private ExtraUiFingerprints() {}
}
