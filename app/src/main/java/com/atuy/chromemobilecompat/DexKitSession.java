package com.atuy.chromemobilecompat;

import org.luckypray.dexkit.DexKitBridge;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** One index for the entire APK set, shared by the cache misses in an install pass. */
final class DexKitSession implements AutoCloseable {
    private static final long MAX_DEX_BYTES = 256L * 1024 * 1024;
    private final List<String> paths;
    private DexKitBridge bridge;

    DexKitSession(List<String> paths) {
        this.paths = new ArrayList<>(paths);
    }

    DexKitBridge bridge() throws IOException {
        if (bridge != null) return bridge;
        ArrayList<byte[]> dex = new ArrayList<>();
        long size = 0;
        for (String path : paths) {
            try (ZipFile zip = new ZipFile(path)) {
                var entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    if (!entry.getName().matches("classes(?:[2-9]|[1-9][0-9]+)?\\.dex")) continue;
                    long count = entry.getSize();
                    if (count <= 0 || count > MAX_DEX_BYTES - size) {
                        throw new IOException("DEX set exceeds safe size limit");
                    }
                    byte[] data = new byte[(int) count];
                    int read = 0;
                    try (InputStream input = zip.getInputStream(entry)) {
                        while (read < data.length) {
                            int n = input.read(data, read, data.length - read);
                            if (n <= 0) throw new IOException("Truncated DEX");
                            read += n;
                        }
                        if (input.read() != -1) throw new IOException("Incorrect DEX length");
                    }
                    size += count;
                    dex.add(data);
                }
            }
        }
        if (dex.isEmpty()) throw new IOException("No classes.dex in APK set");
        bridge = DexKitBridge.create(dex.toArray(new byte[0][]));
        return bridge;
    }

    @Override public void close() {
        if (bridge != null) {
            bridge.close();
            bridge = null;
        }
    }
}
