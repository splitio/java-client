package io.split.client;

import io.split.client.utils.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Owns the local large-segment storage directory and its cross-process lock. */
final class LocalLargeSegmentStorageRoot implements AutoCloseable {
    private static final String LAYOUT = "layout.json";
    private static final String LOCK = "LOCK";
    private static final String STATE = "state.json";
    private static final String SEGMENTS = "segments";
    private static final String TEMPORARY = "tmp";
    private static final int MAX_STATE_SEGMENTS = 10000;
    private static final Logger LOG = LoggerFactory.getLogger(LocalLargeSegmentStorageRoot.class);

    private final Path _root;
    private final boolean _enabled;
    private final FileChannel _lockChannel;
    private final FileLock _lock;

    private LocalLargeSegmentStorageRoot(Path root, boolean enabled, FileChannel lockChannel, FileLock lock) {
        _root = root;
        _enabled = enabled;
        _lockChannel = lockChannel;
        _lock = lock;
    }

    /** Opens a storage root using the detected backing filesystem. */
    static LocalLargeSegmentStorageRoot open(Path root) {
        if (root == null) {
            return new LocalLargeSegmentStorageRoot(null, false, null, null);
        }
        try {
            Path existing = root.toAbsolutePath();
            while (existing != null && !Files.exists(existing)) {
                existing = existing.getParent();
            }
            return open(root, existing == null ? null : Files.getFileStore(existing).type());
        } catch (IOException | RuntimeException e) {
            return disabled(root, "unable to inspect the backing filesystem", e);
        }
    }

    static LocalLargeSegmentStorageRoot open(Path root, String fileSystemType) {
        if (root == null) {
            return new LocalLargeSegmentStorageRoot(null, false, null, null);
        }
        if (!isSupportedFilesystem(fileSystemType)) {
            return disabled(root, "unsupported filesystem type " + fileSystemType, null);
        }
        try {
            Path absolute = root.toAbsolutePath();
            if (Files.exists(absolute) && !Files.isDirectory(absolute)) {
                return disabled(root, "the storage path is not a directory", null);
            }
            if (Files.isDirectory(absolute) && hasForeignContent(absolute)) {
                return disabled(root, "the storage directory contains unrelated content", null);
            }
            Files.createDirectories(absolute);
            Path lockPath = absolute.resolve(LOCK);
            FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            try {
                FileLock lock = channel.tryLock();
                if (lock == null) {
                    closeAfterFailedAcquisition(channel);
                    return disabled(root, "LOCK is held by another process", null);
                }
                return new LocalLargeSegmentStorageRoot(root, true, channel, lock);
            } catch (IOException | RuntimeException e) {
                closeAfterFailedAcquisition(channel);
                return disabled(root, "unable to acquire LOCK", e);
            }
        } catch (IOException | RuntimeException e) {
            return disabled(root, "unable to open the storage root", e);
        }
    }

    private static LocalLargeSegmentStorageRoot disabled(Path root, String reason, Exception failure) {
        if (failure == null) {
            LOG.error("Large-segment local storage is disabled: {}", reason);
        } else {
            LOG.error("Large-segment local storage is disabled: " + reason, failure);
        }
        return new LocalLargeSegmentStorageRoot(root, false, null, null);
    }

    private static void closeAfterFailedAcquisition(FileChannel channel) {
        try {
            channel.close();
        } catch (IOException | RuntimeException e) {
            LOG.warn("Unable to close the large-segment lock channel after a failed acquisition", e);
        }
    }

    static boolean isSupportedFilesystem(String type) {
        if (type == null) {
            return false;
        }
        String normalized = type.toLowerCase(java.util.Locale.ROOT);
        return normalized.equals("ext2") || normalized.equals("ext3") || normalized.equals("ext4")
                || normalized.equals("xfs") || normalized.equals("btrfs") || normalized.equals("zfs")
                || normalized.equals("tmpfs") || normalized.equals("ramfs") || normalized.equals("overlay")
                || normalized.equals("rootfs") || normalized.equals("ntfs") || normalized.equals("vfat")
                || normalized.equals("exfat") || normalized.equals("apfs") || normalized.equals("hfs+")
                || normalized.equals("ufs");
    }

