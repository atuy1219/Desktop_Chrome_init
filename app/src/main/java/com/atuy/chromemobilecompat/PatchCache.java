package com.atuy.chromemobilecompat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Positive-only cache for verified fingerprint results. Callers must still validate all
 * returned members against the actual class loader and fingerprint role before installing.
 *
 * Android installs APKs at immutable package-manager paths. The hot path stats every APK
 * but does not open it: package version, schema, path, size, mtime and inode identify that
 * installation. On first write, central-directory DEX checksums are hashed together;
 * subsequent discoveries for the same installation reuse that digest.
 */
final class PatchCache {
    private static final int FORMAT = 0x50434331; // PCC1
    private static final int DIGEST_BYTES = 32;
    private static final int MAX_FILE_BYTES = 256 * 1024;
    private static final int MAX_PATCHES = 128;
    private static final int MAX_ROLES = 128;
    private static final int MAX_STRING = 4096;
    private static final int MAX_APKS = 256;
    private static final int MAX_DEX_FILES_PER_APK = 256;
    private static final Object WRITE_MONITOR = new Object();

    private final Path directory;
    private final Path file;
    private final Path lock;
    private final long version;
    private final int schema;
    private final List<String> paths;
    private final byte[] stamp;
    private volatile State state;

    private PatchCache(Path directory, long version, int schema, List<String> paths)
            throws IOException {
        this.directory = directory;
        this.file = directory.resolve("fingerprints.v1");
        this.lock = directory.resolve("fingerprints.lock");
        this.version = version;
        this.schema = schema;
        this.paths = paths;
        this.stamp = stamp();
        this.state = read();
    }

    static PatchCache open(File directory, long version, int schema, List<String> paths)
            throws IOException {
        if (directory == null || paths == null || paths.isEmpty() || paths.size() > MAX_APKS) {
            throw new IOException("Invalid fingerprint cache inputs");
        }
        TreeSet<String> sorted = new TreeSet<>();
        for (String path : paths) {
            checkString(path);
            sorted.add(new File(path).getAbsolutePath());
        }
        return new PatchCache(directory.toPath(), version, schema, new ArrayList<>(sorted));
    }

    Map<String, String> get(String id) {
        State current = state;
        return current == null ? null : current.patches.get(id);
    }

    void put(String id, Map<String, String> values) throws IOException {
        checkString(id);
        if (values == null || values.isEmpty() || values.size() > MAX_ROLES) {
            throw new IOException("Only successful, nonempty fingerprints may be persisted");
        }
        TreeMap<String, String> copy = new TreeMap<>();
        for (Map.Entry<String, String> pair : values.entrySet()) {
            checkString(pair.getKey());
            checkString(pair.getValue());
            copy.put(pair.getKey(), pair.getValue());
        }
        update(id, Collections.unmodifiableMap(copy));
    }

    void invalidate(String id) throws IOException {
        checkString(id);
        update(id, null);
    }

    private void update(String id, Map<String, String> values) throws IOException {
        if (values == null && !Files.isDirectory(directory)) return;
        synchronized (WRITE_MONITOR) {
            Files.createDirectories(directory);
            try (FileChannel channel = FileChannel.open(lock, StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE); FileLock unused = channel.lock()) {
                if (!Arrays.equals(stamp, stamp())) {
                    state = null;
                    throw new IOException("APK set changed during fingerprint resolution");
                }
                State previous = read();
                if (values == null && (previous == null || !previous.patches.containsKey(id))) {
                    state = previous;
                    return;
                }
                Map<String, Map<String, String>> patches = new TreeMap<>();
                if (previous != null) patches.putAll(previous.patches);
                if (values == null) patches.remove(id);
                else patches.put(id, values);
                if (patches.size() > MAX_PATCHES) throw new IOException("Too many fingerprints");
                byte[] dexManifest = previous == null ? dexManifest() : previous.dexManifest;
                // Reject acquisitions that straddle an update, including while opening ZIPs.
                if (!Arrays.equals(stamp, stamp())) {
                    state = null;
                    throw new IOException("APK set changed while building fingerprint cache");
                }
                State next = new State(dexManifest, patches);
                write(next);
                state = next;
            }
        }
    }

