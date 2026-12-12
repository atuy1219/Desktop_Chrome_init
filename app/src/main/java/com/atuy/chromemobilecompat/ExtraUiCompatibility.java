package com.atuy.chromemobilecompat;

import android.content.Intent;
import com.atuy.chromemobilecompat.compat.XposedBridge;

final class ExtraUiCompatibility {
    static volatile boolean lensIntentProtocol;

    static void install(PatchRuntime runtime) {
        String lens = ExtraUiFingerprints.LENS;
        if (!lensIntentProtocol) {
            var hit = runtime.resolve(lens, ExtraUiFingerprints::lens, h -> {
                // The intent builder is an anchor only, never invoked or hooked.
                if (runtime.method(h, "intent", false).getReturnType() != Intent.class)
                    throw new NoSuchMethodException("Lens intent");
            });
            if (hit != null) {
                lensIntentProtocol = true;
                ChromeCompatibilityStatus.patch(lens, "対応済み");
            }
        }
        String sites = ExtraUiFingerprints.SITES;
        if (!MostVisitedFallback.captureReady()) {
            var hit = runtime.resolve(sites, ExtraUiFingerprints::sites, h -> MostVisitedFallback.bind(runtime, h));
            if (hit != null) {
                try {
                    MostVisitedFallback.installCapture(MostVisitedFallback.bind(runtime, hit));
                    ChromeCompatibilityStatus.patch(sites, "対応済み");
                } catch (Throwable error) {
                    XposedBridge.log("Most visited callback unavailable", error);
                    ChromeCompatibilityStatus.patch(sites, "Hook失敗");
                }
            }
        }
    }

    private ExtraUiCompatibility() {}
}
