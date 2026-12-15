package com.atuy.chromemobilecompat;

import java.util.Arrays;

public class FingerprintProbe {
    public static void main(String[] paths) throws Exception {
        System.loadLibrary("dexkit");
        try (DexKitSession session = new DexKitSession(Arrays.asList(paths))) {
            var bridge = session.bridge();
            inspect("externalIntent", PatchFingerprints::externalIntent, bridge);
            inspect("guard", PatchFingerprints::guard, bridge);
            inspect("extensions", PatchFingerprints::extensions, bridge);
            inspect("omnibox", PatchFingerprints::omnibox, bridge);
            inspect("ime", PatchFingerprints::ime, bridge);
            inspect("favicon", PatchFingerprints::favicon, bridge);
            inspect("popup", PatchFingerprints::popup, bridge);
            inspect("devtools", PhoneFingerprints::devtools, bridge);
            inspect("touchContext", PhoneFingerprints::touchContext, bridge);
            inspect("clipboardImage", ExtraUiFingerprints::lens, bridge);
            inspect("mostVisited", ExtraUiFingerprints::sites, bridge);
        }
    }
    private static void inspect(String id, PatchFingerprints.Search query,
                                org.luckypray.dexkit.DexKitBridge bridge) {
        long start = System.nanoTime();
        try {
            var answer = query.find(bridge);
            System.out.printf("%s count=%d elapsedMs=%.2f %s %s%n",
                    id, answer.count(), (System.nanoTime()-start)/1e6, answer.reason(), answer.targets());
            if (answer.count() != 1) throw new IllegalStateException(id + " not unique");
        } catch (Throwable t) {
            throw new IllegalStateException(id, t);
        }
    }
}