    private static boolean hasForeignContent(Path root) throws IOException {
        boolean hasLayout = Files.exists(root.resolve(LAYOUT));
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(root)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (LAYOUT.equals(name) || LOCK.equals(name)) {
                    continue;
                }
                if ((hasLayout && (STATE.equals(name) || (STATE + ".tmp").equals(name)
                        || (LAYOUT + ".tmp").equals(name) || SEGMENTS.equals(name) || TEMPORARY.equals(name)))
                        || (!hasLayout && (LAYOUT + ".tmp").equals(name))) {
                    continue;
                }
                return true;
            }
        }
        return false;
    }

    /** Returns whether this factory acquired the storage root. */
    boolean isEnabled() {
        return _enabled;
    }

    Path path() {
        return _root;
    }

    boolean initializeAfterAuth(String envId, String createdBy, Clock clock) {
        if (!_enabled || envId == null) {
            return false;
        }
        try {
            Path layoutPath = _root.resolve(LAYOUT);
            boolean layoutExists = Files.exists(layoutPath);
            Layout existing = readLayout(layoutPath);
            if (existing != null && existing.layoutVersion == 1 && envId.equals(existing.envId)) {
                return true;
            }
            if (layoutExists || existing != null) {
                resetStorage();
            }
            Layout layout = new Layout(1, envId, createdBy, Instant.now(clock).toString());
            writeJsonAtomic(layoutPath, layout);
            return true;
        } catch (IOException | RuntimeException e) {
            LOG.warn("Unable to initialize the large-segment storage layout", e);
            return false;
        }
    }

    private static Layout readLayout(Path path) throws IOException {
        if (!Files.exists(path)) {
            return null;
        }
        try {
            return Json.fromJson(new String(Files.readAllBytes(path), StandardCharsets.UTF_8), Layout.class);
        } catch (IOException | RuntimeException e) {
            LOG.warn("Unable to read the existing large-segment layout; rebuilding it", e);
            return null;
        }
    }

    private void resetStorage() throws IOException {
        wipeSegments();
        wipeTemporary();
        Files.deleteIfExists(_root.resolve(STATE));
        Files.deleteIfExists(_root.resolve(STATE + ".tmp"));
    }

    void writeState(State state, Clock clock) throws IOException {
        if (!_enabled) {
            return;
        }
        if (state.segments == null || state.segments.size() > MAX_STATE_SEGMENTS) {
            throw new IOException("state.json exceeds the segment limit");
        }
        state.updatedAt = Instant.now(clock).toString();
        writeJsonAtomic(_root.resolve(STATE), state);
    }

    State readState(Clock clock) throws IOException {
        if (!_enabled) {
            return new State(0, Instant.now(clock).toString(), Collections.emptyMap());
        }
        Path statePath = _root.resolve(STATE);
        if (!Files.exists(statePath)) {
            return new State(0, Instant.now(clock).toString(), Collections.emptyMap());
        }
        try {
            byte[] content = Files.readAllBytes(statePath);
            State state = Json.fromJson(new String(content, StandardCharsets.UTF_8), State.class);
            if (state == null || state.segments == null || state.segments.size() > MAX_STATE_SEGMENTS) {
                throw new IOException("Invalid state.json");
            }
            return state;
        } catch (IOException | RuntimeException e) {
            try {
                wipeSegments();
            } catch (IOException wipeFailure) {
                e.addSuppressed(wipeFailure);
            }
            LOG.warn("Resetting large-segment storage after a state read failure", e);
            return new State(0, Instant.now(clock).toString(), Collections.emptyMap());
        }
    }

    private void wipeSegments() throws IOException {
        Path segments = _root.resolve(SEGMENTS);
        if (Files.exists(segments)) {
            List<Path> paths = new ArrayList<>();
            try (java.util.stream.Stream<Path> stream = Files.walk(segments)) {
                stream.sorted(Comparator.reverseOrder()).forEach(paths::add);
            }
            for (Path path : paths) {
                Files.deleteIfExists(path);
            }
        }
    }

    private void wipeTemporary() throws IOException {
        Path temporary = _root.resolve(TEMPORARY);
        if (Files.exists(temporary)) {
            List<Path> paths = new ArrayList<>();
            try (java.util.stream.Stream<Path> stream = Files.walk(temporary)) {
                stream.sorted(Comparator.reverseOrder()).forEach(paths::add);
            }
            for (Path path : paths) {
                Files.deleteIfExists(path);
            }
        }
    }

    private static void writeJsonAtomic(Path target, Object value) throws IOException {
        Files.createDirectories(target.getParent());
        Path tmp = target.resolveSibling(target.getFileName().toString() + ".tmp");
        byte[] content = Json.toJson(value).getBytes(StandardCharsets.UTF_8);
        try (FileChannel channel = FileChannel.open(tmp, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            ByteBuffer buffer = ByteBuffer.wrap(content);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(true);
        }
        boolean moved = false;
        try {
            replaceWithRetry(tmp, target);
            moved = true;
            try {
                forceDirectory(target.getParent());
            } catch (IOException | UnsupportedOperationException ignored) {
                // Some platforms do not support opening a directory for fsync.
            }
        } finally {
            if (!moved) {
                Files.deleteIfExists(tmp);
            }
        }
    }

    static void moveWithRetry(Path source, Path target) throws IOException {
        moveWithRetry(source, target, false);
    }

    private static void replaceWithRetry(Path source, Path target) throws IOException {
        moveWithRetry(source, target, true);
    }

    private static void moveWithRetry(Path source, Path target, boolean replace) throws IOException {
        StandardCopyOption[] options = replace
                ? new StandardCopyOption[] {StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE}
                : new StandardCopyOption[] {StandardCopyOption.ATOMIC_MOVE};
        for (int attempt = 0; attempt < 5; attempt++) {
            try {
                Files.move(source, target, options);
                return;
            } catch (java.nio.file.AccessDeniedException e) {
                if (attempt == 4) {
                    throw e;
                }
                sleep(50);
            }
        }
    }

    static void forceDirectory(Path directory) throws IOException {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    static void sleep(long millis) throws IOException {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }

    /** Releases the lock and its channel without deleting LOCK. */
    @Override
    public void close() {
        if (_lock != null) {
            try {
                _lock.release();
            } catch (IOException | RuntimeException e) {
                LOG.warn("Unable to release the large-segment storage lock", e);
            }
        }
        if (_lockChannel != null) {
            try {
                _lockChannel.close();
            } catch (IOException | RuntimeException e) {
                LOG.warn("Unable to close the large-segment storage lock channel", e);
            }
        }
    }

    static String segmentDirectoryName(String name) {
        String sanitized = name.replaceAll("[^A-Za-z0-9._-]", "_");
        if (sanitized.length() > 64) {
            sanitized = sanitized.substring(0, 64);
        }
        return sanitized + "-" + sha256(name).substring(0, 12);
    }

    static String generationDirectoryName(long changeNumber, long build) {
        return changeNumber + "-" + build;
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte current : digest) {
                hex.append(String.format("%02x", current & 0xff));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    static final class Layout {
        int layoutVersion;
        String envId;
        String createdBy;
        String createdAt;

        Layout(int layoutVersion, String envId, String createdBy, String createdAt) {
            this.layoutVersion = layoutVersion;
            this.envId = envId;
            this.createdBy = createdBy;
            this.createdAt = createdAt;
        }
    }

    static final class State {
        long seq;
        String updatedAt;
        Map<String, SegmentState> segments;

        State(long seq, String updatedAt, Map<String, SegmentState> segments) {
            this.seq = seq;
            this.updatedAt = updatedAt;
            this.segments = new HashMap<>(segments);
        }
    }

    static final class SegmentState {
        long cn;
        long keys;
        StoreState store;
        String verifiedAt;
        String updatedAt;

        SegmentState(long cn, long keys, StoreState store, String verifiedAt, String updatedAt) {
            this.cn = cn;
            this.keys = keys;
            this.store = store;
            this.verifiedAt = verifiedAt;
            this.updatedAt = updatedAt;
        }
    }

    static final class StoreState {
        String engine;
        String engineVersion;
        long build;

        StoreState(String engine, String engineVersion, long build) {
            this.engine = engine;
            this.engineVersion = engineVersion;
            this.build = build;
        }
    }
}
