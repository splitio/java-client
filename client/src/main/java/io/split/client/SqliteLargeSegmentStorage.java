package io.split.client;

import io.split.auth.Grant;
import io.split.client.dtos.LargeSegmentDefinitionV2;
import io.split.client.largesegments.LargeSegmentContentClient;
import io.split.client.largesegments.SqliteArtifactStorage;
import io.split.client.utils.SplitExecutorFactory;
import io.split.auth.TokenSource;
import io.split.storages.LargeSegmentConsumerStorage;
import io.split.storages.LargeSegmentProducerStorage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

final class SqliteLargeSegmentStorage implements LargeSegmentConsumerStorage, LargeSegmentProducerStorage,
        SqliteArtifactStorage, AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(SqliteLargeSegmentStorage.class);
    private static final String ENGINE = "sqlite";
    /** SQLite JDBC driver version, persisted separately from the database schema version. */
    private static final String ENGINE_VERSION = sqliteDriverVersion();
    private static final int APPLICATION_ID = 0x464D4531;
    /** Database schema version. */
    private static final int USER_VERSION = 1;
    private static final int PAGE_SIZE = 4096;
    private static final int MAX_KEY_BYTES = 250;
    private static final int MAX_SEGMENTS = 10_000;
    private static final int READER_POOL_SIZE = 2;
    private static final long VERIFICATION_IDLE_WAIT_MS = 1_000;
    private static final byte[] SQLITE_HEADER = "SQLite format 3\0".getBytes(StandardCharsets.ISO_8859_1);

    private final Supplier<LocalLargeSegmentStorageRoot> _rootSupplier;
    private final TokenSource _tokens;
    private final Clock _clock;
    private final LargeSegmentsConfig.Verification _verification;
    private final int _fullCheckInterval;
    private final long _fullCheckIntervalMillis;
    private final boolean _preferSqliteArtifact;
    private final long _minFreeDiskBytes;
    private final WriteHooks _writeHooks;
    private final ThreadFactory _threadFactory;
    private final ConcurrentHashMap<String, AtomicReference<Generation>> _segments = new ConcurrentHashMap<>();
    private final Set<String> _capacityLogSuppressions = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, String> _diskSpaceDiagnostics = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<Boolean>> _freshChecks = new ConcurrentHashMap<>();
    private final List<Generation> _pendingRetirements = new ArrayList<>();
    private final Object _writerLock = new Object();
    private final AtomicLong _buildCounter = new AtomicLong();
    private final AtomicLong _completedBuilds = new AtomicLong();
    private long _stateSeq;
    private volatile boolean _initialized;
    private volatile boolean _closed;
    private volatile boolean _engineMissing;
    private volatile ExecutorService _verificationExecutor;
    private volatile String _lastInitializationDiagnostic;
    private boolean _directoryFsyncUnsupported;
    private LocalLargeSegmentStorageRoot _root;

    SqliteLargeSegmentStorage(Supplier<LocalLargeSegmentStorageRoot> rootSupplier, TokenSource tokens,
                              LargeSegmentsConfig.Verification verification, int fullCheckInterval, boolean preferSqliteArtifact) {
        this(rootSupplier, tokens, Clock.systemUTC(), verification, fullCheckInterval, preferSqliteArtifact);
    }

    SqliteLargeSegmentStorage(Supplier<LocalLargeSegmentStorageRoot> rootSupplier, TokenSource tokens,
                              LargeSegmentsConfig.Verification verification, int fullCheckInterval,
                              boolean preferSqliteArtifact, long minFreeDiskBytes) {
        this(rootSupplier, tokens, Clock.systemUTC(), verification, fullCheckInterval, preferSqliteArtifact,
                minFreeDiskBytes);
    }

    SqliteLargeSegmentStorage(Supplier<LocalLargeSegmentStorageRoot> rootSupplier, TokenSource tokens, Clock clock,
                              LargeSegmentsConfig.Verification verification, int fullCheckInterval,
                              boolean preferSqliteArtifact) {
        this(rootSupplier, tokens, clock, verification, fullCheckInterval, preferSqliteArtifact,
                LargeSegmentsConfig.DEFAULT_MIN_FREE_DISK_BYTES);
    }

    SqliteLargeSegmentStorage(Supplier<LocalLargeSegmentStorageRoot> rootSupplier, TokenSource tokens, Clock clock,
                              LargeSegmentsConfig.Verification verification, int fullCheckInterval,
                              boolean preferSqliteArtifact, long minFreeDiskBytes) {
        this(rootSupplier, tokens, clock, verification, fullCheckInterval,
                LargeSegmentsConfig.DEFAULT_FULL_CHECK_INTERVAL_MILLIS, preferSqliteArtifact, minFreeDiskBytes,
                null, WriteHooks.NONE);
    }

    SqliteLargeSegmentStorage(Supplier<LocalLargeSegmentStorageRoot> rootSupplier, TokenSource tokens, Clock clock,
                              LargeSegmentsConfig.Verification verification, int fullCheckInterval,
                              boolean preferSqliteArtifact, long minFreeDiskBytes, WriteHooks writeHooks) {
        this(rootSupplier, tokens, clock, verification, fullCheckInterval,
                LargeSegmentsConfig.DEFAULT_FULL_CHECK_INTERVAL_MILLIS, preferSqliteArtifact, minFreeDiskBytes,
                null, writeHooks);
    }

    SqliteLargeSegmentStorage(Supplier<LocalLargeSegmentStorageRoot> rootSupplier, TokenSource tokens,
                              LargeSegmentsConfig.Verification verification, int fullCheckInterval,
                              long fullCheckIntervalMillis, boolean preferSqliteArtifact, long minFreeDiskBytes,
                              ThreadFactory threadFactory) {
        this(rootSupplier, tokens, Clock.systemUTC(), verification, fullCheckInterval, fullCheckIntervalMillis,
                preferSqliteArtifact, minFreeDiskBytes, threadFactory, WriteHooks.NONE);
    }

    SqliteLargeSegmentStorage(Supplier<LocalLargeSegmentStorageRoot> rootSupplier, TokenSource tokens, Clock clock,
                              LargeSegmentsConfig.Verification verification, int fullCheckInterval,
                              long fullCheckIntervalMillis, boolean preferSqliteArtifact, long minFreeDiskBytes,
                              ThreadFactory threadFactory, WriteHooks writeHooks) {
        _rootSupplier = rootSupplier;
        _tokens = tokens;
        _clock = clock;
        _verification = verification;
        _fullCheckInterval = fullCheckInterval;
        _fullCheckIntervalMillis = fullCheckIntervalMillis;
        _preferSqliteArtifact = preferSqliteArtifact;
        _minFreeDiskBytes = minFreeDiskBytes;
        _writeHooks = writeHooks;
        _threadFactory = threadFactory;
    }

    @Override
    public LookupResult contains(String name, String key) {
        if (name == null) {
            return new LookupResult(State.NOT_READY, -1, false);
        }
        if (!ensureInitialized()) {
            return new LookupResult(State.NOT_READY, -1, false);
        }
        while (true) {
            AtomicReference<Generation> slot = _segments.get(name);
            Generation generation = slot == null ? null : slot.get();
            if (generation == null) {
                return new LookupResult(State.NOT_READY, -1, false);
            }
            if (generation._state != State.VALID) {
                return new LookupResult(generation._state, generation._cn, false);
            }
            try {
                ReadPool pool = generation.beginRead();
                if (pool == null) {
                    continue;
                }
                try {
                    return new LookupResult(State.VALID, generation._cn, key != null && pool.contains(key));
                } finally {
                    deleteRecursively(generation.endRead());
                }
            } catch (SQLException | RuntimeException e) {
                LOG.warn("Large segment {} SQLite lookup failed", name, e);
                if (markCorrupt(name, generation)) {
                    return new LookupResult(State.CORRUPT, generation._cn, false);
                }
            }
        }
    }

    @Override
    public long changeNumber(String name) {
        if (name == null) {
            return -1;
        }
        AtomicReference<Generation> slot = _segments.get(name);
        Generation generation = slot == null ? null : slot.get();
        return generation == null || (generation._state != State.VALID && generation._state != State.EMPTY)
                ? -1 : generation._cn;
    }

    @Override
    public Set<String> segmentNames() {
        Set<String> names = new HashSet<>();
        for (Map.Entry<String, AtomicReference<Generation>> entry : _segments.entrySet()) {
            if (entry.getValue().get() != null) {
                names.add(entry.getKey());
            }
        }
        return Collections.unmodifiableSet(names);
    }

    /** Returns the number of valid SQLite large-segment stores. */
    @Override
    public long getSegmentCount() {
        long count = 0;
        for (AtomicReference<Generation> slot : _segments.values()) {
            Generation generation = slot.get();
            if (generation != null && (generation._state == State.VALID || generation._state == State.EMPTY)) {
                count++;
            }
        }
        return count;
    }

    /** Returns the aggregate key count across valid SQLite large-segment stores. */
    @Override
    public long getKeyCount() {
        long count = 0;
        for (AtomicReference<Generation> slot : _segments.values()) {
            Generation generation = slot.get();
            if (generation != null && generation._state == State.VALID) {
                count += generation._keyCount;
            }
        }
        return count;
    }

    @Override
    public List<Integer> acceptedFormats() {
        return Arrays.asList(1, 3);
    }

    @Override
    public boolean canAdmit(String name, long k) {
        return canAdmit(commitToken(name), name, k);
    }

    @Override
    public CommitToken commitToken(String name) {
        if (name == null || !ensureInitialized()) {
            return null;
        }
        AtomicReference<Generation> slot = slot(name);
        if (slot == null) {
            return null;
        }
        return new SqliteCommitToken(name, slot, slot.get());
    }

    @Override
    public boolean canAdmit(CommitToken token, String name, long k) {
        return name != null && k >= 0 && commitStart(token) != null && !_closed;
    }

    @Override
    public ApplyResult applySnapshot(String name, long expectedStartCn, long targetCn, long k, InputStream stream) {
        return applySnapshot(commitToken(name), name, expectedStartCn, targetCn, k, stream);
    }

    @Override
    public ApplyResult applySnapshot(CommitToken token, String name, long expectedStartCn, long targetCn, long k,
                                     InputStream stream) {
        if (name == null) {
            closeQuietly(null, stream);
            return new Invalid(SNAPSHOT_INVALID);
        }
        if (k < 0 || k > Integer.MAX_VALUE) {
            closeQuietly(name, stream);
            return new Invalid(SNAPSHOT_INVALID);
        }
        BuildStart start = commitStart(token);
        if (start == null || !canCommit(name, start, expectedStartCn)) {
            closeQuietly(name, stream);
            return new StaleCommit();
        }
        Path directory = null;
        try {
            directory = nextGenerationDirectory(name, targetCn);
            try (InputStream input = stream) {
                buildSnapshot(directory, input, k);
            }
            return commit(start, expectedStartCn, directory, targetCn, (int) k);
        } catch (InvalidContentException e) {
            deleteRecursively(directory);
            return new Invalid(e.reason() == null ? SNAPSHOT_INVALID : e.reason());
        } catch (IOException | SQLException | RuntimeException e) {
            deleteRecursively(directory);
            return new Error(STREAM_ERROR, e);
        }
    }

    @Override
    public ApplyResult adoptFile(CommitToken token, String name, long expectedStartCn, long targetCn, long k,
                              InputStream stream) {
        if (name == null) {
            closeQuietly(null, stream);
            return new Invalid("sqlite_artifact_invalid");
        }
        if (k < 0 || k > Integer.MAX_VALUE) {
            closeQuietly(name, stream);
            return new Invalid("sqlite_artifact_invalid");
        }
        BuildStart start = commitStart(token);
        if (start == null || !canCommit(name, start, expectedStartCn)) {
            closeQuietly(name, stream);
            return new StaleCommit();
        }
        Path directory = null;
        Path file;
        try {
            directory = nextGenerationDirectory(name, targetCn);
            file = directory.resolve("keys.sqlite");
            try (InputStream input = stream) {
                Files.createDirectories(directory);
                Files.copy(input, file, StandardCopyOption.REPLACE_EXISTING);
                String error = validateArtifact(file, (int) k);
                if (error != null) {
                    deleteRecursively(directory);
                    return new Invalid(error);
                }
            }
            return commit(start, expectedStartCn, directory, targetCn, (int) k);
        } catch (IOException | SQLException | RuntimeException e) {
            deleteRecursively(directory);
            return new Error(STREAM_ERROR, e);
        }
    }

    @Override
    public ApplyResult applyDeltaChain(String name, long expectedStartCn, long targetCn, List<DeltaHop> orderedHops) {
        return applyDeltaChain(commitToken(name), name, expectedStartCn, targetCn, orderedHops);
    }

    @Override
    public ApplyResult applyDeltaChain(CommitToken token, String name, long expectedStartCn, long targetCn,
                                       List<DeltaHop> orderedHops) {
        Path directory = null;
        try (DeltaHopStreams ignored = new DeltaHopStreams(name, orderedHops)) {
            if (name == null) {
                return new Invalid(DELTA_INVALID);
            }
            BuildStart start = commitStart(token);
            if (start == null || start._generation == null || start._generation._state != State.VALID
                    || start._generation._path == null) {
                return new Invalid(DELTA_INVALID);
            }
            if (!canCommit(name, start, expectedStartCn)) {
                return new StaleCommit();
            }
            directory = nextGenerationDirectory(name, targetCn);
            Path file = directory.resolve("keys.sqlite");
            Files.createDirectories(directory);
            Files.copy(start._generation._path, file, StandardCopyOption.REPLACE_EXISTING);
            int keys = applyDelta(file, orderedHops, expectedStartCn);
            String error = validateArtifact(file, keys);
            if (error != null) {
                deleteRecursively(directory);
                return new Invalid(error);
            }
            return commit(start, expectedStartCn, directory, targetCn, keys);
        } catch (InvalidContentException e) {
            deleteRecursively(directory);
            return new Invalid(e.reason() == null ? DELTA_INVALID : e.reason());
        } catch (IOException | SQLException | RuntimeException e) {
            deleteRecursively(directory);
            return new Error(STREAM_ERROR, e);
        }
    }

    @Override
    public ApplyResult setEmpty(String name, long expectedStartCn, long cn) {
        return setEmpty(commitToken(name), name, expectedStartCn, cn);
    }

    @Override
    public ApplyResult setEmpty(CommitToken token, String name, long expectedStartCn, long cn) {
        if (name == null) {
            return new StaleCommit();
        }
        BuildStart start = commitStart(token);
        if (start == null) {
            return new StaleCommit();
        }
        synchronized (_writerLock) {
            if (!canCommit(name, start, expectedStartCn)) {
                return new StaleCommit();
            }
            Generation previous = start._generation;
            Generation next = Generation.empty(cn);
            if (!persistState(name, next)) {
                return new Error("state_error", null);
            }
            start._slot.set(next);
            retire(previous);
            retirePending();
            return new Committed(cn, 0);
        }
    }

    @Override
    public void remove(String name) {
        if (name == null) {
            return;
        }
        synchronized (_writerLock) {
            AtomicReference<Generation> removed = _segments.get(name);
            if (removed != null) {
                if (!persistState(name, null)) {
                    return;
                }
                _segments.remove(name, removed);
                _diskSpaceDiagnostics.remove(name);
                retire(removed.get());
                retirePending();
                if (_segments.size() < MAX_SEGMENTS) {
                    _capacityLogSuppressions.clear();
                }
            }
        }
    }

    @Override
    public void markCorrupt(String name) {
        if (name != null) {
            markCorrupt(name, null);
        }
    }

    private boolean markCorrupt(String name, Generation expected) {
        AtomicReference<Generation> slot = _segments.get(name);
        synchronized (_writerLock) {
            if (slot == null) {
                return false;
            }
            Generation previous = slot.get();
            if (expected != null && previous != expected) {
                return false;
            }
            long cn = previous == null ? -1 : previous._cn;
            if (previous != null && previous._state == State.CORRUPT) {
                if (!_pendingRetirements.isEmpty() && persistState()) {
                    retirePending();
                }
                return true;
            }
            Generation corrupt = new Generation(State.CORRUPT, cn, null, 0, previous == null ? 0 : previous._build,
                    previous == null ? ENGINE_VERSION : previous._engineVersion);
            if (persistState(name, null)) {
                slot.set(corrupt);
                retire(previous);
                retirePending();
            } else {
                slot.set(corrupt);
                _pendingRetirements.add(previous);
            }
            return true;
        }
    }

    String version() {
        return ENGINE_VERSION;
    }

    @Override
    public boolean ensureFresh(String name) {
        if (name == null || !ensureInitialized()) {
            return false;
        }
        if (_verification == LargeSegmentsConfig.Verification.QUICK) {
            return true;
        }
        AtomicReference<Generation> slot = _segments.get(name);
        Generation generation = slot == null ? null : slot.get();
        if (generation == null || (generation._state != State.VALID && generation._state != State.EMPTY)) {
            return false;
        }
        if (isFresh(generation)) {
            return true;
        }
        CompletableFuture<Boolean> check = new CompletableFuture<>();
        CompletableFuture<Boolean> existing = _freshChecks.computeIfAbsent(name, ignored -> check);
        if (existing != check) {
            try {
                return existing.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            } catch (ExecutionException e) {
                return false;
            }
        }
        boolean result = false;
        try {
            result = verifyFresh(name, slot, generation);
            return result;
        } finally {
            check.complete(result);
            _freshChecks.remove(name, check);
        }
    }

    private boolean isFresh(Generation generation) {
        if (generation._state == State.EMPTY) {
            return true;
        }
        long verifiedAt = generation._verifiedAt;
        long now = _clock.millis();
        return verifiedAt > 0 && now >= verifiedAt && now - verifiedAt < _fullCheckIntervalMillis;
    }

    private boolean verifyFresh(String name, AtomicReference<Generation> slot, Generation generation) {
        if (_closed || _segments.get(name) != slot || slot.get() != generation) {
            return false;
        }
        if (isFresh(generation)) {
            return true;
        }
        String error = null;
        Throwable failure = null;
        try {
            error = validateArtifact(generation._path, generation._keyCount, true);
        } catch (IOException | SQLException | RuntimeException e) {
            error = e.getClass().getSimpleName();
            failure = e;
        }
        synchronized (_writerLock) {
            if (_closed || _segments.get(name) != slot || slot.get() != generation) {
                return false;
            }
            if (error == null) {
                generation._verifiedAt = _clock.millis();
                return true;
            }
            if (failure != null) {
                LOG.warn("Large segment {} full verification failed", name, failure);
            } else {
                LOG.warn("Large segment {} full verification failed ({})", name, error);
            }
            markCorrupt(name, generation);
            return false;
        }
    }

    private void startBackgroundVerification() {
        if (_verification != LargeSegmentsConfig.Verification.FULL) {
            return;
        }
        _verificationExecutor = SplitExecutorFactory.buildExecutorService(_threadFactory,
                "split-large-segment-sqlite-verifier");
        _verificationExecutor.execute(this::verificationLoop);
    }

    private void verificationLoop() {
        while (!_closed) {
            try {
                if (!verifyNextSegment()) {
                    awaitVerificationWork();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                LOG.warn("Large segment background verification failed", e);
                try {
                    awaitVerificationWork();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void awaitVerificationWork() throws InterruptedException {
        synchronized (_writerLock) {
            if (!_closed) {
                _writerLock.wait(VERIFICATION_IDLE_WAIT_MS);
            }
        }
    }

    boolean verifyNextSegment() {
        if (_closed || _verification != LargeSegmentsConfig.Verification.FULL) {
            return false;
        }
        for (Map.Entry<String, AtomicReference<Generation>> entry : _segments.entrySet()) {
            Generation generation = entry.getValue().get();
            if (generation != null && generation._state == State.VALID && !isFresh(generation)) {
                try {
                    ensureFresh(entry.getKey());
                } catch (RuntimeException e) {
                    LOG.warn("Large segment {} background verification failed", entry.getKey(), e);
                    return false;
                }
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean preferSqliteArtifact() {
        return _preferSqliteArtifact;
    }

    @Override
    public boolean isCapacityExceeded(CommitToken token, String name) {
        return token == null && name != null && _initialized && !_closed
                && _segments.size() >= MAX_SEGMENTS && !_segments.containsKey(name);
    }

    @Override
    public boolean hasDiskSpace(String name, LargeSegmentDefinitionV2.File file) {
        if (name == null) {
            return false;
        }
        AtomicReference<Generation> slot = null;
        try {
            if (!ensureInitialized()) {
                return false;
            }
            slot = _segments.get(name);
            long downloadBytes = estimatedDownloadBytes(file);
            long estimatedBuiltBytes = downloadBytes;
            if (file.format == 2) {
                slot = _segments.get(name);
                Generation current = slot == null ? null : slot.get();
                if (current != null && current._path != null) {
                    estimatedBuiltBytes += Files.size(current._path);
                }
            }
            DiskSpaceGuard.ensureAvailable(Files.getFileStore(_root.path()), downloadBytes,
                    estimatedBuiltBytes, _minFreeDiskBytes);
            clearDiskSpaceDiagnostic(name, slot);
            return true;
        } catch (IOException | RuntimeException e) {
            diskSpaceRejected(name, slot, e);
            return false;
        }
    }

    private void clearDiskSpaceDiagnostic(String name, AtomicReference<Generation> slot) {
        synchronized (_writerLock) {
            if (slot != null && _segments.get(name) == slot) {
                _diskSpaceDiagnostics.remove(name);
            }
        }
    }

    private void diskSpaceRejected(String name, AtomicReference<Generation> slot, Throwable error) {
        if (name == null || slot == null) {
            return;
        }
        String cause = error.getClass().getSimpleName();
        synchronized (_writerLock) {
            if (_segments.get(name) != slot) {
                return;
            }
            String previous = _diskSpaceDiagnostics.get(name);
            if (!cause.equals(previous) && (previous != null || _diskSpaceDiagnostics.size() < MAX_SEGMENTS)) {
                _diskSpaceDiagnostics.put(name, cause);
                LOG.warn("Large segment {} download was rejected by the disk-space reserve ({})", name, cause);
            }
        }
    }

    static long estimatedDownloadBytes(LargeSegmentDefinitionV2.File file) {
        return file.size > 0 ? file.size : LargeSegmentContentClient.DEFAULT_MAX_CONTENT_BYTES;
    }

    int diskSpaceDiagnosticCount() {
        return _diskSpaceDiagnostics.size();
    }

    @Override
    public boolean supportsTemporaryDownloads() {
        return true;
    }

    @Override
    public Path createDownloadDirectory(String name) throws IOException {
        if (!ensureInitialized()) {
            throw new IOException("storage_unavailable");
        }
        Path temporary = _root.path().resolve("tmp");
        try {
            Files.createDirectories(temporary);
            return Files.createTempDirectory(temporary, "download-");
        } catch (SecurityException e) {
            throw new IOException("temporary_download_security", e);
        }
    }

    @Override
    public boolean isEngineMissing() {
        return _engineMissing;
    }

    @Override
    public boolean isDisabled() {
        return isEngineMissing() || (_root != null && !_root.isEnabled());
    }

    private boolean ensureInitialized() {
        if (_initialized && !_closed) {
            return true;
        }
        if (_closed) {
            return false;
        }
        synchronized (_writerLock) {
            if (_closed) {
                return false;
            }
            if (_initialized) {
                return true;
            }
            try {
                _root = _rootSupplier.get();
                if (_root == null) {
                    _engineMissing = true;
                    return false;
                }
                if (!_root.isEnabled()) {
                    return false;
                }
                Grant grant = _tokens.current();
                if (!_root.initializeAfterAuth(grant.envId(), SplitClientConfig.splitSdkVersion, _clock)) {
                    initializationFailed("root_initialize", null);
                    return false;
                }
                deleteRecursively(_root.path().resolve("tmp"));
                loadState();
                _lastInitializationDiagnostic = null;
                _initialized = true;
                startBackgroundVerification();
                return true;
            } catch (IOException | RuntimeException e) {
                initializationFailed("initialization", e);
                return false;
            }
        }
    }

    private void initializationFailed(String operation, Throwable error) {
        String cause = error == null ? "none" : error.getClass().getSimpleName();
        String diagnostic = operation + ":" + cause;
        if (!diagnostic.equals(_lastInitializationDiagnostic)) {
            LOG.warn("Unable to initialize large-segment SQLite storage during {} (cause={})", operation, cause);
            _lastInitializationDiagnostic = diagnostic;
        }
    }

    private void loadState() throws IOException {
        LocalLargeSegmentStorageRoot.State state = _root.readState(_clock);
        _stateSeq = state.seq;
        boolean removedCorrupt = false;
        for (Map.Entry<String, LocalLargeSegmentStorageRoot.SegmentState> entry : state.segments.entrySet()) {
            LocalLargeSegmentStorageRoot.SegmentState saved = entry.getValue();
            if (saved.store != null && saved.store.build >= _buildCounter.get()) {
                _buildCounter.set(saved.store.build);
            }
            String classification = "CORRUPT";
            String detail = "invalid_state";
            if (saved.store != null && saved.store.build >= 0 && saved.cn >= 0 && saved.keys == 0) {
                _segments.put(entry.getKey(), new AtomicReference<>(Generation.empty(saved.cn)));
                classification = "EMPTY";
                detail = "none";
            } else if (saved.store != null && saved.store.build >= 0 && saved.cn >= 0
                    && saved.keys > 0 && saved.keys <= Integer.MAX_VALUE) {
                Path directory = generationDirectory(entry.getKey(), saved.cn, saved.store.build);
                Path file = directory.resolve("keys.sqlite");
                try {
                    String error = validateArtifact(file, (int) saved.keys, false);
                    if (error == null) {
                        _segments.put(entry.getKey(), new AtomicReference<>(new Generation(State.VALID, saved.cn, file,
                                (int) saved.keys, saved.store.build, saved.store.engineVersion)));
                        classification = "VALID";
                        detail = "none";
                    } else {
                        detail = error;
                    }
                } catch (IOException | SQLException | RuntimeException e) {
                    detail = e.getClass().getSimpleName();
                }
            }
            if ("CORRUPT".equals(classification)) {
                removedCorrupt = true;
                if (saved.store != null && saved.store.build >= 0 && saved.cn >= 0) {
                    deleteRecursively(generationDirectory(entry.getKey(), saved.cn, saved.store.build));
                }
            }
            LOG.info("Large segment startup inventory: name={}, state={}, cn={}, build={}, keys={}, detail={}",
                    entry.getKey(), classification, saved.cn, saved.store == null ? -1 : saved.store.build,
                    saved.keys, detail);
        }
        sweepOrphanGenerations();
        if (removedCorrupt) {
            persistState();
        }
    }

    private void sweepOrphanGenerations() throws IOException {
        Path segmentsRoot = _root.path().resolve("segments");
        if (!Files.isDirectory(segmentsRoot)) {
            return;
        }
        Set<Path> activeGenerations = new HashSet<>();
        Set<Path> activeSegments = new HashSet<>();
        for (AtomicReference<Generation> slot : _segments.values()) {
            Generation generation = slot.get();
            if (generation != null && generation._path != null) {
                activeGenerations.add(generation._path.getParent());
                activeSegments.add(generation._path.getParent().getParent());
            }
        }
        try (java.util.stream.Stream<Path> segmentDirectories = Files.list(segmentsRoot)) {
            for (Path segmentDirectory : (Iterable<Path>) segmentDirectories::iterator) {
                if (!activeSegments.contains(segmentDirectory)) {
                    deleteRecursively(segmentDirectory);
                    continue;
                }
                try (java.util.stream.Stream<Path> generations = Files.list(segmentDirectory)) {
                    generations.filter(path -> !activeGenerations.contains(path))
                            .forEach(this::deleteRecursively);
                }
            }
        }
    }

    private BuildStart commitStart(CommitToken token) {
        if (!(token instanceof SqliteCommitToken)) {
            return null;
        }
        SqliteCommitToken sqliteToken = (SqliteCommitToken) token;
        return new BuildStart(sqliteToken._name, sqliteToken._slot, sqliteToken._generation);
    }

    private boolean canCommit(String name, BuildStart start, long expectedStartCn) {
        return !_closed && _segments.get(name) == start._slot && start._slot.get() == start._generation
                && changeNumber(start._generation) == expectedStartCn;
    }

    private ApplyResult commit(BuildStart start, long expectedStartCn, Path temporaryDirectory, long targetCn, int keys) {
        Path finalDirectory = null;
        boolean moved = false;
        synchronized (_writerLock) {
            if (!canCommit(start._name, start, expectedStartCn)) {
                deleteRecursively(temporaryDirectory);
                return new StaleCommit();
            }
            Generation previous = start._generation;
            try {
                long build = buildFromDirectory(temporaryDirectory);
                _writeHooks.beforeFsync(temporaryDirectory);
                forceFile(temporaryDirectory.resolve("keys.sqlite"));
                forceDirectory(temporaryDirectory);
                finalDirectory = generationDirectory(start._name, targetCn, build);
                Files.createDirectories(finalDirectory.getParent());
                _writeHooks.beforeRename(temporaryDirectory, finalDirectory);
                LocalLargeSegmentStorageRoot.moveWithRetry(temporaryDirectory, finalDirectory);
                moved = true;
                _writeHooks.afterRename(finalDirectory);
                forceDirectory(finalDirectory.getParent());
                forceDirectory(finalDirectory.getParent().getParent());
                Generation next = new Generation(State.VALID, targetCn, finalDirectory.resolve("keys.sqlite"),
                        keys, build, ENGINE_VERSION);
                next._verifiedAt = requiresFullCheck() ? _clock.millis() : 0;
                if (!persistState(start._name, next)) {
                    deleteRecursively(finalDirectory);
                    return new Error("state_error", null);
                }
                start._slot.set(next);
                Path previousDirectory = previous == null || previous._path == null ? null : previous._path.getParent();
                try {
                    _writeHooks.afterPublish(finalDirectory);
                    retire(previous);
                } catch (RuntimeException e) {
                    LOG.warn("Unable to retire the previous generation for large segment {} at {}",
                            start._name, previousDirectory, e);
                }
                try {
                    retirePending();
                } catch (RuntimeException e) {
                    LOG.warn("Unable to retire pending generations after committing large segment {} at {}",
                            start._name, finalDirectory, e);
                }
                _completedBuilds.incrementAndGet();
                return new Committed(targetCn, keys);
            } catch (IOException | RuntimeException e) {
                deleteRecursively(temporaryDirectory);
                if (moved) {
                    deleteRecursively(finalDirectory);
                }
                return new Error(STREAM_ERROR, e);
            }
        }
    }

    long completedBuildCount() {
        return _completedBuilds.get();
    }

    private long buildFromDirectory(Path directory) {
        String name = directory.getFileName().toString();
        int first = name.indexOf('-');
        int second = name.indexOf('-', first + 1);
        return Long.parseLong(name.substring(first + 1, second));
    }

    private static void forceFile(Path file) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    private void forceDirectory(Path directory) throws IOException {
        try {
            LocalLargeSegmentStorageRoot.forceDirectory(directory);
        } catch (java.nio.file.AccessDeniedException | UnsupportedOperationException e) {
            if (!_directoryFsyncUnsupported) {
                LOG.debug("Directory fsync is unsupported for SQLite storage; continuing without it");
                _directoryFsyncUnsupported = true;
            }
        }
    }

    private void buildSnapshot(Path directory, InputStream input, long expectedKeys)
            throws IOException, SQLException, InvalidContentException {
        Files.createDirectories(directory);
        Path file = directory.resolve("keys.sqlite");
        long count = 0;
        try (Connection connection = DriverManager.getConnection(writeUrl(file));
             Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA page_size = " + PAGE_SIZE);
            statement.execute("PRAGMA application_id = " + APPLICATION_ID);
            statement.execute("PRAGMA user_version = " + USER_VERSION);
            statement.execute("PRAGMA journal_mode = OFF");
            statement.execute("PRAGMA synchronous = OFF");
            statement.execute("CREATE TABLE keys (key TEXT NOT NULL PRIMARY KEY) WITHOUT ROWID");
            connection.setAutoCommit(false);
            try (PreparedStatement insert = connection.prepareStatement("INSERT INTO keys (key) VALUES (?)")) {
                byte[] previous = null;
                while (true) {
                    byte[] key = readKey(input);
                    if (key == null) {
                        break;
                    }
                    if (previous != null && compareUnsigned(previous, key) >= 0) {
                        throw new InvalidContentException();
                    }
                    insert.setString(1, decodeKey(key));
                    insert.addBatch();
                    previous = key;
                    count++;
                    if (count > expectedKeys) {
                        throw new InvalidContentException();
                    }
                }
                if (count != expectedKeys) {
                    throw new InvalidContentException();
                }
                insert.executeBatch();
                connection.commit();
            }
        }
        String error = validateArtifact(file, (int) expectedKeys);
        if (error != null) {
            throw new InvalidContentException(error);
        }
    }

    private int applyDelta(Path file, List<DeltaHop> hops, long expectedStartCn) throws SQLException, IOException, InvalidContentException {
        long expected = expectedStartCn;
        try (Connection connection = DriverManager.getConnection(writeUrl(file));
             Statement statement = connection.createStatement();
             PreparedStatement insert = connection.prepareStatement("INSERT OR IGNORE INTO keys (key) VALUES (?)");
             PreparedStatement delete = connection.prepareStatement("DELETE FROM keys WHERE key = ?")) {
            statement.execute("PRAGMA journal_mode = OFF");
            statement.execute("PRAGMA synchronous = OFF");
            for (DeltaHop hop : hops) {
                if (expected >= 0 && hop.sc() != expected) {
                    throw new InvalidContentException();
                }
                connection.setAutoCommit(false);
                byte[] previous = null;
                while (true) {
                    byte[] operation = readKey(hop.stream());
                    if (operation == null) {
                        break;
                    }
                    if (operation.length < 2 || (operation[0] != '+' && operation[0] != '-')) {
                        throw new InvalidContentException();
                    }
                    byte[] key = Arrays.copyOfRange(operation, 1, operation.length);
                    if (key.length == 0 || previous != null && compareUnsigned(previous, key) >= 0) {
                        throw new InvalidContentException();
                    }
                    String decoded = decodeKey(key);
                    if (operation[0] == '+') {
                        insert.setString(1, decoded);
                        insert.addBatch();
                    } else {
                        delete.setString(1, decoded);
                        delete.addBatch();
                    }
                    previous = key;
                }
                insert.executeBatch();
                delete.executeBatch();
                connection.commit();
                expected = hop.tc();
            }
            return checkedKeyCount(statement.executeQuery("SELECT COUNT(*) FROM keys").getLong(1));
        }
    }

    private String validateArtifact(Path file, int expectedKeys) throws IOException, SQLException {
        return validateArtifact(file, expectedKeys, requiresFullCheck());
    }

    private String validateArtifact(Path file, int expectedKeys, boolean fullCheck) throws IOException, SQLException {
        byte[] header = new byte[100];
        try (InputStream input = Files.newInputStream(file)) {
            try {
                new DataInputStream(input).readFully(header);
            } catch (EOFException e) {
                return "sqlite_header";
            }
            if (!Arrays.equals(Arrays.copyOf(header, SQLITE_HEADER.length), SQLITE_HEADER)) {
                return "sqlite_header";
            }
            if (header[18] == 2 || header[19] == 2) {
                return "sqlite_journal_mode";
            }
        }
        try (Connection connection = DriverManager.getConnection(readUrl(file));
             Statement statement = connection.createStatement()) {
            if (statement.executeQuery("PRAGMA application_id").getInt(1) != APPLICATION_ID) {
                return "sqlite_application_id";
            }
            if (statement.executeQuery("PRAGMA user_version").getInt(1) != USER_VERSION) {
                return "sqlite_user_version";
            }
            if (!hasKeysSchema(statement)) {
                return "sqlite_schema";
            }
            if ("wal".equalsIgnoreCase(statement.executeQuery("PRAGMA journal_mode").getString(1))) {
                return "sqlite_journal_mode";
            }
            if (fullCheck) {
                _writeHooks.beforeFullCheck(file);
                String quickCheck = statement.executeQuery("PRAGMA quick_check").getString(1);
                if (!"ok".equalsIgnoreCase(quickCheck)) {
                    return "sqlite_quick_check";
                }
                if (expectedKeys >= 0 && statement.executeQuery("SELECT COUNT(*) FROM keys").getLong(1) != expectedKeys) {
                    return "sqlite_key_count";
                }
            }
            return null;
        }
    }

    private boolean requiresFullCheck() {
        return _verification == LargeSegmentsConfig.Verification.FULL
                || (_completedBuilds.get() + 1) % _fullCheckInterval == 0;
    }

    private Path nextGenerationDirectory(String name, long targetCn) throws IOException {
        long build = _buildCounter.incrementAndGet();
        Path temporary = _root.path().resolve("tmp");
        Files.createDirectories(temporary);
        return Files.createTempDirectory(temporary, targetCn + "-" + build + "-");
    }

    private Path generationDirectory(String name, long cn, long build) {
        return _root.path().resolve("segments").resolve(LocalLargeSegmentStorageRoot.segmentDirectoryName(name))
                .resolve(LocalLargeSegmentStorageRoot.generationDirectoryName(cn, build));
    }

    private boolean hasKeysSchema(Statement statement) throws SQLException {
        try (ResultSet table = statement.executeQuery(
                "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'keys'")) {
            if (!table.next()) {
                return false;
            }
        }
        boolean textKey = false;
        try (ResultSet columns = statement.executeQuery("PRAGMA table_info(keys)")) {
            while (columns.next()) {
                if ("key".equals(columns.getString("name")) && "TEXT".equalsIgnoreCase(columns.getString("type"))) {
                    textKey = true;
                    break;
                }
            }
        }
        if (!textKey) {
            return false;
        }
        java.util.List<String> indexNames = new ArrayList<>();
        try (ResultSet indexes = statement.executeQuery("PRAGMA index_list(keys)")) {
            while (indexes.next()) {
                if ("pk".equalsIgnoreCase(indexes.getString("origin"))) {
                    indexNames.add(indexes.getString("name"));
                }
            }
        }
        for (String name : indexNames) {
            String indexName = name.replace("'", "''");
            try (ResultSet columns = statement.executeQuery("PRAGMA index_xinfo('" + indexName + "')")) {
                while (columns.next()) {
                    if (columns.getInt("key") == 1 && "key".equals(columns.getString("name"))) {
                        return "BINARY".equalsIgnoreCase(columns.getString("coll"));
                    }
                }
            }
        }
        return false;
    }

    private boolean persistState() {
        return persistState(null, null);
    }

    private boolean persistState(String changedName, Generation next) {
        Map<String, LocalLargeSegmentStorageRoot.SegmentState> segments = new HashMap<>();
        String timestamp = Instant.now(_clock).toString();
        for (Map.Entry<String, AtomicReference<Generation>> entry : _segments.entrySet()) {
            if (entry.getKey().equals(changedName)) {
                continue;
            }
            Generation generation = entry.getValue().get();
            if (generation == null || generation._state == State.CORRUPT) {
                continue;
            }
            LocalLargeSegmentStorageRoot.StoreState store = new LocalLargeSegmentStorageRoot.StoreState(
                    ENGINE, generation._engineVersion, generation._build);
            segments.put(entry.getKey(), new LocalLargeSegmentStorageRoot.SegmentState(
                    generation._cn, generation._keyCount, store, timestamp, timestamp));
        }
        if (changedName != null && next != null) {
            LocalLargeSegmentStorageRoot.StoreState store = new LocalLargeSegmentStorageRoot.StoreState(
                    ENGINE, next._engineVersion, next._build);
            segments.put(changedName, new LocalLargeSegmentStorageRoot.SegmentState(
                    next._cn, next._keyCount, store, timestamp, timestamp));
        }
        try {
            _root.writeState(new LocalLargeSegmentStorageRoot.State(++_stateSeq, timestamp, segments), _clock);
            return true;
        } catch (IOException | RuntimeException e) {
            LOG.warn("Unable to persist large-segment SQLite state", e);
            return false;
        }
    }

    private AtomicReference<Generation> slot(String name) {
        AtomicReference<Generation> slot = _segments.get(name);
        if (slot != null) {
            return slot;
        }
        synchronized (_writerLock) {
            slot = _segments.get(name);
            if (slot != null) {
                return slot;
            }
            if (_segments.size() >= MAX_SEGMENTS) {
                if (_capacityLogSuppressions.size() < MAX_SEGMENTS && _capacityLogSuppressions.add(name)) {
                    LOG.error("Ignoring large segment {} because the {} segment storage cap was reached",
                            name, MAX_SEGMENTS);
                }
                return null;
            }
            AtomicReference<Generation> created = new AtomicReference<>();
            _segments.put(name, created);
            return created;
        }
    }

    private void retire(Generation generation) {
        if (generation != null) {
            deleteRecursively(generation.retire());
        }
    }

    private void retirePending() {
        for (Generation generation : _pendingRetirements) {
            retire(generation);
        }
        _pendingRetirements.clear();
    }

    @Override
    public void close() {
        ExecutorService verificationExecutor;
        synchronized (_writerLock) {
            _closed = true;
            verificationExecutor = _verificationExecutor;
            _writerLock.notifyAll();
        }
        if (verificationExecutor != null) {
            verificationExecutor.shutdownNow();
            try {
                verificationExecutor.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        synchronized (_writerLock) {
            for (AtomicReference<Generation> slot : _segments.values()) {
                Generation generation = slot.get();
                if (generation != null) {
                    generation.close();
                }
            }
            for (Generation generation : _pendingRetirements) {
                if (generation != null) {
                    generation.close();
                }
            }
            _segments.clear();
        }
    }

    private static long changeNumber(Generation generation) {
        return generation == null || (generation._state != State.VALID && generation._state != State.EMPTY)
                ? -1 : generation._cn;
    }

    private static String writeUrl(Path file) {
        return "jdbc:sqlite:" + file.toUri();
    }

    private static String readUrl(Path file) {
        return "jdbc:sqlite:" + file.toUri() + "?immutable=1&mode=ro";
    }

    private static byte[] readKey(InputStream input) throws IOException, InvalidContentException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        while (true) {
            int next = input.read();
            if (next < 0) {
                if (buffer.size() == 0) {
                    return null;
                }
                break;
            }
            if (next == '\n') {
                break;
            }
            if (next == '\r') {
                throw new InvalidContentException();
            }
            buffer.write(next);
            if (buffer.size() > MAX_KEY_BYTES + 1) {
                throw new InvalidContentException();
            }
        }
        byte[] key = buffer.toByteArray();
        if (key.length == 0 || key.length > MAX_KEY_BYTES) {
            throw new InvalidContentException();
        }
        return key;
    }

    private static String decodeKey(byte[] key) throws InvalidContentException {
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(key)).toString();
        } catch (CharacterCodingException e) {
            throw new InvalidContentException();
        }
    }

    private static int compareUnsigned(byte[] left, byte[] right) {
        int common = Math.min(left.length, right.length);
        for (int i = 0; i < common; i++) {
            int a = left[i] & 0xff;
            int b = right[i] & 0xff;
            if (a != b) {
                return a < b ? -1 : 1;
            }
        }
        return Integer.compare(left.length, right.length);
    }

    static int checkedKeyCount(long count) throws InvalidContentException {
        if (count < 0 || count > Integer.MAX_VALUE) {
            throw new InvalidContentException("sqlite_key_count");
        }
        return (int) count;
    }

    static int poolIndex(int value, int size) {
        return Math.floorMod(value, size);
    }

    private static String sqliteDriverVersion() {
        try {
            return sqliteDriverVersion(DriverManager.getDriver("jdbc:sqlite:"));
        } catch (SQLException | RuntimeException e) {
            return "unknown";
        }
    }

    static String sqliteDriverVersion(Driver driver) {
        try {
            String version = readDriverVersion(driver, "/sqlite-jdbc.properties");
            if (version == null) {
                version = readDriverVersion(driver, "/META-INF/maven/org.xerial/sqlite-jdbc/pom.properties");
            }
            if (version == null) {
                version = driver.getClass().getPackage().getImplementationVersion();
            }
            return version == null || version.isEmpty() ? "unknown" : version;
        } catch (IOException | RuntimeException e) {
            return "unknown";
        }
    }

    private static String readDriverVersion(Driver driver, String resource) throws IOException {
        try (InputStream input = driver.getClass().getResourceAsStream(resource)) {
            if (input == null) {
                return null;
            }
            Properties properties = new Properties();
            properties.load(input);
            return properties.getProperty("version");
        }
    }

    private static final class DeltaHopStreams implements AutoCloseable {
        private final String _name;
        private final List<DeltaHop> _hops;

        private DeltaHopStreams(String name, List<DeltaHop> hops) {
            _name = name;
            _hops = hops;
        }

        @Override
        public void close() {
            if (_hops == null) {
                return;
            }
            for (DeltaHop hop : _hops) {
                if (hop == null || hop.stream() == null) {
                    continue;
                }
                try {
                    hop.stream().close();
                } catch (IOException e) {
                    LOG.warn("Unable to close SQLite delta stream for large segment {} hop {}->{} ({})",
                            _name, hop.sc(), hop.tc(), e.getClass().getSimpleName());
                }
            }
        }
    }

    private static void closeQuietly(String name, InputStream input) {
        if (input != null) {
            try {
                input.close();
            } catch (IOException e) {
                LOG.warn("Unable to close SQLite snapshot stream for large segment {} ({})",
                        name, e.getClass().getSimpleName());
            }
        }
    }

    private void deleteRecursively(Path directory) {
        if (directory == null || !Files.exists(directory)) {
            return;
        }
        AtomicReference<IOException> cleanupFailure = new AtomicReference<>();
        try (java.util.stream.Stream<Path> stream = Files.walk(directory)) {
            _writeHooks.beforeDelete(directory);
            stream.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try {
                    deleteWithRetry(path);
                } catch (IOException e) {
                    cleanupFailure.compareAndSet(null, e);
                }
            });
        } catch (IOException e) {
            cleanupFailure.compareAndSet(null, e);
        }
        if (cleanupFailure.get() != null) {
            LOG.warn("Unable to fully delete SQLite generation directory {} ({})", directory.getFileName(),
                    cleanupFailure.get().getClass().getSimpleName());
        }
    }

    private static void deleteWithRetry(Path path) throws IOException {
        for (int attempt = 0; attempt < 5; attempt++) {
            try {
                Files.deleteIfExists(path);
                return;
            } catch (java.nio.file.AccessDeniedException e) {
                if (attempt == 4) {
                    throw e;
                }
                LocalLargeSegmentStorageRoot.sleep(50);
            }
        }
    }

    interface WriteHooks {
        WriteHooks NONE = new WriteHooks() {
            @Override
            public void beforeFsync(Path temporaryDirectory) { }

            @Override
            public void beforeRename(Path temporaryDirectory, Path finalDirectory) { }

            @Override
            public void afterRename(Path finalDirectory) { }

            @Override
            public void afterPublish(Path finalDirectory) { }
        };

        void beforeFsync(Path temporaryDirectory) throws IOException;

        void beforeRename(Path temporaryDirectory, Path finalDirectory) throws IOException;

        void afterRename(Path finalDirectory) throws IOException;

        void afterPublish(Path finalDirectory) throws RuntimeException;

        /** Runs before a full SQLite integrity check. */
        default void beforeFullCheck(Path file) throws IOException { }

        default void beforeDelete(Path directory) throws IOException { }
    }

    private static final class SqliteCommitToken implements CommitToken {
        private final AtomicReference<Generation> _slot;
        private final Generation _generation;
        private final String _name;

        private SqliteCommitToken(String name, AtomicReference<Generation> slot, Generation generation) {
            _name = name;
            _slot = slot;
            _generation = generation;
        }
    }

    private static final class BuildStart {
        private final AtomicReference<Generation> _slot;
        private final Generation _generation;
        private final String _name;

        private BuildStart(String name, AtomicReference<Generation> slot, Generation generation) {
            _name = name;
            _slot = slot;
            _generation = generation;
        }
    }

    private static final class Generation {
        private final State _state;
        private final long _cn;
        private final Path _path;
        private final int _keyCount;
        private final long _build;
        private final String _engineVersion;
        private volatile long _verifiedAt;
        private final Object _lock = new Object();
        private ReadPool _pool;
        private int _readers;
        private boolean _retired;

        private Generation(State state, long cn, Path path, int keyCount, long build, String engineVersion) {
            _state = state;
            _cn = cn;
            _path = path;
            _keyCount = keyCount;
            _build = build;
            _engineVersion = engineVersion;
        }

        private static Generation empty(long cn) {
            return new Generation(State.EMPTY, cn, null, 0, 0, ENGINE_VERSION);
        }

        private ReadPool beginRead() throws SQLException {
            synchronized (_lock) {
                if (_retired) {
                    return null;
                }
                if (_pool == null) {
                    _pool = new ReadPool(_path);
                }
                _readers++;
                return _pool;
            }
        }

        private Path endRead() {
            synchronized (_lock) {
                _readers--;
                if (_readers == 0 && _retired) {
                    if (_pool != null) {
                        _pool.close();
                    }
                    return _path == null ? null : _path.getParent();
                }
                return null;
            }
        }

        private void close() {
            synchronized (_lock) {
                if (_pool != null) {
                    _pool.close();
                }
            }
        }

        private Path retire() {
            synchronized (_lock) {
                _retired = true;
                if (_readers == 0) {
                    if (_pool != null) {
                        _pool.close();
                    }
                    return _path == null ? null : _path.getParent();
                }
                return null;
            }
        }
    }

    private static final class ReadPool {
        private final List<PooledConnection> _connections = new ArrayList<>();
        private final AtomicInteger _next = new AtomicInteger();
        private final Object _lock = new Object();

        private ReadPool(Path file) throws SQLException {
            try {
                for (int i = 0; i < READER_POOL_SIZE; i++) {
                    _connections.add(new PooledConnection(readUrl(file), file));
                }
            } catch (SQLException | RuntimeException e) {
                for (PooledConnection connection : _connections) {
                    connection.close();
                }
                throw e;
            }
        }

        private boolean contains(String key) throws SQLException {
            PooledConnection connection = _connections.get(poolIndex(_next.getAndIncrement(), _connections.size()));
            return connection.contains(key);
        }

        private void close() {
            synchronized (_lock) {
                for (PooledConnection connection : _connections) {
                    connection.close();
                }
            }
        }
    }

    private static final class PooledConnection {
        private final Connection _connection;
        private final PreparedStatement _lookup;
        private final Object _lock = new Object();
        private final String _context;

        private PooledConnection(String url, Path file) throws SQLException {
            Connection connection = DriverManager.getConnection(url);
            _context = file.getParent().getParent().getFileName() + "/" + file.getParent().getFileName();
            try {
                _connection = connection;
                _lookup = connection.prepareStatement("SELECT 1 FROM keys WHERE key = ? COLLATE BINARY");
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.close();
                } catch (SQLException closeFailure) {
                    e.addSuppressed(closeFailure);
                }
                throw e;
            }
        }

        private boolean contains(String key) throws SQLException {
            synchronized (_lock) {
                _lookup.setString(1, key);
                try (ResultSet result = _lookup.executeQuery()) {
                    return result.next();
                }
            }
        }

        private void close() {
            synchronized (_lock) {
                try {
                    _lookup.close();
                } catch (SQLException e) {
                    LOG.warn("Unable to close SQLite lookup statement for {} ({})",
                            _context, e.getClass().getSimpleName());
                }
                try {
                    _connection.close();
                } catch (SQLException e) {
                    LOG.warn("Unable to close SQLite read connection for {} ({})",
                            _context, e.getClass().getSimpleName());
                }
            }
        }
    }

    static final class InvalidContentException extends Exception {
        private static final long serialVersionUID = 1L;
        private final String _reason;

        private InvalidContentException() {
            this(null);
        }

        private InvalidContentException(String reason) {
            _reason = reason;
        }

        private String reason() {
            return _reason;
        }
    }
}
