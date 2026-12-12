package com.atuy.chromemobilecompat;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;
import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.FindClass;
import org.luckypray.dexkit.query.matchers.ClassMatcher;
import org.luckypray.dexkit.query.matchers.MethodMatcher;

final class PhoneFingerprints {
    static final String DEVTOOLS = "DevTools";
    static final String CONTEXT = "長押しメニュー";
    static final String PARAMS = "org.chromium.components.embedder_support.contextmenu.ContextMenuParams";
    static final String HELPER = "org.chromium.chrome.browser.contextmenu.ContextMenuHelper";
    static final String WEB_CONTENTS = "org.chromium.content_public.browser.WebContents";
    static final String PROFILE = "org.chromium.chrome.browser.profiles.Profile";
    static final String TABLET = "org.chromium.ui.base.DeviceFormFactor";
    static final String ACTIVITY = "android.app.Activity", ANDROID_CONTEXT = "android.content.Context";
    static final String MENU_ACTION = "MobileMenuDevTools";
    static final int LONG_PRESS = 5, LONG_TAP = 6; // ui/base/mojom/menu_source_type.mojom, not a resource ID.

    private PhoneFingerprints() {}

    static PatchFingerprints.Result devtools(DexKitBridge bridge) {
        var targets = new ArrayList<Map<String,String>>();
        for (var availability : PatchFingerprints.methods(bridge, MethodMatcher.create()
                .returnType("boolean").paramCount(1).usingEqStrings("AndroidDevToolsFrontend"))) {
            if (!PatchFingerprints.sig(availability, true, "boolean", ACTIVITY)
                    && !PatchFingerprints.sig(availability, true, "boolean", ANDROID_CONTEXT)) continue;
            var tablet = availability.getInvokes().stream().filter(m ->
                    m.getClassName().equals(TABLET)
                    && PatchFingerprints.sig(m, true, "boolean", ANDROID_CONTEXT))
                    .map(m -> m.getDescriptor()).distinct().collect(Collectors.toList());
            if (tablet.size() != 1) continue;
            var allowed = availability.getCallers().stream().filter(m ->
                    PatchFingerprints.sig(m, true, "boolean", ACTIVITY, PROFILE, WEB_CONTENTS)
                    || PatchFingerprints.sig(m, true, "boolean", ANDROID_CONTEXT, PROFILE, WEB_CONTENTS))
                    .filter(m -> m.getCallers().stream().anyMatch(c -> c.getUsingStrings().contains(MENU_ACTION)))
                    .map(m -> m.getDescriptor()).distinct().collect(Collectors.toList());
            if (allowed.size() == 1) {
                var map = new LinkedHashMap<String,String>();
                map.put("availability", availability.getDescriptor()); map.put("tablet", tablet.get(0));
                map.put("policyCaller", allowed.get(0));
                var submenus = PatchFingerprints.methods(bridge, MethodMatcher.create()
                        .returnType("boolean").paramTypes(ANDROID_CONTEXT)
                        .usingEqStrings("SubmenusInAppMenu", "SubmenusInAppMenuLff"))
                        .stream().filter(m -> PatchFingerprints.sig(m, true, "boolean", ANDROID_CONTEXT)
                                && m.getCallers().stream().anyMatch(c -> c.getUsingStrings()
                                        .contains("MobileMenuDefaultBrowserPromoShown")))
                        .collect(Collectors.toList());
                if (submenus.size() == 1) map.put("submenus", submenus.get(0).getDescriptor());
                targets.add(map);
            }
        }
        return PatchFingerprints.choose(targets, "DevTools feature check and native menu policy caller");
    }

    static PatchFingerprints.Result touchContext(DexKitBridge bridge) {
        var matches = new ArrayList<Map<String,String>>();
        var create = PatchFingerprints.methods(bridge, MethodMatcher.create().declaredClass(PARAMS)
                .name("create").returnType(PARAMS).paramTypes("org.jni_zero.JniUniquePtr",
                        "org.chromium.ui.listmenu.MenuModelBridge", "int", "int",
                        "org.chromium.url.GURL", "org.chromium.url.GURL", "java.lang.String",
                        "org.chromium.url.GURL", "org.chromium.url.GURL", "java.lang.String",
                        "org.chromium.url.GURL", "int", "boolean", "int", "int", "int",
                        "boolean", "boolean", "org.chromium.content_public.browser.AdditionalNavigationParams",
                        "boolean")).stream().filter(m -> Modifier.isStatic(m.getModifiers()))
                .collect(Collectors.toList());
        var show = PatchFingerprints.methods(bridge, MethodMatcher.create().declaredClass(HELPER)
                .name("showContextMenu").returnType("void").paramTypes(PARAMS,
                        "org.chromium.content_public.browser.RenderFrameHost", "android.view.View", "float"))
                .stream().filter(m -> !Modifier.isStatic(m.getModifiers()))
                .collect(Collectors.toList());
        if (create.size() != 1 || show.size() != 1)
            return new PatchFingerprints.Result(Math.max(create.size(),show.size()) > 1 ? 2 : 0,
                    java.util.Collections.emptyMap(), "context menu JNI identity");
        for (var call : show.get(0).getInvokes().stream().distinct().collect(Collectors.toList())) {
            if (!PatchFingerprints.sig(call, false, "java.util.List") || call.getDeclaredClass() == null
                    || !Modifier.isInterface(call.getDeclaredClass().getModifiers())) continue;
            var appBuilders = new ArrayList<String>();
            for (var impl : bridge.findClass(FindClass.create()
                    .matcher(ClassMatcher.create().addInterface(call.getClassName())))) {
                if (Modifier.isAbstract(impl.getModifiers()) || impl.getFields().stream()
                        .filter(f -> f.getTypeName().equals(PARAMS)
                                && !Modifier.isStatic(f.getModifiers())).count() != 1) continue;
                var body = impl.getMethods().stream().filter(m -> m.getName().equals(call.getName())
                        && PatchFingerprints.sig(m, false, "java.util.List")
                        && !Modifier.isAbstract(m.getModifiers())).collect(Collectors.toList());
                if (body.size() == 1) appBuilders.add(body.get(0).getDescriptor());
            }
            if (appBuilders.isEmpty()) continue;
            java.util.Collections.sort(appBuilders);
            var map = new LinkedHashMap<String,String>();
            map.put("create", create.get(0).getDescriptor());
            map.put("show", show.get(0).getDescriptor());
            for (int i=0; i<appBuilders.size(); i++) map.put("build" + i, appBuilders.get(i));
            matches.add(map);
        }
        return PatchFingerprints.choose(matches, "native context-menu lifecycle and concrete Java builders");
    }
}
