package com.atuy.chromemobilecompat;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.Resources;
import android.content.pm.ApplicationInfo;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewStub;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

import com.atuy.chromemobilecompat.compat.IXposedHookLoadPackage;
import com.atuy.chromemobilecompat.compat.XC_MethodHook;
import com.atuy.chromemobilecompat.compat.XposedBridge;
import com.atuy.chromemobilecompat.compat.XposedHelpers;
import com.atuy.chromemobilecompat.compat.callbacks.XC_LoadPackage;

/**
 * Version-independent repair for Google Chrome Desktop Android builds running
 * on phone layouts.
 *
 * R8 symbols are resolved from the installed Chrome DEX at runtime. Normal
 * operation therefore does not depend on obfuscated class, field, method, or
 * synthetic-class names.
 */
public final class ChromeInitHook implements IXposedHookLoadPackage {
    private static final String TAG = "ChromeMobileCompat";
    private static final String TARGET_PACKAGE = "com.android.chrome";

    private static volatile ClassLoader chromeClassLoader;
    private static volatile ChromeDexResolver.Symbols resolvedSymbols;
    private static volatile Class<?> toolbarManagerClass;

    private static final String BUILD_MARKER = "0.5.10-coordinator-resolution";
    private static final Object INSTALL_LOCK = new Object();
    private static volatile boolean attachBootstrapInstalled;
    private static volatile boolean emergencyMenuGuardInstalled;
    private static volatile boolean extensionSupplierBridgeInstalled;
    private static volatile boolean toolbarInitializationHookInstalled;
    private static volatile boolean featureHooksInstalled;
    private static volatile String coreHookFailure = "";
    private static volatile boolean structuralResolutionTerminal;
    private static String previousStructuralFailure;
    private static ClassLoader structuralLoader;
    private static String structuralBaseApk;
    private static String[] structuralSplitApks;
    private static int repeatedStructuralFailures;

    static boolean isStructuralResolutionTerminal() {
        return structuralResolutionTerminal;
    }

    static String coreHookFailure() {
        return coreHookFailure;
    }

    private static volatile String lastRepairFailure = "repair not attempted";

    private static final ThreadLocal<Boolean> EXTENSIONS_ACTION =
            new ThreadLocal<>();

    private static final ThreadLocal<ToolbarSwap> TOOLBAR_SWAP =
            new ThreadLocal<>();

    private static final Map<Activity, Object> ACTIVE_TOOLBAR_MANAGERS =
            Collections.synchronizedMap(new WeakHashMap<>());

    private static final Map<Object, Object[]> INITIALIZE_ARGUMENTS =
            Collections.synchronizedMap(new WeakHashMap<>());

    private static final Map<Activity, Object> ACTIVE_COORDINATORS =
            Collections.synchronizedMap(new WeakHashMap<>());

    private static final Map<Activity, Object> ACTIVE_EXTENSION_BRIDGES =
            Collections.synchronizedMap(new WeakHashMap<>());

    private static final Map<View, Boolean> BOTTOM_BAR_SLOT_HOOKS =
            Collections.synchronizedMap(new WeakHashMap<>());

    private static final Map<View, Boolean> TEMP_POPOUT_ACTION_LISTS =
            Collections.synchronizedMap(new WeakHashMap<>());

    private static final Map<View, Integer> TEMP_POPOUT_BASE_ACTION_COUNTS =
            Collections.synchronizedMap(new WeakHashMap<>());

    private static final Map<View, Boolean> CUSTOM_TAB_LAYOUT_HOOKS =
            Collections.synchronizedMap(new WeakHashMap<>());

    private static final Map<View, View> CUSTOM_TAB_EXTENSION_BUTTONS =
            Collections.synchronizedMap(new WeakHashMap<>());

    public static boolean isExtensionsMenuGuardInstalled() {
        return emergencyMenuGuardInstalled;
    }

    public static boolean isFullFeatureHooksInstalled() {
        return featureHooksInstalled
                && extensionSupplierBridgeInstalled
                && toolbarInitializationHookInstalled;
    }

    private static final class ToolbarSwap {
        final Object manager;
        final Field toolbarField;
        final ViewGroup realToolbar;
        final ViewGroup temporaryToolbar;

        ToolbarSwap(
                Object manager,
                Field toolbarField,
                ViewGroup realToolbar,
                ViewGroup temporaryToolbar) {
            this.manager = manager;
            this.toolbarField = toolbarField;
            this.realToolbar = realToolbar;
            this.temporaryToolbar = temporaryToolbar;
        }
    }

    private static final class GraphNode {
        final Object value;
        final int depth;

        GraphNode(Object value, int depth) {
            this.value = value;
            this.depth = depth;
        }
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TARGET_PACKAGE.equals(lpparam.packageName)
                || !TARGET_PACKAGE.equals(lpparam.processName)) {
            return;
        }

        chromeClassLoader = lpparam.classLoader;
        log("loading " + BUILD_MARKER + " into " + lpparam.processName);

        // Vector/LSPosed variants can expose an incomplete or null
        // LoadPackageParam.appInfo during the early legacy callback. Never make
        // the entire module depend on that timing. Application.attach() gives
        // us the final Context, ApplicationInfo and ClassLoader before Chrome's
        // toolbar/activity initialization.
        installApplicationAttachBootstrap();

        boolean initializedFromCurrentApplication = false;
        try {
            Application current = getCurrentApplication();
            if (current != null
                    && TARGET_PACKAGE.equals(current.getPackageName())) {
                ClassLoader loader = current.getClassLoader();
                if (loader == null) {
                    loader = lpparam.classLoader;
                }
                chromeClassLoader = loader;
                initializeChromeHooks(
                        loader,
                        current.getApplicationInfo(),
                        "currentApplication");
                initializedFromCurrentApplication = true;
            }
        } catch (Throwable t) {
            log("currentApplication bootstrap unavailable: "
                    + stackSummary(t));
        }

