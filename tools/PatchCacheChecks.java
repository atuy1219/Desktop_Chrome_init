package com.atuy.chromemobilecompat;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Runs on a host JDK; no emulator, network, or Chrome APK is needed. */
public final class PatchCacheChecks {
    private static final long VERSION = 123408074;
    private static final int SCHEMA = 1;
    private static final Map<String, String> MATCH = Collections.singletonMap(
            "initializer", "Lsynthetic/Toolbar;->init(Ljava/lang/Runnable;)V");

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
    }

    private static PatchCache open(Path directory, long version, int schema, Path... apks)
            throws IOException {
        List<String> paths = new ArrayList<>();
        for (Path apk : apks) paths.add(apk.toString());
        return PatchCache.open(directory.toFile(), version, schema, paths);
    }

    private static void apk(Path file, byte stamp, boolean hasDex) throws IOException {
        try (ZipOutputStream archive = new ZipOutputStream(Files.newOutputStream(file))) {
            archive.putNextEntry(new ZipEntry("AndroidManifest.xml"));
            archive.write(new byte[]{1, 2, 3});
            archive.closeEntry();
            if (hasDex) {
                for (String name : Arrays.asList("classes.dex", "classes2.dex")) {
                    archive.putNextEntry(new ZipEntry(name));
                    archive.write(new byte[]{100, 101, stamp});
                    archive.closeEntry();
                }
            }
        }
    }

    public static void main(String[] arguments) throws Exception {
        if ("worker".equals(arguments[0])) {
            PatchCache cache = PatchCache.open(new File(arguments[1]), VERSION, SCHEMA,
                    Arrays.asList(arguments[3], arguments[4]));
            cache.put(arguments[2], MATCH);
            return;
        }

        Path root = Path.of(arguments[0]);
        Path directory = root.resolve("store");
        Path base = root.resolve("base.apk");
        Path split = root.resolve("split_chrome.apk");
        Path config = root.resolve("split_config.apk");
        Path file = directory.resolve("fingerprints.v1");
        apk(base, (byte) 0, false);
        apk(split, (byte) 10, true);
        apk(config, (byte) 20, false);

        PatchCache cache = open(directory, VERSION, SCHEMA, base, split);
        check(cache.get("extensions") == null, "initial miss");
        check(!Files.exists(directory), "initial read does not write");
        try {
            cache.put("extensions", Collections.emptyMap());
            throw new AssertionError("negative cache record accepted");
        } catch (IOException expected) {
            check(!Files.exists(directory), "negative result did not write");
        }

        cache.put("extensions", MATCH);
        check(MATCH.equals(cache.get("extensions")), "same-process positive");
        check(MATCH.equals(open(directory, VERSION, SCHEMA, split, base).get("extensions")),
                "reused across instances; reordered APK inventory");
        check(MATCH.equals(open(directory, VERSION, SCHEMA, split, base, base).get("extensions")),
                "duplicate APK paths do not alter the identity");
        check(open(directory, VERSION + 1, SCHEMA, base, split).get("extensions") == null,
                "version invalidates");
        check(open(directory, VERSION, SCHEMA + 1, base, split).get("extensions") == null,
                "fingerprint schema invalidates");
        check(open(directory, VERSION, SCHEMA, base, split, config).get("extensions") == null,
                "adding a resource-only split invalidates");
        check(open(directory, VERSION, SCHEMA, base).get("extensions") == null,
                "removing a code split invalidates");

        cache.invalidate("extensions");
        check(cache.get("extensions") == null, "in-memory invalidation");
        check(open(directory, VERSION, SCHEMA, base, split).get("extensions") == null,
                "persistent invalidation");

        cache.put("extensions", MATCH);
        byte[] oldDexDigest = Arrays.copyOfRange(Files.readAllBytes(file), 36, 68);
        FileTime oldMtime = Files.getLastModifiedTime(split);
        Path replacement = root.resolve("replacement.apk");
        apk(replacement, (byte) 11, true);
        Files.setLastModifiedTime(replacement, oldMtime);
        Files.move(replacement, split, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        check(open(directory, VERSION, SCHEMA, base, split).get("extensions") == null,
                "same-mtime APK replacement invalidates");
        try {
            cache.put("old-analysis", MATCH);
            throw new AssertionError("stale results survived APK replacement");
        } catch (IOException expected) {
            // New cache acquisition below can recover.
        }

        cache = open(directory, VERSION, SCHEMA, base, split);
        cache.put("extensions", MATCH);
        byte[] corrupt = Files.readAllBytes(file);
        check(!Arrays.equals(oldDexDigest, Arrays.copyOfRange(corrupt, 36, 68)),
                "the DEX central-directory CRC digest changes with replaced DEX bytes");
        corrupt[corrupt.length - 1] ^= 0x01;
        Files.write(file, corrupt);
        check(open(directory, VERSION, SCHEMA, base, split).get("extensions") == null,
                "bit corruption is a miss");
        Files.write(file, new byte[300 * 1024]);
        check(open(directory, VERSION, SCHEMA, base, split).get("extensions") == null,
                "oversized cache is a bounded miss");
        cache.put("extensions", MATCH);
        check(MATCH.equals(open(directory, VERSION, SCHEMA, base, split).get("extensions")),
                "corruption recovery");

        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String cp = System.getProperty("java.class.path");
        List<Process> workers = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            workers.add(new ProcessBuilder(java, "-cp", cp, PatchCacheChecks.class.getName(),
                    "worker", directory.toString(), "process-" + i, base.toString(), split.toString())
                    .inheritIO().start());
        }
        for (Process worker : workers) check(worker.waitFor() == 0, "worker succeeded");
        cache = open(directory, VERSION, SCHEMA, base, split);
        for (int i = 0; i < workers.size(); i++) {
            check(MATCH.equals(cache.get("process-" + i)), "cross-process merge " + i);
        }
        check(MATCH.equals(cache.get("extensions")), "existing result preserved");
        System.out.println("PatchCache: reuse, validation keys, corruption, and process races passed");
    }
}