    private byte[] stamp() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream data = new DataOutputStream(bytes)) {
            data.writeLong(version);
            data.writeInt(schema);
            data.writeInt(paths.size());
            for (String path : paths) {
                Path apk = new File(path).toPath();
                data.writeUTF(path);
                // Request ctime and the basic identity with one stat where the Unix view
                // is available. ctime detects in-place edits with restored mtime.
                Map<String, Object> unix = null;
                if (apk.getFileSystem().supportedFileAttributeViews().contains("unix")) {
                    try {
                        unix = Files.readAttributes(apk,
                                "unix:isRegularFile,size,lastModifiedTime,fileKey,ctime");
                    } catch (UnsupportedOperationException | IllegalArgumentException ignored) {
                        // Android NIO implementations need not expose all Unix attributes.
                    }
                }
                if (unix != null) {
                    if (!Boolean.TRUE.equals(unix.get("isRegularFile"))) {
                        throw new IOException("Not an APK file");
                    }
                    data.writeLong((Long) unix.get("size"));
                    data.writeUTF(((FileTime) unix.get("lastModifiedTime")).toString());
                    data.writeUTF(String.valueOf(unix.get("fileKey")));
                    data.writeUTF(String.valueOf(unix.get("ctime")));
                } else {
                    BasicFileAttributes attr = Files.readAttributes(apk, BasicFileAttributes.class);
                    if (!attr.isRegularFile()) throw new IOException("Not an APK file");
                    data.writeLong(attr.size());
                    data.writeUTF(attr.lastModifiedTime().toString());
                    data.writeUTF(String.valueOf(attr.fileKey()));
                    data.writeUTF("");
                }
            }
        }
        return sha256(bytes.toByteArray());
    }

    private byte[] dexManifest() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        boolean hasDex = false;
        try (DataOutputStream data = new DataOutputStream(bytes)) {
            data.writeInt(paths.size());
            for (String path : paths) {
                data.writeUTF(path);
                TreeMap<String, ZipEntry> dex = new TreeMap<>();
                try (ZipFile apk = new ZipFile(path)) {
                    Enumeration<? extends ZipEntry> entries = apk.entries();
                    while (entries.hasMoreElements()) {
                        ZipEntry entry = entries.nextElement();
                        if (entry.isDirectory() || !isDexEntry(entry.getName())) continue;
                        if (dex.put(entry.getName(), entry) != null
                                || dex.size() > MAX_DEX_FILES_PER_APK) {
                            throw new IOException("Unexpected DEX inventory");
                        }
                    }
                    data.writeInt(dex.size());
                    for (ZipEntry entry : dex.values()) {
                        if (entry.getCrc() < 0 || entry.getSize() < 0) {
                            throw new IOException("Missing DEX ZIP checksum or size");
                        }
                        data.writeUTF(entry.getName());
                        data.writeLong(entry.getCrc());
                        data.writeLong(entry.getSize());
                        hasDex = true;
                    }
                }
            }
        }
        if (!hasDex) throw new IOException("No DEX in APK set");
        return sha256(bytes.toByteArray());
    }

    private static boolean isDexEntry(String name) {
        if (!name.startsWith("classes") || !name.endsWith(".dex")) return false;
        for (int i = "classes".length(); i < name.length() - ".dex".length(); i++) {
            if (name.charAt(i) < '0' || name.charAt(i) > '9') return false;
        }
        return true;
    }

    private State read() {
        // The open descriptor stays on the same inode if another process renames the file.
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = channel.size();
            if (size > MAX_FILE_BYTES || size < 4 + 3 * DIGEST_BYTES + 4) return null;
            ByteBuffer buffer = ByteBuffer.allocate((int) size);
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) <= 0) return null;
            }
            byte[] contents = buffer.array();
            byte[] payload = Arrays.copyOf(contents, contents.length - DIGEST_BYTES);
            byte[] checksum = Arrays.copyOfRange(contents, contents.length - DIGEST_BYTES,
                    contents.length);
            if (!MessageDigest.isEqual(checksum, sha256(payload))) return null;
            try (DataInputStream data = new DataInputStream(new ByteArrayInputStream(payload))) {
                if (data.readInt() != FORMAT) return null;
                byte[] savedStamp = new byte[DIGEST_BYTES];
                data.readFully(savedStamp);
                if (!Arrays.equals(stamp, savedStamp)) return null;
                byte[] dexManifest = new byte[DIGEST_BYTES];
                data.readFully(dexManifest);
                int patchCount = data.readInt();
                if (patchCount < 0 || patchCount > MAX_PATCHES) return null;
                Map<String, Map<String, String>> patches = new TreeMap<>();
                for (int i = 0; i < patchCount; i++) {
                    String id = readString(data);
                    int countRoles = data.readInt();
                    if (countRoles < 1 || countRoles > MAX_ROLES) return null;
                    Map<String, String> roles = new TreeMap<>();
                    for (int j = 0; j < countRoles; j++) {
                        if (roles.put(readString(data), readString(data)) != null) return null;
                    }
                    if (patches.put(id, Collections.unmodifiableMap(roles)) != null) return null;
                }
                if (data.read() != -1) return null;
                return new State(dexManifest, patches);
            }
        } catch (IOException ignored) {
            // Missing, malformed and unreadable files are all safe cache misses.
            return null;
        }
    }

    private void write(State next) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream data = new DataOutputStream(bytes)) {
            data.writeInt(FORMAT);
            data.write(stamp);
            data.write(next.dexManifest);
            data.writeInt(next.patches.size());
            for (Map.Entry<String, Map<String, String>> patch : next.patches.entrySet()) {
                data.writeUTF(patch.getKey());
                data.writeInt(patch.getValue().size());
                for (Map.Entry<String, String> role : patch.getValue().entrySet()) {
                    data.writeUTF(role.getKey());
                    data.writeUTF(role.getValue());
                    if (bytes.size() > MAX_FILE_BYTES - DIGEST_BYTES) {
                        throw new IOException("Fingerprint cache exceeds size limit");
                    }
                }
            }
        }
        byte[] payload = bytes.toByteArray();
        Path temporary = Files.createTempFile(directory, "fingerprints-", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                writeFully(channel, payload);
                writeFully(channel, sha256(payload));
                channel.force(true);
            }
            // No non-atomic fallback. A filesystem without atomic replacement can cold scan.
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void writeFully(FileChannel channel, byte[] bytes) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        while (buffer.hasRemaining()) channel.write(buffer);
    }

    private static void checkString(String value) throws IOException {
        if (value == null || value.isEmpty() || value.length() > MAX_STRING) {
            throw new IOException("Invalid fingerprint cache string");
        }
    }

    private static String readString(DataInputStream data) throws IOException {
        String value = data.readUTF();
        checkString(value);
        return value;
    }

    private static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException failure) {
            throw new AssertionError(failure);
        }
    }

    private static final class State {
        final byte[] dexManifest;
        final Map<String, Map<String, String>> patches;

        State(byte[] dexManifest, Map<String, Map<String, String>> patches) {
            this.dexManifest = dexManifest;
            this.patches = Collections.unmodifiableMap(patches);
        }
    }
}