        if (!initializedFromCurrentApplication) {
            if (lpparam.appInfo != null) {
                initializeChromeHooks(
                        lpparam.classLoader,
                        lpparam.appInfo,
                        "handleLoadPackage");
            } else {
                log("handleLoadPackage appInfo is null; deferring DEX "
                        + "resolution to Application.attach");
            }
        }
    }

    static Application getCurrentChromeApplicationForInputFix() {
        return getCurrentApplication();
    }

    private static Application getCurrentApplication() {
        try {
            Class<?> activityThread =
                    Class.forName("android.app.ActivityThread");
            Method currentApplication =
                    activityThread.getDeclaredMethod(
                            "currentApplication");
            currentApplication.setAccessible(true);
            Object value = currentApplication.invoke(null);
            return value instanceof Application
                    ? (Application) value
                    : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void installApplicationAttachBootstrap() {
        synchronized (INSTALL_LOCK) {
            if (attachBootstrapInstalled) {
                return;
            }

            try {
                Method attach = Application.class.getDeclaredMethod(
                        "attach", Context.class);
                attach.setAccessible(true);
                XposedBridge.hookMethod(attach, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(
                            MethodHookParam param) {
                        try {
                            if (param.args == null
                                    || param.args.length == 0
                                    || !(param.args[0] instanceof Context)) {
                                return;
                            }

                            Context context = (Context) param.args[0];
                            if (!TARGET_PACKAGE.equals(
                                    context.getPackageName())) {
                                return;
                            }

                            if (param.thisObject instanceof Application) {
                                ChromeCompatibilityStatus.start((Application) param.thisObject);
                            }
                            ClassLoader loader = context.getClassLoader();
                            if (loader == null) {
                                loader = chromeClassLoader;
                            }
                            if (loader == null) {
                                log("Application.attach: Chrome ClassLoader "
                                        + "is null");
                                return;
                            }

                            chromeClassLoader = loader;
                            initializeChromeHooks(
                                    loader,
                                    context.getApplicationInfo(),
                                    "Application.attach");
                        } catch (Throwable t) {
                            log("Application.attach bootstrap failed: "
                                    + stackSummary(t));
                        }
                    }
                });
                attachBootstrapInstalled = true;
                log("installed Application.attach bootstrap");
            } catch (Throwable t) {
                log("could not install Application.attach bootstrap: "
                        + stackSummary(t));
            }
        }
    }

    private static void initializeChromeHooks(
            ClassLoader classLoader,
            ApplicationInfo appInfo,
            String origin) {
        if (classLoader == null || appInfo == null) {
            log(origin + ": classLoader/appInfo unavailable");
            return;
        }

        // These hooks avoid changing DeviceInfo.isDesktop() for the process.
        // They only affect Omnibox behavior on unsupported desktop-on-phone
        // installs and do not depend on the Extensions DEX resolver.
        ChromeInputCompatibility.install(classLoader, appInfo);
        // Retain PR #21's fallback while the native candidate path is unresolved.
        CurrentPageCardFix.install();
        Application activeChrome = getCurrentApplication();
        if (activeChrome != null) {
            try {
                ChromeCompatibilityStatus.start(activeChrome);
                ChromeUiDiscovery.start(activeChrome);
            } catch (Throwable t) {
                log("UI discovery unavailable: " + t.getClass().getSimpleName());
            }
        }

        // Safety is deliberately independent from full feature resolution.
        // A semantic Chromium change may break ToolbarManager/Supplier
        // discovery, but it must not allow the Extensions action to crash
        // Chrome with a null coordinator.
        installEmergencyExtensionsMenuGuard(classLoader, appInfo);

        synchronized (INSTALL_LOCK) {
            if (featureHooksInstalled) return;
            if (structuralLoader != classLoader
                    || !java.util.Objects.equals(structuralBaseApk, appInfo.sourceDir)
                    || !java.util.Arrays.equals(structuralSplitApks, appInfo.splitSourceDirs)) {
                structuralLoader = classLoader;
                structuralBaseApk = appInfo.sourceDir;
                structuralSplitApks = appInfo.splitSourceDirs == null
                        ? null : appInfo.splitSourceDirs.clone();
                structuralResolutionTerminal = false;
                previousStructuralFailure = null;
                repeatedStructuralFailures = 0;
            }
            if (structuralResolutionTerminal) return;

            ChromeDexResolver.Symbols symbols;
            try {
                symbols = ChromeDexResolver.resolve(appInfo);
                resolvedSymbols = symbols;
                previousStructuralFailure = null;
                repeatedStructuralFailures = 0;
                log(origin + ": DEX symbols resolved: "
                        + symbols.describe());
            } catch (Throwable t) {
                coreHookFailure = t.getMessage() == null
                        ? t.getClass().getSimpleName() : t.getMessage();
                // A repeated semantic DEX mismatch in the real application
                // is not a class-loader timing issue. Never lower thresholds.
                if (activeChrome != null && t instanceof java.io.IOException
                        && (coreHookFailure.startsWith("Could not structurally resolve ")
                            || coreHookFailure.startsWith("Ambiguous "))) {
                    if (coreHookFailure.equals(previousStructuralFailure)) {
                        repeatedStructuralFailures++;
                    } else {
                        previousStructuralFailure = coreHookFailure;
                        repeatedStructuralFailures = 1;
                    }
                    if (repeatedStructuralFailures >= 2) {
                        structuralResolutionTerminal = true;
                        log("Structural incompatibility confirmed; stopping repeated DEX scans");
                    }
                }
                log(origin + ": full DEX symbol resolution failed; "
                        + "emergency menu guard remains active: "
                        + stackSummary(t));
                return;
            }

            installExtensionSupplierToolbarBridge(
                    classLoader, symbols);
            installToolbarInitializationHook(
                    classLoader, symbols);

            boolean coreInstalled =
                    extensionSupplierBridgeInstalled
                    && toolbarInitializationHookInstalled;
            if (!coreInstalled) {
                coreHookFailure = "Extensions Supplier bridge or toolbar initializer unavailable";
                log(origin + ": core Chrome feature hooks incomplete; "
                        + "supplierBridge="
                        + extensionSupplierBridgeInstalled
                        + " toolbarInit="
                        + toolbarInitializationHookInstalled
                        + "; retry remains enabled");
                return;
            }

            installExtensionPopupWidthBridge(classLoader);
            installTemporaryPopupDismissReconcile();

            featureHooksInstalled = true;
            coreHookFailure = "";
            log(origin + ": full Chrome hooks installed");
        }
    }

    private static void installEmergencyExtensionsMenuGuard(
            ClassLoader classLoader,
            ApplicationInfo appInfo) {
        synchronized (INSTALL_LOCK) {
            if (emergencyMenuGuardInstalled) {
                return;
            }

            try {
                java.util.List<ChromeDexResolver.MenuHandler> handlers =
                        ChromeDexResolver.resolveMenuHandlers(appInfo);
                Class<?> chromeTabbedActivity =
                        XposedHelpers.findClassIfExists(
                                "org.chromium.chrome.browser.ChromeTabbedActivity",
                                classLoader);
                if (chromeTabbedActivity == null) {
                    log("emergency guard: ChromeTabbedActivity not found");
                    return;
                }

                int installed = 0;
                for (ChromeDexResolver.MenuHandler candidate : handlers) {
                    try {
                        Class<?> fourth = classForDescriptor(
                                candidate.fourthParameterDescriptor,
                                classLoader);
                        Method method = chromeTabbedActivity.getDeclaredMethod(
                                candidate.methodName,
                                int.class,
                                boolean.class,
                                android.os.Bundle.class,
                                fourth);
                        method.setAccessible(true);

                        XposedBridge.hookMethod(
                                method,
                                new XC_MethodHook() {
                                    @Override
                                    protected void beforeHookedMethod(
                                            MethodHookParam param) {
                                        if (param.args == null
                                                || param.args.length != 4
                                                || !(param.args[0]
                                                        instanceof Integer)
                                                || !(param.thisObject
                                                        instanceof Activity)) {
                                            return;
                                        }

                                        Activity activity =
                                                (Activity) param.thisObject;
                                        int id = (Integer) param.args[0];
                                        if (!isExtensionsMenuAction(
                                                activity, id)) {
                                            return;
                                        }

                                        EXTENSIONS_ACTION.set(Boolean.TRUE);
                                        log("Extensions menu click: manager="
                                                + (resolveToolbarManagerForActivity(activity) != null)
                                                + " symbols=" + (resolvedSymbols != null));

                                        // If the full resolver is active and
                                        // we already know the ToolbarManager,
                                        // fail before Chrome dereferences a
                                        // missing coordinator. If runtime
                                        // discovery is not ready, let the
                                        // original run and catch only its NPE
                                        // in afterHookedMethod().
                                        Object manager =
                                                resolveToolbarManagerForActivity(
                                                        activity);
                                        if (manager != null
                                                && resolvedSymbols != null
                                                && findExtensionsCoordinator(
                                                        manager) == null) {
                                            log("emergency guard: Extensions "
                                                    + "coordinator is null; "
                                                    + "retrying Chrome's own "
                                                    + "Supplier path");
                                            boolean repaired = false;
                                            try {
                                                repaired =
                                                        repairCoordinatorFromChromeSupplier(
                                                                activity,
                                                                manager);
                                            } catch (Throwable t) {
                                                lastRepairFailure =
                                                        "exception: "
                                                        + stackSummary(t);
                                                log("emergency coordinator "
                                                        + "repair failed: "
                                                        + stackSummary(t));
                                            }
                                            if (!repaired
                                                    || findExtensionsCoordinator(
                                                            manager) == null) {
                                                log("emergency guard: "
                                                        + "coordinator is still "
                                                        + "unavailable; "
                                                        + "suppressing action");
                                                showRepairFailure(activity);
                                                param.setResult(true);
                                            }
                                        }
                                    }

                                    @Override
                                    protected void afterHookedMethod(
                                            MethodHookParam param) {
                                        boolean extensionAction =
                                                Boolean.TRUE.equals(
                                                        EXTENSIONS_ACTION.get());
                                        EXTENSIONS_ACTION.remove();
                                        if (!extensionAction) {
                                            return;
                                        }

                                        Throwable throwable =
                                                param.getThrowable();
                                        if (throwable
                                                instanceof NullPointerException) {
                                            lastRepairFailure = "Extensions-menu NPE: "
                                                    + stackSummary(throwable);
                                            log("emergency guard suppressed "
                                                    + "Extensions-menu NPE in "
                                                    + candidate.methodName
                                                    + ": "
                                                    + stackSummary(throwable));
                                            if (param.thisObject instanceof Activity) {
                                                showRepairFailure((Activity) param.thisObject);
                                            }
                                            param.setResult(true);
                                        }
                                    }
                                });
                        installed++;
                        log("emergency guard hooked "
                                + candidate.describe());
                    } catch (Throwable t) {
                        log("emergency guard candidate failed "
                                + candidate.describe() + ": "
                                + stackSummary(t));
                    }
                }

                if (installed > 0) {
                    emergencyMenuGuardInstalled = true;
                    log("emergency Extensions menu guard active on "
                            + installed + " candidate(s)");
                } else {
                    log("emergency Extensions menu guard installed "
                            + "zero candidates");
                }
            } catch (Throwable t) {
                log("emergency Extensions menu guard resolution failed: "
                        + stackSummary(t));
            }
        }
    }

    private static Class<?> classForDescriptor(
            String descriptor, ClassLoader classLoader)
            throws ClassNotFoundException {
        switch (descriptor) {
            case "V": return void.class;
            case "Z": return boolean.class;
            case "B": return byte.class;
            case "S": return short.class;
            case "C": return char.class;
            case "I": return int.class;
            case "J": return long.class;
            case "F": return float.class;
            case "D": return double.class;
            default:
                if (descriptor.startsWith("[")) {
                    return Class.forName(
                            descriptor.replace('/', '.'),
                            false,
                            classLoader);
                }
                if (descriptor.startsWith("L")
                        && descriptor.endsWith(";")) {
                    String name = descriptor
                            .substring(1, descriptor.length() - 1)
                            .replace('/', '.');
                    return Class.forName(name, false, classLoader);
                }
                throw new ClassNotFoundException(
                        "Unsupported descriptor " + descriptor);
        }
    }

    private static Class<?>[] classesForDescriptors(
            String[] descriptors, ClassLoader classLoader)
            throws ClassNotFoundException {
        Class<?>[] result = new Class<?>[descriptors.length];
        for (int i = 0; i < descriptors.length; i++) {
            result[i] = classForDescriptor(descriptors[i], classLoader);
        }
        return result;
    }

    private static void installExtensionSupplierToolbarBridge(
            ClassLoader classLoader,
            ChromeDexResolver.Symbols symbols) {
        if (extensionSupplierBridgeInstalled) {
            return;
        }
        if (symbols.supplierToolbarTabletClassName == null) {
            extensionSupplierBridgeInstalled = true;
            log("Extensions Supplier has no ToolbarTablet cast; bridge not needed");
            return;
        }

        try {
            Class<?> managerClass = XposedHelpers.findClass(
                    symbols.toolbarManagerClassName, classLoader);
            toolbarManagerClass = managerClass;

            Class<?> supplierClass = XposedHelpers.findClass(
                    symbols.extensionSupplierClassName, classLoader);
            Method get = supplierClass.getDeclaredMethod("get");
            get.setAccessible(true);

            XposedBridge.hookMethod(get, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Object manager = findCapturedToolbarManager(
                                param.thisObject, managerClass);
                        if (manager == null) {
                            return;
                        }

                        Field toolbarField = findToolbarViewField(manager);
                        if (toolbarField == null) {
                            log("Supplier bridge: toolbar field not found");
                            return;
                        }

                        Object toolbarValue = toolbarField.get(manager);
                        if (!(toolbarValue instanceof ViewGroup)) {
                            return;
                        }

                        ViewGroup realToolbar = (ViewGroup) toolbarValue;
                        Class<?> tabletClass = XposedHelpers.findClassIfExists(
                                symbols.supplierToolbarTabletClassName,
                                classLoader);
                        if (tabletClass == null
                                || tabletClass.isInstance(realToolbar)) {
                            return;
                        }

                        ViewGroup temporaryTablet =
                                createTemporaryToolbarTablet(
                                        tabletClass, realToolbar);
                        if (temporaryTablet == null) {
                            return;
                        }

                        toolbarField.set(manager, temporaryTablet);
                        TOOLBAR_SWAP.set(new ToolbarSwap(
                                manager,
                                toolbarField,
                                realToolbar,
                                temporaryTablet));
                        log("Supplier bridge: temporarily substituted "
                                + tabletClass.getName());
                    } catch (Throwable t) {
                        log("Supplier bridge preparation failed: "
                                + stackSummary(t));
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    ToolbarSwap swap = TOOLBAR_SWAP.get();
                    TOOLBAR_SWAP.remove();
                    if (swap == null) {
                        return;
                    }

                    try {
                        swap.toolbarField.set(
                                swap.manager, swap.realToolbar);
                    } catch (Throwable t) {
                        log("Supplier bridge restore failed: "
                                + stackSummary(t));
                    }

                    try {
                        if (param.getThrowable() == null) {
                            Object coordinator = param.getResult();
                            if (coordinator != null) {
                                ViewGroup reboundRoot = swap.realToolbar;

                                /*
                                 * CustomTabToolbar is not necessarily an
                                 * ancestor of the injected Extensions
                                 * container. Rebinding the RecyclerView's
                                 * transition/focus root to CustomTabToolbar
                                 * therefore creates a temporarily invalid view
                                 * hierarchy and Android 16's FocusFinder can
                                 * throw:
                                 *   "parameter must be a descendant of this view"
                                 *
                                 * Use ToolbarControlContainer instead. It is
                                 * the stable common ancestor of the CCT toolbar
                                 * and the injected Extensions ViewStub, so it
                                 * remains valid before and after visual
                                 * positioning.
                                 */
                                if (isCustomTabToolbarView(
                                        swap.realToolbar)) {
                                    View control =
                                            findToolbarControlContainer(
                                                    swap.manager);
                                    if (control instanceof ViewGroup) {
                                        reboundRoot = (ViewGroup) control;
                                    }
                                }

                                int replaced =
                                        replaceTemporaryToolbarReferences(
                                                coordinator,
                                                swap.temporaryToolbar,
                                                reboundRoot);
                                log("Supplier bridge: restored real toolbar; "
                                        + "rebound " + replaced
                                        + " retained reference(s) to "
                                        + reboundRoot.getClass().getName());
                            }
                        }
                    } catch (Throwable t) {
                        log("Supplier bridge rebind failed: "
                                + stackSummary(t));
                    }
                }
            });

            extensionSupplierBridgeInstalled = true;
            log("installed structural Extensions Supplier bridge on "
                    + symbols.extensionSupplierClassName + ".get()");
        } catch (Throwable t) {
            log("could not install Extensions Supplier bridge: "
                    + stackSummary(t));
        }
    }

    private static Object findCapturedToolbarManager(
            Object supplier, Class<?> managerClass) {
        if (supplier == null || managerClass == null) {
            return null;
        }

        Class<?> type = supplier.getClass();
        while (type != null) {
            try {
                for (Field field : type.getDeclaredFields()) {
                    if (java.lang.reflect.Modifier.isStatic(
                            field.getModifiers())
                            || field.getType().isPrimitive()) {
                        continue;
                    }
                    field.setAccessible(true);
                    Object value = field.get(supplier);
                    if (managerClass.isInstance(value)) {
                        return value;
                    }
                }
            } catch (Throwable ignored) {}
            type = type.getSuperclass();
        }
        return null;
    }

    private static ViewGroup createTemporaryToolbarTablet(
            Class<?> tabletClass, ViewGroup realToolbar) {
        try {
            java.lang.reflect.Constructor<?> constructor =
                    tabletClass.getDeclaredConstructor(
                            Context.class,
                            android.util.AttributeSet.class);
            constructor.setAccessible(true);
            Object value = constructor.newInstance(
                    ((View) realToolbar).getContext(), null);
            return value instanceof ViewGroup
                    ? (ViewGroup) value
                    : null;
        } catch (Throwable t) {
            log("could not instantiate temporary ToolbarTablet: "
                    + stackSummary(t));
            return null;
        }
    }

    private static int replaceTemporaryToolbarReferences(
            Object root,
            ViewGroup temporaryToolbar,
            ViewGroup realToolbar) {
        if (root == null
                || temporaryToolbar == null
                || realToolbar == null) {
            return 0;
        }

        java.util.ArrayDeque<GraphNode> queue =
                new java.util.ArrayDeque<>();
        java.util.IdentityHashMap<Object, Boolean> visited =
                new java.util.IdentityHashMap<>();
        queue.add(new GraphNode(root, 0));

        int replacements = 0;
        int inspected = 0;
        while (!queue.isEmpty() && inspected < 64) {
            GraphNode node = queue.removeFirst();
            Object object = node.value;
            if (object == null
                    || visited.put(object, Boolean.TRUE) != null) {
                continue;
            }
            inspected++;

            Class<?> type = object.getClass();
            while (type != null) {
                try {
                    for (Field field : type.getDeclaredFields()) {
                        if (java.lang.reflect.Modifier.isStatic(
                                field.getModifiers())
                                || field.getType().isPrimitive()) {
                            continue;
                        }
                        field.setAccessible(true);
                        Object value = field.get(object);
                        if (value == temporaryToolbar
                                && field.getType().isInstance(realToolbar)) {
                            field.set(object, realToolbar);
                            replacements++;
                            continue;
                        }

                        if (node.depth < 4
                                && shouldTraverseCoordinatorObject(value)) {
                            queue.addLast(
                                    new GraphNode(
                                            value, node.depth + 1));
                        }
                    }
                } catch (Throwable ignored) {}
                type = type.getSuperclass();
            }
        }
        return replacements;
    }

    private static boolean shouldTraverseCoordinatorObject(Object value) {
        if (value == null
                || value instanceof String
                || value instanceof Number
                || value instanceof Boolean
                || value instanceof Character
                || value instanceof Class<?>
                || value.getClass().isEnum()) {
            return false;
        }

        String name = value.getClass().getName();
        if (value instanceof View) {
            return name.contains(
                    "toolbar.extensions.ExtensionActionListRecyclerView");
        }

        ClassLoader loader = value.getClass().getClassLoader();
        return loader == chromeClassLoader
                && (!name.contains(".")
                    || name.startsWith(
                            "org.chromium.chrome.browser.toolbar.extensions.")
                    || name.startsWith(
                            "org.chromium.chrome.browser.ui.extensions."));
    }

    private static void installToolbarInitializationHook(
            ClassLoader classLoader,
            ChromeDexResolver.Symbols symbols) {
        if (toolbarInitializationHookInstalled) {
            return;
        }
        try {
            Class<?> managerClass = XposedHelpers.findClass(
                    symbols.toolbarManagerClassName, classLoader);
            toolbarManagerClass = managerClass;
            Class<?>[] parameters = classesForDescriptors(
                    symbols.initializeParameterDescriptors,
                    classLoader);
            Method initialize = managerClass.getDeclaredMethod(
                    symbols.initializeMethodName, parameters);
            initialize.setAccessible(true);

            XposedBridge.hookMethod(initialize, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Object manager = param.thisObject;
                    try {
                        if (param.args != null) {
                            INITIALIZE_ARGUMENTS.put(
                                    manager, param.args.clone());
                        }
                        Activity activity =
                                resolveToolbarManagerActivity(manager);
                        if (activity == null) {
                            log("pre-init: ToolbarManager Activity not resolved");
                            return;
                        }

                        ACTIVE_TOOLBAR_MANAGERS.put(activity, manager);
                        ViewStub stub =
                                ensureExtensionsStub(activity, manager);
                        if (stub == null) {
                            log("pre-init: Extensions ViewStub unavailable");
                        }
                    } catch (Throwable t) {
                        log("pre-init structural preparation failed: "
                                + stackSummary(t));
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Object manager = param.thisObject;
                    try {
                        Activity activity =
                                resolveToolbarManagerActivity(manager);
                        if (activity == null) {
                            log("post-init: ToolbarManager Activity not resolved");
                            return;
                        }
                        ACTIVE_TOOLBAR_MANAGERS.put(activity, manager);

                        Object coordinator =
                                findExtensionsCoordinator(manager);
                        if (coordinator == null) {
                            log("post-init: Chrome skipped Extensions "
                                    + "coordinator creation; trying deferred "
                                    + "Chrome Supplier path");
                            if (repairCoordinatorFromChromeSupplier(
                                    activity, manager)) {
                                coordinator =
                                        findExtensionsCoordinator(manager);
                            }
                        }

                        if (coordinator == null) {
                            log("post-init: deferred Extensions creation is "
                                    + "not ready; menu click will retry");
                            return;
                        }

                        ACTIVE_COORDINATORS.put(activity, coordinator);
                        scheduleRelocateExtensionsContainer(
                                activity, coordinator, 0);
                        log("Chrome-owned Extensions initialization succeeded");
                    } catch (Throwable t) {
                        log("post-init structural inspection failed: "
                                + stackSummary(t));
                    }
                }
            });

            toolbarInitializationHookInstalled = true;
            log("installed structural ToolbarManager initializer hook on "
                    + symbols.toolbarManagerClassName + "."
                    + symbols.initializeMethodName);
        } catch (Throwable t) {
            log("could not hook ToolbarManager initializer: "
                    + stackSummary(t));
        }
    }


    /**
     * Chromium's app-menu path calls ChromeActivity.getToolbarManager().
     * R8 renames that getter, so ChromeDexResolver resolves the exact no-arg
     * method by its ToolbarManager return descriptor. This lets a menu click
     * recover the live manager even if initializeWithNative() ran before our
     * initializer hook captured it.
     */
    private static Object resolveToolbarManagerForActivity(
            Activity activity) {
        if (activity == null) {
            return null;
        }

        Object cached = ACTIVE_TOOLBAR_MANAGERS.get(activity);
        if (cached != null
                && (toolbarManagerClass == null
                    || toolbarManagerClass.isInstance(cached))) {
            return cached;
        }

        ChromeDexResolver.Symbols symbols = resolvedSymbols;
        if (symbols == null
                || symbols.toolbarManagerGetterOwnerClassName == null
                || symbols.toolbarManagerGetterMethodName == null) {
            return null;
        }

        try {
            Class<?> managerClass = toolbarManagerClass;
            if (managerClass == null) {
                managerClass = XposedHelpers.findClass(
                        symbols.toolbarManagerClassName,
                        chromeClassLoader);
                toolbarManagerClass = managerClass;
            }

            Class<?> owner = XposedHelpers.findClass(
                    symbols.toolbarManagerGetterOwnerClassName,
                    chromeClassLoader);
            Method getter = owner.getDeclaredMethod(
                    symbols.toolbarManagerGetterMethodName);
            getter.setAccessible(true);
            Object manager = getter.invoke(activity);
            if (manager != null && managerClass.isInstance(manager)) {
                ACTIVE_TOOLBAR_MANAGERS.put(activity, manager);
                log("recovered active ToolbarManager through "
                        + symbols.toolbarManagerGetterOwnerClassName
                        + "." + symbols.toolbarManagerGetterMethodName
                        + "()");
                return manager;
            }
        } catch (Throwable t) {
            log("ToolbarManager getter recovery failed: "
                    + stackSummary(t));
        }
        return null;
    }

    private static Activity resolveToolbarManagerActivity(Object manager) {
        View toolbar = findToolbarView(manager);
        if (toolbar != null) {
            Activity activity = unwrapActivity(toolbar.getContext());
            if (activity != null) {
                return activity;
            }
        }

        View control = findToolbarControlContainer(manager);
        return control != null ? unwrapActivity(control.getContext()) : null;
    }

    private static View findToolbarView(Object manager) {
        Field field = findToolbarViewField(manager);
        if (field == null) {
            return null;
        }
        try {
            Object value = field.get(manager);
            return value instanceof View ? (View) value : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Field findToolbarViewField(Object manager) {
        if (manager == null) {
            return null;
        }

        /*
         * Chromium declares ToolbarManager.mToolbarLayout as the stable
         * ToolbarLayout base type. Runtime implementations include
         * ToolbarPhone, ToolbarTablet and CustomTabToolbar.
         *
         * Do not whitelist concrete implementations here: Custom Tabs use
         * CustomTabToolbar, and a ToolbarPhone/ToolbarTablet-only check lets
         * bus.get() reach its hard ToolbarTablet cast unchanged and crash.
         */
        Class<?> toolbarLayoutClass = XposedHelpers.findClassIfExists(
                "org.chromium.chrome.browser.toolbar.top.ToolbarLayout",
                chromeClassLoader);

        Class<?> type = manager.getClass();
        while (type != null) {
            try {
                for (Field field : type.getDeclaredFields()) {
                    if (java.lang.reflect.Modifier.isStatic(
                            field.getModifiers())) {
                        continue;
                    }

                    field.setAccessible(true);
                    Object value = field.get(manager);
                    if (!(value instanceof ViewGroup)) {
                        continue;
                    }

                    if (toolbarLayoutClass != null
                            && toolbarLayoutClass.isInstance(value)) {
                        return field;
                    }

                    // Conservative fallback for builds where ToolbarLayout
                    // itself cannot be resolved. Use only stable Chromium
                    // toolbar package/class identities, never R8 names.
                    String name = value.getClass().getName();
                    if (name.equals(
                                    "org.chromium.chrome.browser.toolbar.top.ToolbarPhone")
                            || name.equals(
                                    "org.chromium.chrome.browser.toolbar.top.ToolbarTablet")
                            || name.equals(
                                    "org.chromium.chrome.browser.customtabs.features.toolbar.CustomTabToolbar")) {
                        return field;
                    }
                }
            } catch (Throwable ignored) {
                // Continue through the hierarchy; one inaccessible field should
                // not disable structural resolution.
            }
            type = type.getSuperclass();
        }

        return null;
    }

    private static View findToolbarControlContainer(Object manager) {
        View toolbar = findToolbarView(manager);
        if (toolbar != null) {
            android.view.ViewParent parent = toolbar.getParent();
            while (parent instanceof View) {
                View view = (View) parent;
                String name = view.getClass().getName();
                if (name.contains("ToolbarControlContainer")) {
                    return view;
                }
                parent = view.getParent();
            }
        }

        Class<?> type = manager != null ? manager.getClass() : null;
        while (type != null) {
            try {
                for (Field field : type.getDeclaredFields()) {
                    field.setAccessible(true);
                    Object value = field.get(manager);
                    if (value instanceof View
                            && value.getClass().getName().contains(
                                    "ToolbarControlContainer")) {
                        return (View) value;
                    }
                }
            } catch (Throwable ignored) {}
            type = type.getSuperclass();
        }

        return null;
    }

    private static Object findExtensionsCoordinator(Object manager) {
        if (manager == null) {
            return null;
        }

        ChromeDexResolver.Symbols symbols = resolvedSymbols;
        if (symbols != null) {
            try {
                Class<?> type = manager.getClass();
                while (type != null) {
                    try {
                        Field field = type.getDeclaredField(
                                symbols.coordinatorFieldName);
                        field.setAccessible(true);
                        Object value = field.get(manager);
                        if (value != null
                                && symbols.coordinatorClassName.equals(field.getType().getName())
                                && field.getType().isInstance(value)) {
                            return value;
                        }
                        break;
                    } catch (NoSuchFieldException ignored) {
                        type = type.getSuperclass();
                    }
                }
            } catch (Throwable t) {
                log("resolved coordinator field read failed: "
                        + stackSummary(t));
            }
        }

        Class<?> type = manager.getClass();
        while (type != null) {
            try {
                for (Field field : type.getDeclaredFields()) {
                    if (field.getType().isPrimitive()) {
                        continue;
                    }
                    field.setAccessible(true);
                    Object value = field.get(manager);
                    if (value == null || value instanceof View) {
                        continue;
                    }

                    LinearLayout container =
                            findCoordinatorLinearContainer(value);
                    if (container != null) {
                        return value;
                    }
                }
            } catch (Throwable ignored) {}
            type = type.getSuperclass();
        }

        return null;
    }


    /**
     * Re-run only Chrome's Extensions coordinator factory after the original
     * initializeWithNative() skipped it because its lazy support Supplier
     * returned null. The synthetic Supplier class itself is resolved from DEX;
     * none of its R8 field names are assumed here.
     */
    /**
     * Reconstruct the exact Supplier lambda used by Chromium 154
     * ToolbarManager.initializeWithNative().
     *
     * Chromium source (154.0.8037.57) captures only:
     *   ToolbarManager this
     *   ViewStub extensionsToolbarStub
     *   ChromeAndroidTask task
     *   Profile tabModelProfile
     *   ContextMenuPopulatorFactory contextMenuPopulatorFactory
     *   SelectionDropdownMenuDelegate selectionDropdownMenuDelegate
     *   Runnable cleanup
     *
     * The previous implementation incorrectly searched for a separate
     * "Extensions support factory" capture. No such captured object exists in
     * this lambda. Capture matching below therefore follows the source shape
     * exactly and uses runtime/DEX types rather than R8 field names.
     */
    private static boolean repairCoordinatorFromChromeSupplier(
            Activity activity, Object manager) throws Throwable {
        lastRepairFailure = "repair started";
        if (activity == null || manager == null) {
            lastRepairFailure = "Activity/ToolbarManager unavailable";
            return false;
        }

        Object existing = findExtensionsCoordinator(manager);
        if (existing != null) {
            ACTIVE_COORDINATORS.put(activity, existing);
            return true;
        }

        ChromeDexResolver.Symbols symbols = resolvedSymbols;
        if (symbols == null) {
            lastRepairFailure = "DEX symbols unavailable";
            log("source-exact repair: DEX symbols unavailable");
            return false;
        }

        ViewStub stub = ensureExtensionsStub(activity, manager);
        if (stub == null) {
            lastRepairFailure = "Extensions ViewStub unavailable";
            log("source-exact repair: Extensions ViewStub unavailable");
            return false;
        }

        Class<?> supplierClass = XposedHelpers.findClassIfExists(
                symbols.extensionSupplierClassName,
                chromeClassLoader);
        Class<?> coordinatorClass = XposedHelpers.findClassIfExists(
                symbols.coordinatorClassName,
                chromeClassLoader);
        Class<?> profileClass = XposedHelpers.findClassIfExists(
                "org.chromium.chrome.browser.profiles.Profile",
                chromeClassLoader);
        if (supplierClass == null
                || coordinatorClass == null
                || profileClass == null) {
            lastRepairFailure = "required Chrome classes unavailable";
            log("source-exact repair: required Chrome classes unavailable");
            return false;
        }

        Object profile = findSupplierResultByType(
                manager, profileClass);
        if (profile == null) {
            lastRepairFailure = "Profile supplier unavailable";
            log("source-exact repair: Profile supplier is not ready");
            return false;
        }

        Object[] initializeArgs = INITIALIZE_ARGUMENTS.get(manager);
        Class<?>[] initializeTypes = classesForDescriptors(
                symbols.initializeParameterDescriptors,
                chromeClassLoader);

        // In Chromium 154 these are the final two initializeWithNative()
        // parameters and both are nullable. Their declared parameter types are
        // still usable to identify the corresponding R8 lambda fields even
        // when the runtime values are null.
        Object contextMenuFactory =
                initializeArgs != null && initializeArgs.length > 8
                        ? initializeArgs[8] : null;
        Object selectionDelegate =
                initializeArgs != null && initializeArgs.length > 9
                        ? initializeArgs[9] : null;
        Class<?> contextMenuType =
                initializeTypes.length > 8 ? initializeTypes[8] : null;
        Class<?> selectionType =
                initializeTypes.length > 9 ? initializeTypes[9] : null;

        Object syntheticSupplier =
                allocateWithoutConstructor(supplierClass);

        final Object managerForCleanup = manager;
        Runnable cleanup = () -> {
            try {
                setResolvedCoordinatorField(managerForCleanup, null);
            } catch (Throwable t) {
                log("Extensions cleanup callback failed: "
                        + stackSummary(t));
            }
        };

        int assigned = 0;
        int unresolved = 0;
        int runnableCaptureIndex = 0;
        Object chromeAndroidTask = null;

        // Chromium 158 added a second Runnable capture:
        // this::enterDraftingNoFocusOrEndInput. Feeding the original cleanup
        // Runnable into both captures destroys the Extensions coordinator
        // when Chrome merely wants to dismiss the Omnibox.
        Runnable unfocusOmnibox = () -> {
            try {
                activity.runOnUiThread(() -> {
                    View focus = activity.getCurrentFocus();
                    if (focus instanceof android.widget.EditText) {
                        focus.clearFocus();
                    }
                });
            } catch (Throwable t) {
                log("Extensions Omnibox focus callback failed: "
                        + stackSummary(t));
            }
        };

        for (Field field : supplierClass.getDeclaredFields()) {
            if (java.lang.reflect.Modifier.isStatic(
                    field.getModifiers())
                    || field.getType().isPrimitive()) {
                continue;
            }

            field.setAccessible(true);
            Class<?> fieldType = field.getType();
            Object value = null;
            boolean resolved = false;
            String semantic = null;

            if (fieldType.isInstance(manager)) {
                value = manager;
                resolved = true;
                semantic = "ToolbarManager";
            } else if (fieldType.isAssignableFrom(stub.getClass())) {
                value = stub;
                resolved = true;
                semantic = "ViewStub";
            } else if (fieldType.isInstance(profile)) {
                value = profile;
                resolved = true;
                semantic = "Profile";
            } else if (Runnable.class.isAssignableFrom(fieldType)) {
                // The synthetic capture fields were emitted in lambda capture
                // order on the currently verified Chrome build. Never reuse
                // the destructive cleanup callback for a second Runnable.
                if (runnableCaptureIndex == 0) {
                    value = cleanup;
                    resolved = true;
                    semantic = "cleanup Runnable";
                } else if (runnableCaptureIndex == 1) {
                    value = unfocusOmnibox;
                    resolved = true;
                    semantic = "Omnibox focus-release Runnable (Chrome 158+)";
                } else {
                    log("source-exact repair: unexpected Runnable capture "
                            + runnableCaptureIndex);
                }
                runnableCaptureIndex++;
            } else if (contextMenuType != null
                    && (fieldType.equals(contextMenuType)
                        || fieldType.isAssignableFrom(contextMenuType)
                        || contextMenuType.isAssignableFrom(fieldType))) {
                value = contextMenuFactory;
                resolved = true;
                semantic = "ContextMenuPopulatorFactory";
            } else if (selectionType != null
                    && (fieldType.equals(selectionType)
                        || fieldType.isAssignableFrom(selectionType)
                        || selectionType.isAssignableFrom(fieldType))) {
                value = selectionDelegate;
                resolved = true;
                semantic = "SelectionDropdownMenuDelegate";
            } else {
                // The only remaining source capture is ChromeAndroidTask.
                Object taskCandidate = findSupplierResultByType(
                        manager, fieldType);
                if (taskCandidate == null) {
                    // Chromium 154 changed initializeChromeAndroidTask() from
                    // the old three-argument shape to
                    // (int, TabModelSelector, int, MultiInstanceManager).
                    // If startup left the OneshotSupplier empty, rerun Chrome's
                    // own initializer resolved from its TraceEvent literal.
                    retryChromeAndroidTaskInitialization(
                            activity, manager);
                    taskCandidate = findSupplierResultByType(
                            manager, fieldType);
                }
                if (taskCandidate != null) {
                    value = taskCandidate;
                    chromeAndroidTask = taskCandidate;
                    resolved = true;
                    semantic = "ChromeAndroidTask";
                }
            }

            if (!resolved) {
                unresolved++;
                log("source-exact repair: unmatched Supplier capture "
                        + field.getName() + ":"
                        + fieldType.getName());
                continue;
            }

            field.set(syntheticSupplier, value);
            assigned++;
            log("source-exact repair: capture "
                    + field.getName() + " <- " + semantic
                    + (value == null ? " (null allowed)" : ""));
        }

        log("source-exact repair: Runnable captures=" + runnableCaptureIndex);
        if (unresolved != 0) {
            lastRepairFailure =
                    "Supplier capture incomplete: "
                            + assigned + "/" + (assigned + unresolved);
            log("source-exact repair: Supplier capture map incomplete; "
                    + "assigned=" + assigned
                    + " unresolved=" + unresolved);
            return false;
        }
        if (chromeAndroidTask == null) {
            lastRepairFailure = "ChromeAndroidTask still unavailable";
            log("source-exact repair: ChromeAndroidTask supplier is still null");
            return false;
        }

        Method get = supplierClass.getDeclaredMethod("get");
        get.setAccessible(true);

        Object coordinator;
        try {
            coordinator = get.invoke(syntheticSupplier);
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause != null) {
                throw cause;
            }
            throw e;
        }

        if (coordinator == null
                || !coordinatorClass.isInstance(coordinator)) {
            lastRepairFailure =
                    "Extensions factory returned "
                            + (coordinator == null
                                ? "null"
                                : coordinator.getClass().getName());
            log("source-exact repair: Chrome Supplier returned "
                    + (coordinator == null
                        ? "null"
                        : coordinator.getClass().getName()));
            return false;
        }

        setResolvedCoordinatorField(manager, coordinator);
        ACTIVE_COORDINATORS.put(activity, coordinator);
        scheduleRelocateExtensionsContainer(
                activity, coordinator, 0);
        lastRepairFailure = "none";
        log("source-exact repair: Extensions coordinator created through "
                + symbols.extensionSupplierClassName + ".get()");
        return true;
    }


    /**
     * Re-run Chromium's own ChromeAndroidTask initialization when the
     * OneshotSupplier is unexpectedly still empty at the time the Extensions
     * menu is used.
     *
     * The R8 method name is resolved by ChromeDexResolver from the stable
     * TraceEvent literal inside ChromeActivity.initializeChromeAndroidTask().
     */
    private static boolean retryChromeAndroidTaskInitialization(
            Activity activity, Object manager) {
        ChromeDexResolver.Symbols symbols = resolvedSymbols;
        if (activity == null
                || manager == null
                || symbols == null
                || symbols.taskInitializerOwnerClassName == null
                || symbols.taskInitializerMethodName == null
                || symbols.taskInitializerParameterDescriptors == null) {
            log("task-init retry: initializer symbols unavailable");
            return false;
        }

        try {
            Class<?>[] parameterTypes = classesForDescriptors(
                    symbols.taskInitializerParameterDescriptors,
                    chromeClassLoader);
            if (parameterTypes.length != 4
                    || parameterTypes[0] != int.class
                    || parameterTypes[2] != int.class) {
                log("task-init retry: unexpected initializer signature");
                return false;
            }

            Object tabModelSelector =
                    findDirectFieldValueByType(manager, parameterTypes[1]);
            if (tabModelSelector == null) {
                tabModelSelector =
                        findDirectFieldValueByType(
                                activity, parameterTypes[1]);
            }
            if (tabModelSelector == null) {
                log("task-init retry: TabModelSelector unavailable");
                return false;
            }

            // MultiInstanceManager is @Nullable in Chromium's source.
            Object multiInstanceManager =
                    findDirectFieldValueByType(
                            activity, parameterTypes[3]);

            int supportedProfileType =
                    readSupportedProfileType(activity);

            Class<?> owner = XposedHelpers.findClass(
                    symbols.taskInitializerOwnerClassName,
                    chromeClassLoader);
            Method method = owner.getDeclaredMethod(
                    symbols.taskInitializerMethodName,
                    parameterTypes);
            method.setAccessible(true);

            // BrowserWindowType.NORMAL is the value used by
            // ChromeTabbedActivity.initializeCompositor().
            method.invoke(
                    activity,
                    0,
                    tabModelSelector,
                    supportedProfileType,
                    multiInstanceManager);

            log("task-init retry: invoked "
                    + symbols.taskInitializerOwnerClassName
                    + "." + symbols.taskInitializerMethodName
                    + "(NORMAL, TabModelSelector, "
                    + supportedProfileType + ", MultiInstanceManager)");
            return true;
        } catch (Throwable t) {
            Throwable actual = t;
            if (t instanceof java.lang.reflect.InvocationTargetException
                    && ((java.lang.reflect.InvocationTargetException) t)
                            .getCause() != null) {
                actual =
                        ((java.lang.reflect.InvocationTargetException) t)
                                .getCause();
            }
            lastRepairFailure =
                    "task-init failed: " + stackSummary(actual);
            log("task-init retry failed: "
                    + stackSummary(actual));
            return false;
        }
    }

    private static int readSupportedProfileType(Activity activity) {
        // ChromeTabbedActivity exposes this as a public override in Chromium
        // 154. Use it when R8 preserves the public method name.
        try {
            Method getter =
                    activity.getClass().getMethod(
                            "getSupportedProfileType");
            Object value = getter.invoke(activity);
            if (value instanceof Integer) {
                return (Integer) value;
            }
        } catch (Throwable ignored) {
        }

        // Standard ChromeTabbedActivity supports regular + OTR profiles.
        // SupportedProfileType.MIXED == 3 in Chromium 154.
        return 3;
    }

    /**
     * Find a lazy object owned by ToolbarManager by asking only fields whose
     * declared type implements java.util.function.Supplier. Results are
     * accepted only when they match the requested runtime type.
     */
    private static Object findSupplierResultByType(
            Object manager,
            Class<?> targetType) {
        if (manager == null || targetType == null) {
            return null;
        }

        Class<?> type = manager.getClass();
        int attempts = 0;
        while (type != null && attempts < 32) {
            try {
                for (Field field : type.getDeclaredFields()) {
                    if (java.lang.reflect.Modifier.isStatic(
                            field.getModifiers())
                            || !java.util.function.Supplier.class
                                    .isAssignableFrom(field.getType())) {
                        continue;
                    }

                    field.setAccessible(true);
                    Object supplier = field.get(manager);
                    if (!(supplier instanceof java.util.function.Supplier)) {
                        continue;
                    }

                    attempts++;
                    try {
                        Object value =
                                ((java.util.function.Supplier<?>) supplier)
                                        .get();
                        if (value != null
                                && targetType.isInstance(value)) {
                            return value;
                        }
                    } catch (Throwable ignored) {
                        // Lazy suppliers may legitimately be unavailable
                        // during startup. Another field or a later retry can
                        // still succeed.
                    }
                }
            } catch (Throwable ignored) {
                // Continue with the superclass.
            }
            type = type.getSuperclass();
        }
        return null;
    }

    private static Object findMatchingInitializeArgument(
            Class<?> targetType, Object[] args) {
        Object match = null;
        if (args == null) {
            return null;
        }

        for (Object arg : args) {
            if (arg == null || !targetType.isInstance(arg)) {
                continue;
            }
            if (match != null && match != arg) {
                // Refuse ambiguous captures rather than guessing.
                return null;
            }
            match = arg;
        }
        return match;
    }

    private static Object findDirectFieldValueByType(
            Object owner, Class<?> targetType) {
        if (owner == null || targetType == null) {
            return null;
        }

        Object match = null;
        Class<?> type = owner.getClass();
        while (type != null) {
            try {
                for (Field field : type.getDeclaredFields()) {
                    if (java.lang.reflect.Modifier.isStatic(
                            field.getModifiers())
                            || field.getType().isPrimitive()) {
                        continue;
                    }
                    field.setAccessible(true);
                    Object value = field.get(owner);
                    if (value == null
                            || !targetType.isInstance(value)) {
                        continue;
                    }
                    if (match != null && match != value) {
                        return null;
                    }
                    match = value;
                }
            } catch (Throwable ignored) {}
            type = type.getSuperclass();
        }
        return match;
    }

    private static void setResolvedCoordinatorField(
            Object manager, Object coordinator) throws Throwable {
        ChromeDexResolver.Symbols symbols = resolvedSymbols;
        if (manager == null || symbols == null) {
            throw new IllegalStateException(
                    "ToolbarManager/coordinator symbols unavailable");
        }

        Class<?> type = manager.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField(
                        symbols.coordinatorFieldName);
                field.setAccessible(true);
                if (coordinator != null
                        && !field.getType().isInstance(coordinator)) {
                    throw new IllegalArgumentException(
                            "Unexpected coordinator type "
                                    + coordinator.getClass().getName());
                }
                field.set(manager, coordinator);
                return;
            } catch (NoSuchFieldException ignored) {
                type = type.getSuperclass();
            }
        }

        throw new NoSuchFieldException(
                manager.getClass().getName() + "."
                        + symbols.coordinatorFieldName);
    }

    private static Object allocateWithoutConstructor(Class<?> type)
            throws Throwable {
        Throwable firstFailure = null;

        for (String unsafeName : new String[]{
                "sun.misc.Unsafe",
                "jdk.internal.misc.Unsafe"
        }) {
            try {
                Class<?> unsafeClass = Class.forName(unsafeName);
                Field field;
                try {
                    field = unsafeClass.getDeclaredField("theUnsafe");
                } catch (NoSuchFieldException e) {
                    field = unsafeClass.getDeclaredField("THE_ONE");
                }
                field.setAccessible(true);
                Object unsafe = field.get(null);

                Method allocateInstance = unsafeClass.getDeclaredMethod(
                        "allocateInstance", Class.class);
                allocateInstance.setAccessible(true);
                return allocateInstance.invoke(
                        unsafe, type);
            } catch (Throwable t) {
                if (firstFailure == null) {
                    firstFailure = t;
                }
            }
        }

        throw new IllegalStateException(
                "Unable to allocate " + type.getName()
                        + " without constructor",
                firstFailure);
    }

    private static void installExtensionsMenuRepair(
            ClassLoader classLoader,
            ChromeDexResolver.Symbols symbols) {
        Class<?> chromeTabbedActivity = XposedHelpers.findClassIfExists(
                "org.chromium.chrome.browser.ChromeTabbedActivity",
                classLoader);
        if (chromeTabbedActivity == null) {
            log("ChromeTabbedActivity not found");
            return;
        }

        try {
            Class<?> fourthParameter = classForDescriptor(
                    symbols.menuHandlerFourthParameterDescriptor,
                    classLoader);
            Method handler = chromeTabbedActivity.getDeclaredMethod(
                    symbols.menuHandlerMethodName,
                    int.class,
                    boolean.class,
                    android.os.Bundle.class,
                    fourthParameter);
            handler.setAccessible(true);

            XposedBridge.hookMethod(handler, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args == null
                            || param.args.length != 4
                            || !(param.args[0] instanceof Integer)
                            || !(param.thisObject instanceof Activity)) {
                        return;
                    }

                    Activity activity = (Activity) param.thisObject;
                    int id = (Integer) param.args[0];
                    if (!isExtensionsMenuAction(activity, id)) {
                        return;
                    }

                    EXTENSIONS_ACTION.set(Boolean.TRUE);

                    Object manager =
                            resolveToolbarManagerForActivity(activity);
                    if (manager == null
                            || (toolbarManagerClass != null
                                && !toolbarManagerClass.isInstance(manager))) {
                        log("Extensions action: active ToolbarManager unavailable; "
                                + "suppressing unsafe action");
                        param.setResult(true);
                        return;
                    }

                    Object coordinator =
                            findExtensionsCoordinator(manager);
                    if (coordinator == null) {
                        log("Extensions action: coordinator unavailable; "
                                + "retrying Chrome Supplier path");
                        try {
                            if (repairCoordinatorFromChromeSupplier(
                                    activity, manager)) {
                                coordinator =
                                        findExtensionsCoordinator(manager);
                            }
                        } catch (Throwable t) {
                            log("Extensions action deferred repair failed: "
                                    + stackSummary(t));
                        }
                    }
                    if (coordinator == null) {
                        log("Extensions action: coordinator still unavailable; "
                                + "suppressing unsafe action");
                        param.setResult(true);
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    boolean extensionAction = Boolean.TRUE.equals(
                            EXTENSIONS_ACTION.get());
                    EXTENSIONS_ACTION.remove();

                    if (!extensionAction) {
                        return;
                    }

                    Throwable t = param.getThrowable();
                    if (t instanceof NullPointerException) {
                        log("suppressed Extensions-menu NPE: "
                                + stackSummary(t));
                        param.setResult(true);
                    }
                }
            });

            log("installed structural Extensions menu hook on "
                    + symbols.menuHandlerMethodName);
        } catch (Throwable t) {
            log("could not hook structural Extensions menu handler: "
                    + stackSummary(t));
        }
    }

    private static boolean isExtensionsMenuAction(
            Activity activity, int id) {
        try {
            return "extensions_menu_menu_id".equals(
                    activity.getResources().getResourceEntryName(id));
        } catch (Resources.NotFoundException ignored) {
            return false;
        }
    }

    private static ViewStub ensureExtensionsStub(
            Activity activity, Object toolbarManager) {

        try {
            View container = findToolbarControlContainer(toolbarManager);
            if (container == null) {
                lastRepairFailure = "ToolbarControlContainer unavailable";
                log("ToolbarControlContainer not found structurally");
                return null;
            }
            Resources resources = activity.getResources();

            int stubId = resources.getIdentifier(
                    "extensions_toolbar_container_stub",
                    "id",
                    TARGET_PACKAGE
            );
            if (stubId == 0) {
                lastRepairFailure =
                        "extensions_toolbar_container_stub id unavailable";
                log("extensions_toolbar_container_stub resource not found");
                return null;
            }

            View existing = container.findViewById(stubId);
            if (existing instanceof ViewStub) {
                lastRepairFailure = "none";
                return (ViewStub) existing;
            }

            if (existing != null) {
                lastRepairFailure =
                        "stub id occupied by "
                                + existing.getClass().getSimpleName();
                log("extensions stub ID exists but is "
                        + existing.getClass().getName());
                return null;
            }

            if (!(container instanceof ViewGroup)) {
                lastRepairFailure =
                        "ToolbarControlContainer is not ViewGroup";
                log("ToolbarControlContainer is not a ViewGroup");
                return null;
            }

            /*
             * Chromium 154 toolbar_tablet.xml deliberately gives this ViewStub
             * only an id + inflatedId. It does NOT specify android:layout.
             *
             * ExtensionsToolbarCoordinatorImpl.initializeWithNative() owns the
             * resource assignment:
             *   extensionsToolbarStub.setLayoutResource(
             *       R.layout.extensions_toolbar_container);
             *   mContainer = (LinearLayout) extensionsToolbarStub.inflate();
             *
             * Requiring Resources.getIdentifier(..., "layout", ...) here was
             * therefore both unnecessary and wrong. In Google Chrome builds
             * the conditionally compiled extension UI resource need not be
             * discoverable by name through Resources.getIdentifier(), even
             * though the compiled coordinator can reference its integer R
             * constant directly.
             */
            ViewStub injected = new ViewStub(container.getContext());
            injected.setId(stubId);

            int inflatedId = resources.getIdentifier(
                    "extensions_toolbar_container",
                    "id",
                    TARGET_PACKAGE);
            if (inflatedId != 0) {
                injected.setInflatedId(inflatedId);
            }

            ViewGroup group = (ViewGroup) container;
            try {
                group.addView(
                        injected,
                        new ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT));
            } catch (Throwable first) {
                // Let the parent choose its default LayoutParams when it can.
                group.addView(injected);
            }

            lastRepairFailure = "none";
            log("injected source-exact extensions_toolbar_container_stub "
                    + "without pre-setting layout resource");
            return injected;
        } catch (Throwable t) {
            lastRepairFailure =
                    "ViewStub injection failed: " + stackSummary(t);
            log("stub repair failed: " + stackSummary(t));
            return null;
        }
    }

    /**
     * Move Chrome's real extensions menu button out of the injected Desktop
     * toolbar and place it in the phone bottom toolbar row.
     *
     * This intentionally moves the original View rather than creating a proxy:
     * the coordinator keeps its existing click listener and popup anchor.
     */
    /**
     * Android Bottom Bar 1A fix.
     *
     * Do not detach extensions_menu_button from Chrome's mContainer. The
     * coordinator's showExtensionsMenu() searches the button inside mContainer,
     * and unpinned extension actions temporarily pop out through the sibling
     * extension_action_list before their popup is shown.
     *
     * Move the complete extensions_toolbar_container instead. This preserves:
     * - the app-menu "Extensions" entry;
     * - the Extensions button and its popup anchor;
     * - pinned action buttons;
     * - temporary pop-out action buttons for unpinned menu entries.
     */
    private static void scheduleRelocateExtensionsContainer(
            Activity activity, Object coordinator, int attempt) {
        if (activity == null || coordinator == null) {
            return;
        }

        activity.runOnUiThread(() -> {
            try {
                // Custom Tabs can still expose a bottom_bar_container in the
                // hierarchy. If bottom-bar relocation runs first it consumes
                // the Extensions container and the historical CCT behavior
                // (replace Translate/optional_button with Extensions) never
                // executes. Give the CCT slot strict priority.
                if (isCustomTabToolbarActivity(activity)) {
                    if (relocateExtensionsContainerToCustomTab(
                            activity, coordinator)) {
                        return;
                    }
                } else if (relocateExtensionsContainerToBottomBar(
                        activity, coordinator)) {
                    return;
                }

                if (attempt < 50) {
                    View decor = activity.getWindow() != null
                            ? activity.getWindow().getDecorView()
                            : null;
                    if (decor != null) {
                        decor.postDelayed(
                                () -> scheduleRelocateExtensionsContainer(
                                        activity, coordinator, attempt + 1),
                                100L);
                    }
                } else {
                    log("extensions toolbar relocation gave up after 50 retries");
                }
            } catch (Throwable t) {
                log("extensions container relocation failed: " + stackSummary(t));
            }
        });
    }

    private static boolean relocateExtensionsContainerToBottomBar(
            Activity activity, Object coordinator) throws Throwable {

        // Never steal the Extensions container from a Custom Tab. CCT owns a
        // dedicated optional/Translate slot handled below.
        if (isCustomTabToolbarActivity(activity)) {
            return false;
        }

        Resources res = activity.getResources();
        int containerId = res.getIdentifier(
                "extensions_toolbar_container", "id", TARGET_PACKAGE);
        int bottomBarId = res.getIdentifier(
                "bottom_bar_container", "id", TARGET_PACKAGE);

        if (containerId == 0 || bottomBarId == 0) {
            log("relocation pending: extensions_toolbar_container or bottom_bar_container id missing");
            return false;
        }

        View extensionsContainer = activity.findViewById(containerId);
        if (!(extensionsContainer instanceof LinearLayout)) {
            // The injected ViewStub in older module runs did not set inflatedId.
            // Resolve mContainer from rr9 directly as a compatibility fallback.
            extensionsContainer = findCoordinatorLinearContainer(coordinator);
        }
        View bottomBarView = activity.findViewById(bottomBarId);

        if (!(extensionsContainer instanceof LinearLayout)) {
            log("relocation pending: extensions_toolbar_container not inflated yet");
            return false;
        }

        if (!(bottomBarView instanceof LinearLayout)) {
            log("relocation pending: bottom_bar_container not available yet");
            return false;
        }

        LinearLayout extensionsToolbar = (LinearLayout) extensionsContainer;
        LinearLayout bottomBar = (LinearLayout) bottomBarView;

        if (extensionsToolbar.getParent() != bottomBar) {
            View tabSwitcher = findNamedView(
                    bottomBar, res, "tab_switcher_button");

            int insertIndex = bottomBar.getChildCount();
            if (tabSwitcher != null) {
                View directTabChild = directChildOf(bottomBar, tabSwitcher);
                if (directTabChild != null) {
                    int tabIndex = bottomBar.indexOfChild(directTabChild);
                    if (tabIndex >= 0) {
                        insertIndex = tabIndex + 1;
                    }
                }
            } else {
                View appMenu = findNamedView(
                        bottomBar,
                        res,
                        "app_menu_button",
                        "menu_button",
                        "menu_button_wrapper",
                        "app_menu_stub");
                if (appMenu != null) {
                    View directMenuChild = directChildOf(bottomBar, appMenu);
                    if (directMenuChild != null) {
                        int menuIndex = bottomBar.indexOfChild(directMenuChild);
                        if (menuIndex >= 0) {
                            insertIndex = menuIndex;
                        }
                    }
                }
            }

            ViewGroup oldParent =
                    extensionsToolbar.getParent() instanceof ViewGroup
                            ? (ViewGroup) extensionsToolbar.getParent()
                            : null;
            if (oldParent != null) {
                oldParent.removeView(extensionsToolbar);
            }

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.MATCH_PARENT);
            lp.gravity = android.view.Gravity.CENTER_VERTICAL;

            bottomBar.addView(
                    extensionsToolbar,
                    Math.min(insertIndex, bottomBar.getChildCount()),
                    lp);

            extensionsToolbar.setVisibility(View.VISIBLE);
            extensionsToolbar.setAlpha(1.0f);

            log("moved complete extensions_toolbar_container into Android Bottom Bar");
        }

        configureBottomBarEqualSlots(bottomBar, extensionsToolbar);

        // Rebind ExtensionActionListRecyclerView's transition root without
        // relying on obfuscated coordinator/field names.
        View actionList = findNamedView(
                extensionsToolbar, res, "extension_action_list");
        if (actionList != null) {
            rebindTransitionRoot(actionList, bottomBar);
        }

        return true;
    }

    /**
     * Android Bottom Bar lays each native button inside a 0dp/weight=1
     * BottomBarButtonContainer. Treat each extension icon as one identical
     * slot as well:
     *
     *   new tab | tab switcher | [pinned actions...] | extensions | menu
     *
     * With one pinned action the Extensions container therefore consumes two
     * slots, but each actual button still has exactly one slot of width.
     */
    private static void configureBottomBarEqualSlots(
            LinearLayout bottomBar, LinearLayout extensionsToolbar) {
        try {
            if (!BOTTOM_BAR_SLOT_HOOKS.containsKey(extensionsToolbar)) {
                BOTTOM_BAR_SLOT_HOOKS.put(extensionsToolbar, Boolean.TRUE);

                View.OnLayoutChangeListener listener =
                        (v, left, top, right, bottom,
                                oldLeft, oldTop, oldRight, oldBottom) ->
                                applyBottomBarEqualSlots(
                                        bottomBar, extensionsToolbar);

                bottomBar.addOnLayoutChangeListener(listener);
                extensionsToolbar.addOnLayoutChangeListener(listener);

                View actionList = findNamedView(
                        extensionsToolbar,
                        extensionsToolbar.getResources(),
                        "extension_action_list");
                if (actionList != null) {
                    actionList.addOnLayoutChangeListener(listener);
                }

                View reference = findNamedView(bottomBar, bottomBar.getResources(),
                        "new_tab_button", "tab_switcher_button", "menu_button");
                if (reference != null) reference.addOnLayoutChangeListener(listener);
            }

            applyBottomBarEqualSlots(bottomBar, extensionsToolbar);
            bottomBar.post(() -> applyBottomBarEqualSlots(
                    bottomBar, extensionsToolbar));
        } catch (Throwable t) {
            log("bottom bar equal-slot setup failed: " + stackSummary(t));
        }
    }

    private static void applyBottomBarEqualSlots(
            LinearLayout bottomBar, LinearLayout extensionsToolbar) {
        try {
            if (bottomBar.getWidth() <= 0) {
                return;
            }

            Resources res = extensionsToolbar.getResources();
            View actionListView = findNamedView(
                    extensionsToolbar, res, "extension_action_list");
            View menuButton = findNamedView(
                    extensionsToolbar, res, "extensions_menu_button");

            int actionCount = 0;
            if (actionListView instanceof ViewGroup
                    && actionListView.getVisibility() != View.GONE) {
                actionCount = ((ViewGroup) actionListView).getChildCount();
            }

            // The native Bottom Bar geometry must never depend on extension
            // state. New Tab / Tab Switcher / Extensions / app menu are always
            // four equal parent slots. Pinned actions and temporary popup
            // actions are packed *inside* the single Extensions slot and may
            // visually overflow it without changing sibling positions.
            ViewGroup.LayoutParams containerBase =
                    extensionsToolbar.getLayoutParams();
            LinearLayout.LayoutParams containerLp;
            if (containerBase instanceof LinearLayout.LayoutParams) {
                containerLp = (LinearLayout.LayoutParams) containerBase;
            } else {
                containerLp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.MATCH_PARENT);
            }

            boolean containerChanged =
                    containerLp.width != 0
                            || containerLp.weight != 1.0f
                            || containerLp.height
                                    != ViewGroup.LayoutParams.MATCH_PARENT
                            || containerLp.topMargin != 0 || containerLp.bottomMargin != 0
                            || containerLp.gravity != android.view.Gravity.CENTER_VERTICAL;
            containerLp.width = 0;
            containerLp.height = ViewGroup.LayoutParams.MATCH_PARENT;
            containerLp.weight = 1.0f;
            containerLp.topMargin = 0;
            containerLp.bottomMargin = 0;
            containerLp.gravity = android.view.Gravity.CENTER_VERTICAL;
            if (containerChanged) {
                extensionsToolbar.setLayoutParams(containerLp);
            }

            // Allow the compact extension cluster to spill a little outside
            // its logical slot instead of resizing the whole Bottom Bar.
            extensionsToolbar.setGravity(android.view.Gravity.CENTER);
            extensionsToolbar.setClipChildren(false);
            extensionsToolbar.setClipToPadding(false);
            bottomBar.setClipChildren(false);
            bottomBar.setClipToPadding(false);

            int buttonWidth = 0;
            View referenceButton = findNamedView(
                    bottomBar,
                    res,
                    "new_tab_button",
                    "tab_switcher_button",
                    "menu_button");
            if (referenceButton != null) {
                buttonWidth = Math.max(
                        referenceButton.getWidth(),
                        referenceButton.getMeasuredWidth());
                ViewGroup.LayoutParams referenceLp =
                        referenceButton.getLayoutParams();
                if (buttonWidth <= 0
                        && referenceLp != null
                        && referenceLp.width > 0) {
                    buttonWidth = referenceLp.width;
                }
            }
            if (buttonWidth <= 0) {
                buttonWidth = Math.round(
                        48f * res.getDisplayMetrics().density);
            }

            // Each extension button keeps normal toolbar-button touch width.
            // Because the LinearLayout is centered and has no inter-item
            // margins, pinned action + Extensions appears as a tight "oo"
            // cluster while the surrounding native buttons stay put.
            int packedButtonWidth = buttonWidth;

            // Chromium 159 BottomBarView applies asymmetric vertical padding
            // when the bottom omnibox is present. The relocated tablet toolbar
            // does not participate in BottomBarButtonContainer.setTargetPaddings.
            // Match the actual native button padding, not a fixed pixel offset.
            if (referenceButton != null) {
                if (menuButton != null) {
                    matchBottomBarVerticalPadding(menuButton, referenceButton);
                }
                if (actionListView instanceof ViewGroup) {
                    ViewGroup actions = (ViewGroup) actionListView;
                    for (int i = 0; i < actions.getChildCount(); i++) {
                        matchBottomBarVerticalPadding(actions.getChildAt(i), referenceButton);
                    }
                }
            }

            if (menuButton != null) {
                ViewGroup.LayoutParams old = menuButton.getLayoutParams();
                LinearLayout.LayoutParams lp =
                        old instanceof LinearLayout.LayoutParams
                                ? (LinearLayout.LayoutParams) old
                                : new LinearLayout.LayoutParams(
                                        packedButtonWidth,
                                        ViewGroup.LayoutParams.MATCH_PARENT);
                if (lp.width != packedButtonWidth
                        || lp.weight != 0f
                        || lp.leftMargin != 0
                        || lp.rightMargin != 0) {
                    lp.width = packedButtonWidth;
                    lp.weight = 0f;
                    lp.leftMargin = 0;
                    lp.rightMargin = 0;
                    lp.setMarginStart(0);
                    lp.setMarginEnd(0);
                    menuButton.setLayoutParams(lp);
                }
            }

            if (actionListView != null) {
                int wantedWidth = actionCount * packedButtonWidth;
                ViewGroup.LayoutParams old = actionListView.getLayoutParams();
                LinearLayout.LayoutParams lp =
                        old instanceof LinearLayout.LayoutParams
                                ? (LinearLayout.LayoutParams) old
                                : new LinearLayout.LayoutParams(
                                        wantedWidth,
                                        ViewGroup.LayoutParams.MATCH_PARENT);
                if (lp.width != wantedWidth
                        || lp.weight != 0f
                        || lp.leftMargin != 0
                        || lp.rightMargin != 0) {
                    lp.width = wantedWidth;
                    lp.weight = 0f;
                    lp.leftMargin = 0;
                    lp.rightMargin = 0;
                    lp.setMarginStart(0);
                    lp.setMarginEnd(0);
                    actionListView.setLayoutParams(lp);
                }

                if (actionListView instanceof ViewGroup && actionCount > 0) {
                    ViewGroup group = (ViewGroup) actionListView;
                    group.setClipChildren(false);
                    group.setClipToPadding(false);

                    for (int i = 0; i < group.getChildCount(); i++) {
                        View child = group.getChildAt(i);
                        ViewGroup.LayoutParams childLp = child.getLayoutParams();
                        if (childLp != null
                                && childLp.width != packedButtonWidth) {
                            childLp.width = packedButtonWidth;
                            child.setLayoutParams(childLp);
                        }
                    }
                }
            }
            if (referenceButton != null && menuButton != null) {
                bottomBar.post(() -> alignExtensionIconsToNativeButton(
                        bottomBar, extensionsToolbar, referenceButton, menuButton));
            }
        } catch (Throwable t) {
            log("bottom bar equal-slot apply failed: " + stackSummary(t));
        }
    }

    private static void alignExtensionIconsToNativeButton(
            LinearLayout bottomBar, LinearLayout extensionsToolbar,
            View referenceButton, View menuButton) {
        if (extensionsToolbar.getParent() != bottomBar
                || bottomBar.getHeight() <= 0
                || referenceButton.getHeight() <= 0
                || menuButton.getHeight() <= 0
                || !referenceButton.isShown()) {
            return;
        }

        try {
            int[] referencePosition = new int[2];
            int[] menuPosition = new int[2];
            referenceButton.getLocationInWindow(referencePosition);
            menuButton.getLocationInWindow(menuPosition);

            // Match center of the drawable's content box, not the midpoint
            // of the View. BottomBarView dynamically changes its top/bottom
            // padding when the bar is compact or its top inset is removed.
            float referenceCenter = referencePosition[1]
                    + (referenceButton.getHeight()
                    + referenceButton.getPaddingTop()
                    - referenceButton.getPaddingBottom()) / 2f;
            float menuCenter = menuPosition[1]
                    + (menuButton.getHeight()
                    + menuButton.getPaddingTop()
                    - menuButton.getPaddingBottom()) / 2f;

            float oldTranslation = extensionsToolbar.getTranslationY();
            float targetTranslation = oldTranslation + referenceCenter - menuCenter;

            // A large displacement is evidence that the reference is in a
            // different window/toolbar layout; do not jump the entire cluster
            // across the screen on such a false positive.
            float limit = bottomBar.getHeight() / 3f;
            if (Math.abs(targetTranslation) > limit) {
                return;
            }
            if (Math.abs(targetTranslation - oldTranslation) >= 0.5f) {
                extensionsToolbar.setTranslationY(targetTranslation);
                log("Bottom Bar glyph alignment: measuredHeightPx="
                        + bottomBar.getHeight()
                        + " referencePadding="
                        + referenceButton.getPaddingTop() + "/"
                        + referenceButton.getPaddingBottom()
                        + " translationY=" + targetTranslation);
            }
        } catch (Throwable t) {
            log("Bottom Bar glyph alignment failed: " + stackSummary(t));
        }
    }

    private static void matchBottomBarVerticalPadding(View button, View reference) {
        int top = reference.getPaddingTop();
        int bottom = reference.getPaddingBottom();
        if (button.getPaddingTop() != top || button.getPaddingBottom() != bottom) {
            button.setPaddingRelative(button.getPaddingStart(), top,
                    button.getPaddingEnd(), bottom);
        }
    }

    private static boolean isCustomTabToolbarView(View view) {
        if (view == null) {
            return false;
        }
        try {
            Class<?> customTabToolbarClass =
                    XposedHelpers.findClassIfExists(
                            "org.chromium.chrome.browser.customtabs.features.toolbar.CustomTabToolbar",
                            chromeClassLoader);
            if (customTabToolbarClass != null) {
                return customTabToolbarClass.isInstance(view);
            }
        } catch (Throwable ignored) {
        }
        return view.getClass().getName().equals(
                "org.chromium.chrome.browser.customtabs.features.toolbar.CustomTabToolbar");
    }

    private static boolean isCustomTabToolbarActivity(
            Activity activity) {
        if (activity == null) {
            return false;
        }
        try {
            Resources res = activity.getResources();
            int toolbarId = res.getIdentifier(
                    "toolbar", "id", TARGET_PACKAGE);
            if (toolbarId == 0) {
                return false;
            }

            View toolbar = activity.findViewById(toolbarId);
            if (toolbar == null) {
                return false;
            }

            return isCustomTabToolbarView(toolbar);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Custom Tab uses an overlay FrameLayout for end-aligned action buttons.
     * The adaptive optional_button is where the Translate button is displayed.
     * Keep Chrome's optional-button reservation in the positioning model, hide
     * the actual optional button, and place the complete Extensions container
     * at exactly the same gravity/margins.
     *
     * Moving the complete container (rather than only extensions_menu_button)
     * keeps showExtensionsMenu() and temporary unpinned-action popup anchors
     * functional.
     */
    private static boolean relocateExtensionsContainerToCustomTab(
            Activity activity, Object coordinator) throws Throwable {
        Resources res = activity.getResources();

        int toolbarId = res.getIdentifier("toolbar", "id", TARGET_PACKAGE);
        if (toolbarId == 0) {
            return false;
        }

        View toolbar = activity.findViewById(toolbarId);
        if (toolbar == null || !isCustomTabToolbarActivity(activity)) {
            return false;
        }

        View extensionsContainer = findCoordinatorLinearContainer(coordinator);
        if (!(extensionsContainer instanceof LinearLayout)) {
            log("CCT relocation pending: Extensions container not inflated");
            return false;
        }

        int actionsId = res.getIdentifier(
                "action_buttons", "id", TARGET_PACKAGE);
        int optionalId = res.getIdentifier(
                "optional_button", "id", TARGET_PACKAGE);
        int extensionsMenuId = res.getIdentifier(
                "extensions_menu_button", "id", TARGET_PACKAGE);

        View actionButtonsView =
                actionsId != 0 ? toolbar.findViewById(actionsId) : null;
        View optionalButton =
                optionalId != 0 ? toolbar.findViewById(optionalId) : null;

        if (!(actionButtonsView instanceof FrameLayout)) {
            log("CCT relocation pending: action_buttons not available");
            return false;
        }
        if (optionalButton == null) {
            log("CCT relocation pending: optional/Translate button not inflated");
            return false;
        }
        if (extensionsMenuId == 0) {
            log("CCT relocation pending: extensions_menu_button id missing");
            return false;
        }

        FrameLayout actionButtons = (FrameLayout) actionButtonsView;
        LinearLayout extensionsToolbar = (LinearLayout) extensionsContainer;

        View extensionsMenuButton =
                CUSTOM_TAB_EXTENSION_BUTTONS.get(toolbar);

        if (extensionsMenuButton == null) {
            View candidate =
                    extensionsToolbar.findViewById(extensionsMenuId);
            if (candidate == null) {
                log("CCT relocation pending: real Extensions menu button unavailable");
                return false;
            }

            /*
             * Move only Chrome's real ListMenuButton into the CCT action slot.
             *
             * Unlike moving the entire Extensions container, this does not
             * disturb ExtensionActionListRecyclerView's parent/focus hierarchy.
             * ExtensionsMenuCoordinator and the property-model binder both
             * retain the original button object, so popup anchoring continues
             * to use the visible CCT button.
             *
             * ExtensionsToolbarCoordinatorImpl.showExtensionsMenu() later
             * performs mContainer.findViewById(extensions_menu_button), so
             * leave a tiny proxy View with the original id inside mContainer
             * that forwards programmatic performClick() calls to the moved
             * real button.
             */
            ViewGroup oldParent =
                    candidate.getParent() instanceof ViewGroup
                            ? (ViewGroup) candidate.getParent()
                            : null;
            if (oldParent == null) {
                log("CCT relocation pending: Extensions menu button parent unavailable");
                return false;
            }

            int oldIndex = oldParent.indexOfChild(candidate);
            ViewGroup.LayoutParams oldLayoutParams =
                    candidate.getLayoutParams();

            oldParent.removeView(candidate);

            final View realButton = candidate;
            View proxy = new View(candidate.getContext());
            proxy.setId(extensionsMenuId);
            proxy.setVisibility(View.GONE);
            proxy.setFocusable(false);
            proxy.setClickable(true);
            proxy.setImportantForAccessibility(
                    View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            proxy.setOnClickListener(v -> realButton.performClick());

            if (oldLayoutParams != null) {
                oldParent.addView(
                        proxy,
                        Math.max(0, Math.min(oldIndex, oldParent.getChildCount())),
                        oldLayoutParams);
            } else {
                oldParent.addView(
                        proxy,
                        Math.max(0, Math.min(oldIndex, oldParent.getChildCount())));
            }

            // Avoid duplicate ids in one activity tree. showExtensionsMenu()
            // finds the proxy by id; coordinators already hold realButton.
            realButton.setId(View.NO_ID);
            CUSTOM_TAB_EXTENSION_BUTTONS.put(toolbar, realButton);
            extensionsMenuButton = realButton;

            log("CCT: moved real Extensions menu button into optional slot "
                    + "and installed mContainer click proxy");
        }

        syncCustomTabMenuButtonToOptionalSlot(
                toolbar,
                actionButtons,
                optionalButton,
                extensionsMenuButton);

        if (!CUSTOM_TAB_LAYOUT_HOOKS.containsKey(toolbar)) {
            CUSTOM_TAB_LAYOUT_HOOKS.put(toolbar, Boolean.TRUE);
            final View stableExtensionsMenuButton = extensionsMenuButton;
            toolbar.addOnLayoutChangeListener(
                    (v, left, top, right, bottom,
                            oldLeft, oldTop, oldRight, oldBottom) -> {
                        try {
                            View currentOptional =
                                    optionalId != 0
                                            ? toolbar.findViewById(optionalId)
                                            : null;
                            if (currentOptional != null) {
                                syncCustomTabMenuButtonToOptionalSlot(
                                        toolbar,
                                        actionButtons,
                                        currentOptional,
                                        stableExtensionsMenuButton);
                            }
                        } catch (Throwable t) {
                            log("CCT menu-slot sync failed: "
                                    + stackSummary(t));
                        }
                    });
        }

        /*
         * Action-list transitions remain rooted in Chrome's original
         * Extensions hierarchy. Only the menu button itself moved.
         */
        View actionList = findNamedView(
                extensionsToolbar, res, "extension_action_list");
        ViewGroup originalParent =
                extensionsToolbar.getParent() instanceof ViewGroup
                        ? (ViewGroup) extensionsToolbar.getParent()
                        : null;
        if (actionList != null && originalParent != null) {
            rebindTransitionRoot(actionList, originalParent);
        }

        return true;
    }

    private static void syncCustomTabMenuButtonToOptionalSlot(
            View toolbar,
            FrameLayout actionButtons,
            View optionalButton,
            View extensionsMenuButton) {

        if (toolbar == null
                || actionButtons == null
                || optionalButton == null
                || extensionsMenuButton == null) {
            return;
        }

        ViewGroup.LayoutParams optionalBase =
                optionalButton.getLayoutParams();
        if (!(optionalBase instanceof FrameLayout.LayoutParams)) {
            return;
        }

        FrameLayout.LayoutParams source =
                (FrameLayout.LayoutParams) optionalBase;

        optionalButton.setVisibility(View.INVISIBLE);
        optionalButton.setClickable(false);
        optionalButton.setFocusable(false);
        optionalButton.setImportantForAccessibility(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO);

        if (extensionsMenuButton.getParent() != actionButtons) {
            ViewGroup currentParent =
                    extensionsMenuButton.getParent() instanceof ViewGroup
                            ? (ViewGroup) extensionsMenuButton.getParent()
                            : null;
            if (currentParent != null) {
                currentParent.removeView(extensionsMenuButton);
            }
            actionButtons.addView(extensionsMenuButton);
        }

        FrameLayout.LayoutParams target =
                extensionsMenuButton.getLayoutParams()
                                instanceof FrameLayout.LayoutParams
                        ? (FrameLayout.LayoutParams)
                                extensionsMenuButton.getLayoutParams()
                        : new FrameLayout.LayoutParams(
                                source.width,
                                source.height);

        target.width = source.width;
        target.height = source.height;
        target.gravity = source.gravity;
        target.leftMargin = source.leftMargin;
        target.topMargin = source.topMargin;
        target.rightMargin = source.rightMargin;
        target.bottomMargin = source.bottomMargin;
        target.setMarginStart(source.getMarginStart());
        target.setMarginEnd(source.getMarginEnd());
        extensionsMenuButton.setLayoutParams(target);

        extensionsMenuButton.setTranslationX(0f);
        extensionsMenuButton.setTranslationY(0f);
        extensionsMenuButton.setVisibility(View.VISIBLE);
        extensionsMenuButton.setAlpha(1.0f);
        extensionsMenuButton.setEnabled(true);
        extensionsMenuButton.setClickable(true);
        extensionsMenuButton.setFocusable(true);
        extensionsMenuButton.setImportantForAccessibility(
                View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        extensionsMenuButton.bringToFront();
    }

    private static void rebindTransitionRoot(
            View actionListView, ViewGroup newRoot) {
        if (actionListView == null || newRoot == null) {
            return;
        }

        // Structural fallback: ExtensionActionListRecyclerView retains a
        // ViewGroup transition root that initially points at ToolbarPhone /
        // ToolbarTablet. Replace that field by identity/type rather than name.
        Class<?> type = actionListView.getClass();
        while (type != null) {
            try {
                for (Field field : type.getDeclaredFields()) {
                    field.setAccessible(true);
                    Object value = field.get(actionListView);
                    if (!(value instanceof ViewGroup)) {
                        continue;
                    }

                    String valueName = value.getClass().getName();
                    if (valueName.contains(".toolbar.top.Toolbar")
                            || valueName.contains(
                                    ".customtabs.features.toolbar.CustomTabToolbar")
                            || value == actionListView.getParent()) {
                        field.set(actionListView, newRoot);
                        log("rebound extension transition root via field "
                                + type.getName() + "." + field.getName());
                        return;
                    }
                }
            } catch (Throwable ignored) {}
            type = type.getSuperclass();
        }

        log("extension transition-root field not found structurally");
    }

    private static Object findObjectReferencingView(
            Object root, View target) {
        if (root == null || target == null) {
            return null;
        }

        Class<?> type = root.getClass();
        while (type != null) {
            try {
                for (Field field : type.getDeclaredFields()) {
                    if (field.getType().isPrimitive()) {
                        continue;
                    }
                    field.setAccessible(true);
                    Object candidate = field.get(root);
                    if (candidate == null
                            || candidate instanceof View
                            || candidate == root) {
                        continue;
                    }

                    if (objectDirectlyReferences(candidate, target)) {
                        return candidate;
                    }
                }
            } catch (Throwable ignored) {}
            type = type.getSuperclass();
        }

        return null;
    }

    private static boolean objectDirectlyReferences(
            Object object, View target) {
        Class<?> type = object.getClass();
        while (type != null) {
            try {
                for (Field field : type.getDeclaredFields()) {
                    if (field.getType().isPrimitive()) {
                        continue;
                    }
                    field.setAccessible(true);
                    if (field.get(object) == target) {
                        return true;
                    }
                }
            } catch (Throwable ignored) {}
            type = type.getSuperclass();
        }
        return false;
    }

    private static Activity unwrapActivity(Context context) {
        Context current = context;
        while (current != null) {
            if (current instanceof Activity) {
                return (Activity) current;
            }
            if (!(current instanceof ContextWrapper)) {
                return null;
            }
            Context next = ((ContextWrapper) current).getBaseContext();
            if (next == current) {
                return null;
            }
            current = next;
        }
        return null;
    }

    private static View directChildOf(ViewGroup parent, View descendant) {
        View current = descendant;
        while (current != null) {
            if (current.getParent() == parent) {
                return current;
            }
            if (!(current.getParent() instanceof View)) {
                return null;
            }
            current = (View) current.getParent();
        }
        return null;
    }

    private static View findNamedView(
            View root,
            Resources resources,
            String... names) {

        for (String name : names) {
            int id = resources.getIdentifier(name, "id", TARGET_PACKAGE);
            if (id == 0) {
                continue;
            }

            View found = root.findViewById(id);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static void scheduleTemporaryPopoutCleanup() {
        java.util.ArrayList<View> pending = new java.util.ArrayList<>();
        synchronized (TEMP_POPOUT_ACTION_LISTS) {
            pending.addAll(TEMP_POPOUT_ACTION_LISTS.keySet());
        }

        for (View actionList : pending) {
            if (actionList != null) {
                waitForTemporaryActionRemoval(actionList, 0);
            }
        }
    }

    private static void waitForTemporaryActionRemoval(
            View actionListView, int attempt) {
        Integer baseValue =
                TEMP_POPOUT_BASE_ACTION_COUNTS.get(actionListView);
        if (baseValue == null) {
            TEMP_POPOUT_ACTION_LISTS.remove(actionListView);
            refreshBottomBarGeometry();
            return;
        }

        final int baseActionCount = baseValue;
        actionListView.postDelayed(() -> {
            try {
                int childCount =
                        actionListView instanceof ViewGroup
                                ? ((ViewGroup) actionListView).getChildCount()
                                : 0;

                if (childCount <= baseActionCount || attempt >= 30) {
                    TEMP_POPOUT_ACTION_LISTS.remove(actionListView);
                    TEMP_POPOUT_BASE_ACTION_COUNTS.remove(actionListView);

                    refreshBottomBarGeometry();

                    log("temporary popout cleanup complete: childCount="
                            + childCount
                            + " baseActionCount="
                            + baseActionCount
                            + " attempts="
                            + attempt);
                    return;
                }

                waitForTemporaryActionRemoval(
                        actionListView, attempt + 1);
            } catch (Throwable t) {
                log("temporary popout cleanup polling failed: "
                        + stackSummary(t));
            }
        }, attempt == 0 ? 16L : 32L);
    }

    private static void refreshBottomBarGeometry() {
        try {
            synchronized (ACTIVE_COORDINATORS) {
                for (Map.Entry<Activity, Object> entry
                        : ACTIVE_COORDINATORS.entrySet()) {
                    Activity activity = entry.getKey();
                    Object coordinator = entry.getValue();

                    if (activity == null
                            || coordinator == null
                            || activity.isFinishing()
                            || activity.isDestroyed()) {
                        continue;
                    }

                    int bottomBarId = activity.getResources().getIdentifier(
                            "bottom_bar_container",
                            "id",
                            TARGET_PACKAGE);
                    View bottomBarView =
                            bottomBarId != 0
                                    ? activity.findViewById(bottomBarId)
                                    : null;
                    LinearLayout extensionsToolbar =
                            findCoordinatorLinearContainer(coordinator);

                    if (bottomBarView instanceof LinearLayout
                            && extensionsToolbar != null
                            && extensionsToolbar.getParent() == bottomBarView) {
                        LinearLayout bottomBar =
                                (LinearLayout) bottomBarView;
                        applyBottomBarEqualSlots(
                                bottomBar, extensionsToolbar);
                        bottomBar.requestLayout();
                        bottomBar.post(() -> {
                            applyBottomBarEqualSlots(
                                    bottomBar, extensionsToolbar);
                            bottomBar.requestLayout();
                        });
                    }
                }
            }
        } catch (Throwable t) {
            log("Bottom Bar geometry refresh failed: " + stackSummary(t));
        }
    }

    private static void rememberExtensionBridge(Object bridge) {
        if (bridge == null) return;

        synchronized (ACTIVE_COORDINATORS) {
            for (Map.Entry<Activity, Object> entry : ACTIVE_COORDINATORS.entrySet()) {
                Activity activity = entry.getKey();
                if (activity != null
                        && !activity.isFinishing()
                        && !activity.isDestroyed()) {
                    ACTIVE_EXTENSION_BRIDGES.put(activity, bridge);
                    return;
                }
            }
        }
    }

    /**
     * A temporary (unpinned) extension action is popped out by Chromium in
     * ExtensionActionListMediator.requestActionVisibility(). Closing the popup
     * clears mPoppedOutActionId via undoPopout(), but ToolbarPhone has no
     * desktop width-consumer pass that reconciles the action RecyclerView.
     *
     * ExtensionActionPopup.destroy() is not a stable R8 hook target. Observe
     * Android's PopupWindow.dismiss() instead and wait until Chrome has
     * completed its original dismissal callbacks. The native-facing
     * ExtensionsToolbarBridge methods below are kept by @CalledByNative.
     *
     * Do not change popup touch handling. Other Chrome popups are ignored
     * unless a temporary action is currently being tracked.
     */
    private static void installTemporaryPopupDismissReconcile() {
        try {
            Method dismiss = android.widget.PopupWindow.class
                    .getDeclaredMethod("dismiss");
            XposedBridge.hookMethod(dismiss, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (TEMP_POPOUT_ACTION_LISTS.isEmpty()) {
                        return;
                    }

                    // onDismiss -> closePopup -> undoPopout() must finish first.
                    new android.os.Handler(android.os.Looper.getMainLooper())
                            .post(ChromeInitHook::reconcileAfterPopupDismiss);
                }
            });
            log("installed PopupWindow.dismiss temporary popout cleanup");
        } catch (Throwable t) {
            log("could not hook PopupWindow.dismiss for temporary popout: "
                    + stackSummary(t));
        }
    }

    private static void reconcileAfterPopupDismiss() {
        if (TEMP_POPOUT_ACTION_LISTS.isEmpty()) {
            return;
        }

        try {
            int reconciled = 0;
            int stillOpen = 0;

            synchronized (ACTIVE_EXTENSION_BRIDGES) {
                for (Map.Entry<Activity, Object> entry
                        : ACTIVE_EXTENSION_BRIDGES.entrySet()) {
                    Activity activity = entry.getKey();
                    Object bridge = entry.getValue();
                    if (activity == null
                            || bridge == null
                            || activity.isFinishing()
                            || activity.isDestroyed()) {
                        continue;
                    }

                    try {
                        Method hasActivePopup = bridge.getClass()
                                .getDeclaredMethod("hasActivePopup");
                        Method hasPoppedOutAction = bridge.getClass()
                                .getDeclaredMethod("hasPoppedOutAction");
                        hasActivePopup.setAccessible(true);
                        hasPoppedOutAction.setAccessible(true);

                        boolean popupActive =
                                Boolean.TRUE.equals(hasActivePopup.invoke(bridge));
                        boolean poppedOut =
                                Boolean.TRUE.equals(hasPoppedOutAction.invoke(bridge));

                        if (popupActive || poppedOut) {
                            // This can also be a dismissal of the Extensions
                            // list menu while an action popup is still opening.
                            // Never remove its anchor prematurely.
                            stillOpen++;
                            continue;
                        }

                        Method refresh = bridge.getClass()
                                .getDeclaredMethod("onPinnedActionsChanged");
                        refresh.setAccessible(true);
                        refresh.invoke(bridge);
                        reconciled++;
                    } catch (Throwable t) {
                        log("popup dismiss reconcile failed: " + stackSummary(t));
                    }
                }
            }

            if (reconciled > 0 && stillOpen == 0) {
                TEMP_POPOUT_ACTION_LISTS.clear();
                TEMP_POPOUT_BASE_ACTION_COUNTS.clear();
                refreshBottomBarGeometry();
                log("popup dismiss cleanup: temporary toolbar action removed; "
                        + "reconciled=" + reconciled);
            }
        } catch (Throwable t) {
            log("popup dismiss cleanup failed: " + stackSummary(t));
        }
    }

    /**
     * ExtensionsToolbarBridge is JNI-facing and its class/method name is kept
     * in the release APK. Native executeAction() eventually calls triggerPopup().
     * At that point ExtensionActionListMediator has already set its temporary
     * popped-out action ID, but Phone Toolbar never runs Desktop's width
     * consumers. Force their equivalent here.
     */
    private static void installExtensionPopupWidthBridge(ClassLoader classLoader) {
        Class<?> bridgeClass = XposedHelpers.findClassIfExists(
                "org.chromium.chrome.browser.ui.extensions.ExtensionsToolbarBridge",
                classLoader);
        if (bridgeClass == null) {
            log("ExtensionsToolbarBridge not found; popup width bridge unavailable");
            return;
        }

        try {
            // Chrome 158: triggerPopup(String, ExtensionActionPopupContents,
            // boolean). The second parameter is a Java object, NOT a long JNI
            // pointer. R8 may rename the contents class, so resolve it from
            // the retained @CalledByNative method signature rather than a
            // hard-coded class name.
            Method target = null;
            for (Method method : bridgeClass.getDeclaredMethods()) {
                Class<?>[] parameters = method.getParameterTypes();
                if (!"triggerPopup".equals(method.getName())
                        || parameters.length != 3
                        || parameters[0] != String.class
                        || parameters[1].isPrimitive()
                        || parameters[2] != boolean.class
                        || method.getReturnType() != void.class) {
                    continue;
                }
                if (target != null) {
                    log("popup bridge: ambiguous triggerPopup overloads; refusing to hook");
                    return;
                }
                target = method;
            }

            if (target == null) {
                log("popup bridge: triggerPopup(String, object, boolean) absent");
                return;
            }

            target.setAccessible(true);
            XposedBridge.hookMethod(
                    target,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            String actionId = param.args != null
                                            && param.args.length > 0
                                            && param.args[0] instanceof String
                                    ? (String) param.args[0] : null;
                            if (actionId == null) {
                                log("popup bridge: triggerPopup missing action ID");
                                return;
                            }
                            if (param.getThrowable() != null) {
                                log("popup bridge: triggerPopup failed before layout: "
                                        + stackSummary(param.getThrowable()));
                                return;
                            }
                            log("popup bridge: triggerPopup invoked for " + actionId);
                            try {
                                rememberExtensionBridge(param.thisObject);
                                forcePendingExtensionActionLayout(
                                        param.thisObject, actionId);
                            } catch (Throwable t) {
                                log("popup width bridge failed: " + stackSummary(t));
                            }
                        }
                    });
            log("installed ExtensionsToolbarBridge.triggerPopup width bridge; "
                    + "contentsType=" + target.getParameterTypes()[1].getName());
        } catch (Throwable t) {
            log("could not hook ExtensionsToolbarBridge.triggerPopup: "
                    + stackSummary(t));
        }
    }

    private static void forcePendingExtensionActionLayout(
            Object extensionsToolbarBridge,
            String actionId) throws Throwable {
        Object coordinator = null;
        Activity activity = null;

        synchronized (ACTIVE_COORDINATORS) {
            for (Map.Entry<Activity, Object> entry
                    : ACTIVE_COORDINATORS.entrySet()) {
                Activity candidate = entry.getKey();
                if (candidate != null
                        && !candidate.isFinishing()
                        && !candidate.isDestroyed()) {
                    activity = candidate;
                    coordinator = entry.getValue();
                    break;
                }
            }
        }

        if (coordinator == null || activity == null) {
            log("popup bridge: no active coordinator");
            return;
        }

        LinearLayout extensionsToolbar =
                findCoordinatorLinearContainer(coordinator);
        if (extensionsToolbar == null) {
            int containerId = activity.getResources().getIdentifier(
                    "extensions_toolbar_container", "id", TARGET_PACKAGE);
            View byId = containerId != 0
                    ? activity.findViewById(containerId)
                    : null;
            if (byId instanceof LinearLayout) {
                extensionsToolbar = (LinearLayout) byId;
            }
        }

        if (extensionsToolbar == null) {
            log("popup bridge: extensions toolbar container not found");
            return;
        }

        View recyclerView = findNamedView(
                extensionsToolbar,
                activity.getResources(),
                "extension_action_list");
        if (recyclerView == null) {
            log("popup bridge: extension_action_list not found");
            return;
        }

        Object actionListCoordinator =
                findObjectReferencingView(coordinator, recyclerView);
        if (actionListCoordinator == null) {
            log("popup bridge: action-list coordinator not found structurally");
            return;
        }

        Method getButtonMethod = null;
        try {
            for (Method method : actionListCoordinator.getClass().getDeclaredMethods()) {
                Class<?>[] params = method.getParameterTypes();
                if (params.length == 1
                        && params[0] == String.class
                        && View.class.isAssignableFrom(method.getReturnType())) {
                    method.setAccessible(true);
                    getButtonMethod = method;
                    break;
                }
            }
        } catch (Throwable t) {
            log("popup bridge: anchor method structural scan failed: "
                    + stackSummary(t));
        }

        if (getButtonMethod == null) {
            log("popup bridge: String->View anchor method missing on "
                    + actionListCoordinator.getClass().getName());
            return;
        }

        boolean actionAlreadyVisible = false;
        try {
            Object existingAnchor =
                    getButtonMethod.invoke(actionListCoordinator, actionId);
            actionAlreadyVisible = existingAnchor instanceof View;
        } catch (Throwable t) {
            log("popup bridge: pre-reconcile anchor check failed: "
                    + stackSummary(t));
        }

        if (!actionAlreadyVisible) {
            int baseActionCount = 0;
            if (recyclerView instanceof ViewGroup) {
                baseActionCount = ((ViewGroup) recyclerView).getChildCount();
            }
            TEMP_POPOUT_ACTION_LISTS.put(recyclerView, Boolean.TRUE);
            TEMP_POPOUT_BASE_ACTION_COUNTS.put(
                    recyclerView, baseActionCount);
            log("popup bridge: temporary unpinned action will reuse existing Bottom Bar slot; baseActionCount="
                    + baseActionCount);
        }

        // requestShowPopup()/requestActionVisibility() has already run by the
        // time this after-hook executes, so mPoppedOutActionId is populated.
        // The Phone toolbar never calls the Desktop width consumers, and R8
        // has removed their coordinator wrappers entirely in this build.
        //
        // onPinnedActionsChanged() is @CalledByNative and therefore kept. Its
        // observer path calls ExtensionActionListMediator.reconcileActionItems(),
        // which is exactly what is needed to materialize the temporary
        // unpinned action model without changing the actual pinned state.
        try {
            Method refresh = extensionsToolbarBridge.getClass()
                    .getDeclaredMethod("onPinnedActionsChanged");
            refresh.setAccessible(true);
            refresh.invoke(extensionsToolbarBridge);
            log("popup bridge: forced action-list reconcile via onPinnedActionsChanged()");
        } catch (Throwable t) {
            if (!actionAlreadyVisible) {
                TEMP_POPOUT_ACTION_LISTS.remove(recyclerView);
                TEMP_POPOUT_BASE_ACTION_COUNTS.remove(recyclerView);
            }
            log("popup bridge: reconcile trigger failed: " + stackSummary(t));
            return;
        }
        recyclerView.requestLayout();

        log("popup bridge: waiting for temporary action anchor " + actionId);

        pollForExtensionAnchorAndFlush(
                actionId,
                actionListCoordinator,
                getButtonMethod,
                recyclerView,
                0);
    }

    private static void pollForExtensionAnchorAndFlush(
            String actionId,
            Object actionListCoordinator,
            Method getButtonMethod,
            View recyclerView,
            int attempt) {

        recyclerView.postDelayed(() -> {
            try {
                recyclerView.requestLayout();

                View anchor = null;
                if (getButtonMethod != null) {
                    try {
                        Object value = getButtonMethod.invoke(
                                actionListCoordinator, actionId);
                        if (value instanceof View) {
                            anchor = (View) value;
                        }
                    } catch (Throwable t) {
                        log("popup anchor lookup failed: " + stackSummary(t));
                    }
                }

                if (anchor != null
                        && anchor.isAttachedToWindow()
                        && anchor.getWidth() > 0
                        && anchor.getHeight() > 0) {
                    log("popup bridge: temporary anchor ready "
                            + anchor.getWidth() + "x" + anchor.getHeight()
                            + "; flushing pending popup callback");

                    if (flushPendingRecyclerRunnables(recyclerView)) {
                        return;
                    }

                    // The normal layout listener may have already consumed the
                    // runnable between polling and this point. Trigger another
                    // layout so any still-queued callback is delivered.
                    recyclerView.requestLayout();
                    recyclerView.post(recyclerView::requestLayout);
                    return;
                }

                if (attempt < 30) {
                    pollForExtensionAnchorAndFlush(
                            actionId,
                            actionListCoordinator,
                            getButtonMethod,
                            recyclerView,
                            attempt + 1);
                } else {
                    log("popup bridge: temporary anchor never became ready");
                    dumpPopupRecyclerState(
                            actionId,
                            actionListCoordinator,
                            recyclerView);
                }
            } catch (Throwable t) {
                log("popup anchor polling failed: " + stackSummary(t));
            }
        }, attempt == 0 ? 16L : 32L);
    }

    @SuppressWarnings("unchecked")
    private static boolean flushPendingRecyclerRunnables(View recyclerView) {
        try {
            Class<?> type = recyclerView.getClass();

            while (type != null
                    && type.getName().startsWith(
                            "org.chromium.chrome.browser.toolbar.extensions")) {
                for (Field field : type.getDeclaredFields()) {
                    if (!java.util.List.class.isAssignableFrom(field.getType())) {
                        continue;
                    }

                    field.setAccessible(true);
                    Object value = field.get(recyclerView);
                    if (!(value instanceof java.util.List)) {
                        continue;
                    }

                    java.util.List<?> list = (java.util.List<?>) value;
                    if (list.isEmpty()) {
                        continue;
                    }

                    boolean allRunnable = true;
                    java.util.ArrayList<Runnable> runnables =
                            new java.util.ArrayList<>();
                    for (Object item : list) {
                        if (!(item instanceof Runnable)) {
                            allRunnable = false;
                            break;
                        }
                        runnables.add((Runnable) item);
                    }

                    if (!allRunnable || runnables.isEmpty()) {
                        continue;
                    }

                    ((java.util.List<Object>) list).clear();
                    log("popup bridge: flushing "
                            + runnables.size() + " pending RecyclerView runnable(s)");

                    for (Runnable runnable : runnables) {
                        recyclerView.post(runnable);
                    }
                    return true;
                }
                type = type.getSuperclass();
            }
        } catch (Throwable t) {
            log("popup runnable flush failed: " + stackSummary(t));
        }
        return false;
    }

    private static void dumpPopupRecyclerState(
            String actionId,
            Object actionListCoordinator,
            View recyclerView) {
        try {
            StringBuilder out = new StringBuilder();
            out.append("popup debug action=").append(actionId)
                    .append(" recycler=")
                    .append(recyclerView.getClass().getName())
                    .append(" size=")
                    .append(recyclerView.getWidth())
                    .append("x")
                    .append(recyclerView.getHeight())
                    .append(" shown=")
                    .append(recyclerView.isShown());

            if (recyclerView instanceof ViewGroup) {
                out.append(" childCount=")
                        .append(((ViewGroup) recyclerView).getChildCount());
            }

            log(out.toString());
        } catch (Throwable t) {
            log("popup debug dump failed: " + stackSummary(t));
        }
    }

    private static void dumpDeclaredMethodShapes(Class<?> type) {
        try {
            StringBuilder out = new StringBuilder();
            out.append("declared methods on ").append(type.getName()).append(": ");
            Method[] methods = type.getDeclaredMethods();
            for (int i = 0; i < methods.length; i++) {
                Method method = methods[i];
                out.append(method.getName()).append("(");
                Class<?>[] params = method.getParameterTypes();
                for (int p = 0; p < params.length; p++) {
                    if (p > 0) out.append(",");
                    out.append(params[p].getSimpleName());
                }
                out.append(")->").append(method.getReturnType().getSimpleName());
                if (i + 1 < methods.length) out.append("; ");
            }
            log(out.toString());
        } catch (Throwable t) {
            log("could not dump method shapes: " + stackSummary(t));
        }
    }

    private static LinearLayout findCoordinatorLinearContainer(Object coordinator) {
        try {
            for (Field field : coordinator.getClass().getDeclaredFields()) {
                if (!LinearLayout.class.isAssignableFrom(field.getType())) {
                    continue;
                }
                field.setAccessible(true);
                Object value = field.get(coordinator);
                if (value instanceof LinearLayout) {
                    return (LinearLayout) value;
                }
            }
        } catch (Throwable t) {
            log("could not resolve coordinator LinearLayout container: "
                    + stackSummary(t));
        }
        return null;
    }

    private static void showRepairFailure(Activity activity) {
        if (activity == null
                || activity.isFinishing()
                || activity.isDestroyed()) {
            return;
        }
        try {
            String detail = lastRepairFailure;
            activity.runOnUiThread(() ->
                    android.widget.Toast.makeText(
                            activity,
                            "ChromeMobileCompat: " + detail,
                            android.widget.Toast.LENGTH_LONG)
                            .show());
        } catch (Throwable ignored) {
        }
    }

    private static String stackSummary(Throwable t) {
        StringBuilder out = new StringBuilder();
        out.append(t.getClass().getName());
        if (t.getMessage() != null) {
            out.append(": ").append(t.getMessage());
        }

        StackTraceElement[] stack = t.getStackTrace();
        int max = Math.min(stack.length, 4);
        for (int i = 0; i < max; i++) {
            out.append(" | ").append(stack[i]);
        }
        return out.toString();
    }

    private static void log(String message) {
        android.util.Log.i(TAG, message);
        XposedBridge.log(TAG + ": " + message);
    }
}
