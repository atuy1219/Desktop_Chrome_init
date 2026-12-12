package com.atuy.chromemobilecompat;

import android.app.Application;
import android.content.pm.ApplicationInfo;
import com.atuy.chromemobilecompat.compat.XposedBridge;
import org.luckypray.dexkit.wrap.DexField;
import org.luckypray.dexkit.wrap.DexMethod;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipFile;

/** Process-local installation pass; stores successful, validated descriptors only. */
final class PatchRuntime implements AutoCloseable {
    interface Validator { void check(Map<String,String> targets) throws Throwable; }
    private static ApplicationInfo module;
    private static boolean loaded;

    private final ClassLoader loader;
    private final DexKitSession dex;
    private final PatchCache cache;

    private PatchRuntime(ClassLoader loader, DexKitSession dex, PatchCache cache) {
        this.loader = loader;
        this.dex = dex;
        this.cache = cache;
    }

    static void setModule(ApplicationInfo info) { module = info; }

    static List<String> paths(ApplicationInfo host) {
        var paths = new LinkedHashSet<String>();
        if (host.sourceDir != null) paths.add(host.sourceDir);
        if (host.splitSourceDirs != null) {
            for (String split : host.splitSourceDirs) if (split != null) paths.add(split);
        }
        if (host.sharedLibraryFiles != null) {
            for (String path : host.sharedLibraryFiles) if (path != null && path.endsWith(".apk")) paths.add(path);
        }
        return new ArrayList<>(paths);
    }

    static PatchRuntime open(ClassLoader loader, ApplicationInfo host, Application app) {
        var paths = paths(host);
        PatchCache cache = null;
        if (app != null) {
            try {
                var info = app.getPackageManager().getPackageInfo(app.getPackageName(), 0);
                cache = PatchCache.open(new File(app.getNoBackupFilesDir(), "chromemobilecompat"),
                        info.getLongVersionCode(), PatchFingerprints.SCHEMA, paths);
            } catch (Exception ex) {
                XposedBridge.log("Fingerprint cache unavailable: " + ex.getClass().getSimpleName());
            }
        }
        return new PatchRuntime(loader, new DexKitSession(paths), cache);
    }

    Map<String,String> resolve(String id, PatchFingerprints.Search fingerprint, Validator validate) {
        long start = System.nanoTime();
        if (cache != null) {
            var saved = cache.get(id);
            if (saved != null) {
                try {
                    validate.check(saved);
                    explain(id, 1, "validated cache", start);
                    return saved;
                } catch (Throwable ex) {
                    // Wrong loader can be transient. Never blacklist a descriptor
                    // that might still be valid in the real split loader.
                    XposedBridge.log(id + ": cached exact member unavailable in this loader");
                }
            }
        }
        ChromeCompatibilityStatus.patch(id, "解析中");
        try {
            ensureNative();
            var result = fingerprint.find(dex.bridge());
            explain(id, result.count(), result.reason(), start);
            if (result.count() != 1) {
                ChromeCompatibilityStatus.patch(id, result.count() == 0 ? "対象なし" : "候補が複数存在");
                return null;
            }
            var targets = result.targets();
            validate.check(targets);
            if (cache != null) {
                try { cache.put(id, targets); }
                catch (IOException ex) { XposedBridge.log(id + ": fingerprint cache write skipped"); }
            }
            return targets;
        } catch (Throwable error) {
            explain(id, 0, error.toString(), start);
            ChromeCompatibilityStatus.patch(id, "Hook失敗");
            return null;
        }
    }

    static void explain(String id, int count, String reason, long start) {
        XposedBridge.log("Fingerprint " + id + " candidates=" + count + " reason=" + reason
                + " elapsedMs=" + ((System.nanoTime() - start) / 1_000_000));
    }

    Class<?> type(String name) throws ClassNotFoundException {
        return Class.forName(name, false, loader);
    }

    Method method(Map<String,String> targets, String key, boolean stat) throws Exception {
        String d = targets.get(key);
        if (d == null) throw new NoSuchMethodException(key);
        Method result = new DexMethod(d).getMethodInstance(loader, stat);
        if (!d.equals(new DexMethod(result).toString()) || Modifier.isStatic(result.getModifiers()) != stat) {
            throw new NoSuchMethodException(key + " signature mismatch");
        }
        return result;
    }

    Field field(Map<String,String> targets, String key, boolean stat) throws Exception {
        String d = targets.get(key);
        if (d == null) throw new NoSuchFieldException(key);
        Field result = new DexField(d).getFieldInstance(loader, stat);
        if (!d.equals(new DexField(result).toString()) || Modifier.isStatic(result.getModifiers()) != stat) {
            throw new NoSuchFieldException(key + " signature mismatch");
        }
        return result;
    }

    private static synchronized void ensureNative() {
        if (loaded) return;
        try {
            System.loadLibrary("dexkit");
        } catch (UnsatisfiedLinkError original) {
            ApplicationInfo info = module;
            if (info == null) throw original;
            if (info.nativeLibraryDir != null) {
                File f = new File(info.nativeLibraryDir, "libdexkit.so");
                if (f.isFile()) {
                    try { System.load(f.getAbsolutePath()); loaded = true; return; }
                    catch (UnsatisfiedLinkError ignored) {}
                }
            }
            final String member = "lib/arm64-v8a/libdexkit.so";
            for (String path : paths(info)) {
                try (ZipFile zip = new ZipFile(path)) {
                    if (zip.getEntry(member) == null) continue;
                    System.load(path + "!/" + member);
                    loaded = true;
                    return;
                } catch (IOException | UnsatisfiedLinkError ignored) {}
            }
            throw original;
        }
        loaded = true;
    }

    @Override public void close() { dex.close(); }
}
