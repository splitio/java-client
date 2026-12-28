package io.split.client;

import java.io.IOException;
import java.nio.file.FileStore;

/** Checks that a download and its estimated built generation fit while preserving free disk space. */
final class DiskSpaceGuard {
    private DiskSpaceGuard() { }

    static void ensureAvailable(FileStore store, long downloadBytes, long estimatedBuiltBytes,
                                long minFreeDiskBytes) throws IOException {
        if (downloadBytes < 0 || estimatedBuiltBytes < 0 || minFreeDiskBytes < 0) {
            throw new IllegalArgumentException("Disk-space inputs must not be negative");
        }
        long required = saturatedAdd(saturatedAdd(downloadBytes, estimatedBuiltBytes), minFreeDiskBytes);
        if (store.getUsableSpace() < required) {
            throw new IOException("ENOSPC");
        }
    }

    private static long saturatedAdd(long left, long right) {
        long sum = left + right;
        return sum < 0 ? Long.MAX_VALUE : sum;
    }
}
