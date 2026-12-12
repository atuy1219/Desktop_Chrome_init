# Chrome Desktop 160 fingerprint migration

Reference: [NexAlloy patch executor](https://github.com/NexAlloy/NexAlloy/blob/e1443f257507d7c60202cd8d21ea0294f15c1b32/app/src/main/java/io/github/nexalloy/PatchExecutor.kt), [its development guide](https://github.com/NexAlloy/NexAlloy/blob/e1443f257507d7c60202cd8d21ea0294f15c1b32/DEVELOPMENT.md) and [DexKit 2.3.1](https://github.com/LuckyPray/DexKit/releases/tag/2.3.1). NexAlloy separates patches and matchers, isolates patch errors and closes its bridge after execution. Its cache uses host update time and module revision and indexes sourceDir only; we do not copy that assumption for isolated splits.

Chromium references: [ToolbarManager](https://github.com/chromium/chromium/blob/160.0.8195.35/chrome/android/java/src/org/chromium/chrome/browser/toolbar/ToolbarManager.java#L2790-L2840) and [ChromeTabbedActivity](https://github.com/chromium/chromium/blob/160.0.8195.35/chrome/android/java/src/org/chromium/chrome/browser/ChromeTabbedActivity.java#L4892-L4904).

## Verified against installed package data

Chrome Desktop 160.0.8195.35 (819503574), arm64. The five APKs include base, chrome, ja, dev_ui and on_demand; four carry DEX. No APK bytes are stored in this repository or sent to CI.

| Selector | Candidates | Main evidence |
|---|---:|---|
| Extensions guard | 1 | Tabbed activity, command signature and the Extensions menu metric |
| Extensions core | 1 | Same field read in menu and key dispatch, no-arg manager getter, initializer write, and supplier → factory |
| Extension popup | 1 | Chromium JNI bridge class, name and contents signature |
| Omnibox | 1 | Tap owner's eligibility signature and direct call to the device capability predicate |
| IME | 1 | Feature flag owner and two 150 ms View delay sites; accessor defined in another split |
| Favicon | 1 | Native Bitmap/Tab and callback signatures, creation/call edges, and proven async local-DB call |

0.5.10 did not match Chrome 160: R8 inlined the Extensions coordinator getter/menu call. The menu reads the manager's field directly and dispatches via a posted runnable. Copy/Edit metrics moved out of the Tab suggestion's class. IME's accessor was inlined into callers; the shared feature method must only be overridden for the matching receiver.

The host probe in `tools/FingerprintProbe.java` can be compiled with `PatchFingerprints.java` and `DexKitSession.java` against classes.jar from the DexKit AAR, and run with a Linux build of matching DexKit JNI and its Kotlin/FlatBuffers dependencies. Arguments are the APK paths. It demands one candidate per selector. Cache tests: `python3 tools/test_patch_cache.py`.

## Remaining stable identifiers and risks

- Startup: `com.android.chrome`, ChromeTabbedActivity boundary, Android Application/Instrumentation lifecycle, and the stable ToolbarTablet type for the supplier bridge. Reflection must agree with the loader and signatures. Some host-specific lifecycle paths may run before we reach the split loader.
- Extensions/Bottom Bar: standard Java Supplier ABI, resource names for the menu, ViewStub, root, actions and Bottom Bar buttons; runtime toolbar hierarchy, Android view/layout callbacks, and capture semantics. No APK resource-number or obfuscated-name tables. Existing bounded view retries have not become part of the startup scan.
- Popup: JNI-bound ExtensionsToolbarBridge.triggerPopup and Android PopupWindow.dismiss; legacy reconciliation still tries named coordinator API and concrete view roles.
- Omnibox, candidate card, clipboard: Android focus hooks, JNI-stable AutocompleteMatch and GURL, public resource names, existing RecyclerView view types and row semantics, Live Tab/Profile APIs and local fallback. Clipboard still fails closed for unverified profiles.
- IME: the feature marker, UI handler shape and 150 ms behavior are stable semantic anchors, not a guarantee. If Chromium changes all of them, the patch must fail closed; it does not override a shared flag globally.
- Favicon: stable Bitmap/GURL/Profile and Promise continuation conventions still matter. The native probe remains diagnostic-only, separate from Java search. No fixed native offsets.
- Hot cache avoids opening APK ZIPs; it trusts package-manager APK immutability and compares file identity/stat metadata, including ctime where available. DEX CRCs are computed on a cold save, not on every launch. A browser-start cold miss must currently index synchronously before the initializer is called. Memory/latency on phone must be measured.
- Vector on device: verify JNI load and page-size/namespace compatibility, warm/cold startup, first updated-version dialog, Extensions menu/tap/popup/dismiss, Bottom Bar relocation, Omnibox edit eligibility, IME show/hide, current page card, clipboard behavior in incognito, and Favicon local-database fallback. A unique DEX result is not confirmation that the Java or UI hooks execute.
