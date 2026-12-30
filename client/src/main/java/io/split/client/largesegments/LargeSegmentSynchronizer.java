package io.split.client.largesegments;

import com.google.common.util.concurrent.ThreadFactoryBuilder;
import io.split.client.dtos.LargeSegmentDefinitionV2;
import io.split.engine.common.Backoff;
import io.split.storages.LargeSegmentConsumerStorage;
import io.split.storages.LargeSegmentProducerStorage;
import io.split.telemetry.storage.TelemetryRuntimeProducer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.LongUnaryOperator;

/** Coordinates bounded asynchronous large-segment synchronization and lifecycle. */
public final class LargeSegmentSynchronizer {
    private static final Logger LOG = LoggerFactory.getLogger(LargeSegmentSynchronizer.class);
    private static final long UNKNOWN_TARGET_CN = Long.MIN_VALUE;
    private static final long BACKOFF_BASE_MS = 1000;
    private static final long BACKOFF_MAX_MS = TimeUnit.MINUTES.toMillis(5);
    private static final int MAX_CONSECUTIVE_RETRIES = 10;
    private static final int MAX_REFERENCED_SEGMENTS = 10000;

    private final LargeSegmentProducerStorage _storage;
    private final LargeSegmentRfdClient _rfdClient;
    private final ContentDownloader _contentClient;
    private final LargeSegmentHttpClient _httpClient;
    private final ExecutorService _rfdExecutor;
    private final ExecutorService _syncExecutor;
    private final ScheduledExecutorService _pollExecutor;
    private final long _pollingIntervalMs;
    private final LongUnaryOperator _jitter;
    private final Runnable _beforeSlotLock;
    private final TelemetryRuntimeProducer _telemetry;
    private final boolean _disabled;
    private final ConcurrentHashMap<String, Slot> _slots = new ConcurrentHashMap<>();
    private final Set<String> _notFoundLogged = ConcurrentHashMap.newKeySet();
    private final Object _lifecycleLock = new Object();
    private final AtomicBoolean _shutdown = new AtomicBoolean();
    private final AtomicBoolean _polling = new AtomicBoolean();
    private final CountDownLatch _initialReady = new CountDownLatch(1);
    private Set<String> _references = Collections.emptySet();
    private boolean _referencesInitialized;
    private long _lastOversizeReferenceCount = -1;
    private ScheduledFuture<?> _pollingTask;
    private ScheduledFuture<?> _fallbackSweepTask;

    /**
     * Creates a coordinator with independent definition-fetch and download/build budgets.
     * Invalid limits are clamped to their minimum safe values instead of escaping into the host application.
     */
    public LargeSegmentSynchronizer(LargeSegmentProducerStorage storage,
                                    LargeSegmentRfdClient rfdClient,
                                    LargeSegmentContentClient contentClient,
                                    LargeSegmentHttpClient httpClient,
                                    int maxConcurrentSyncs,
                                    int maxConcurrentFetches,
                                    long pollingIntervalMs,
                                    ThreadFactory threadFactory) {
        this(storage, rfdClient, contentClient, httpClient, maxConcurrentSyncs, maxConcurrentFetches,
                pollingIntervalMs, threadFactory, LargeSegmentSynchronizer::fullJitter);
    }

    /** Creates a coordinator with large-segment telemetry recording. */
    public LargeSegmentSynchronizer(TelemetryRuntimeProducer telemetry,
                                    LargeSegmentProducerStorage storage,
                                    LargeSegmentRfdClient rfdClient,
                                    LargeSegmentContentClient contentClient,
                                    LargeSegmentHttpClient httpClient,
                                    int maxConcurrentSyncs,
                                    int maxConcurrentFetches,
                                    long pollingIntervalMs,
                                    ThreadFactory threadFactory) {
        this(storage, rfdClient, contentDownloader(contentClient), httpClient, maxConcurrentSyncs, maxConcurrentFetches,
                pollingIntervalMs, threadFactory, LargeSegmentSynchronizer::fullJitter, null, telemetry);
    }

    LargeSegmentSynchronizer(LargeSegmentProducerStorage storage,
                             LargeSegmentRfdClient rfdClient,
                             LargeSegmentContentClient contentClient,
                             LargeSegmentHttpClient httpClient,
                             int maxConcurrentSyncs,
                             int maxConcurrentFetches,
                             long pollingIntervalMs,
                             ThreadFactory threadFactory,
                             LongUnaryOperator jitter) {
        this(storage, rfdClient, contentDownloader(contentClient), httpClient,
                maxConcurrentSyncs, maxConcurrentFetches, pollingIntervalMs, threadFactory, jitter);
    }

    private static ContentDownloader contentDownloader(LargeSegmentContentClient client) {
        if (client == null) {
            return null;
        }
        return new ContentDownloader() {
            @Override
            public LargeSegmentContentResult download(LargeSegmentDefinitionV2.File file, BooleanSupplier cancelled) {
                return client.download(file, cancelled);
            }

            @Override
            public LargeSegmentContentResult downloadToDirectory(LargeSegmentDefinitionV2.File file,
                                                                  BooleanSupplier cancelled, Path directory) {
                return client.downloadToDirectory(file, cancelled, directory);
            }
        };
    }

    LargeSegmentSynchronizer(LargeSegmentProducerStorage storage,
                             LargeSegmentRfdClient rfdClient,
                             ContentDownloader contentClient,
                             LargeSegmentHttpClient httpClient,
                             int maxConcurrentSyncs,
                             int maxConcurrentFetches,
                             long pollingIntervalMs,
                             ThreadFactory threadFactory,
                             LongUnaryOperator jitter) {
        this(storage, rfdClient, contentClient, httpClient, maxConcurrentSyncs, maxConcurrentFetches,
                pollingIntervalMs, threadFactory, jitter, null, null);
    }

    LargeSegmentSynchronizer(LargeSegmentProducerStorage storage,
                             LargeSegmentRfdClient rfdClient,
                             ContentDownloader contentClient,
                             LargeSegmentHttpClient httpClient,
                             int maxConcurrentSyncs,
                             int maxConcurrentFetches,
                             long pollingIntervalMs,
                             ThreadFactory threadFactory,
                             LongUnaryOperator jitter,
                             Runnable beforeSlotLock) {
        this(storage, rfdClient, contentClient, httpClient, maxConcurrentSyncs, maxConcurrentFetches,
                pollingIntervalMs, threadFactory, jitter, beforeSlotLock, null);
    }

    LargeSegmentSynchronizer(LargeSegmentProducerStorage storage,
                             LargeSegmentRfdClient rfdClient,
                             ContentDownloader contentClient,
                             LargeSegmentHttpClient httpClient,
                             int maxConcurrentSyncs,
                             int maxConcurrentFetches,
                             long pollingIntervalMs,
                             ThreadFactory threadFactory,
                             LongUnaryOperator jitter,
                             Runnable beforeSlotLock,
                             TelemetryRuntimeProducer telemetry) {
        _storage = storage;
        _rfdClient = rfdClient;
        _contentClient = contentClient;
        _httpClient = httpClient;
        _jitter = jitter;
        _beforeSlotLock = beforeSlotLock;
        _telemetry = telemetry;
        _disabled = storage == null || rfdClient == null || contentClient == null || httpClient == null || jitter == null;
        int syncLimit = Math.max(1, maxConcurrentSyncs);
        int fetchLimit = Math.max(1, maxConcurrentFetches);
        long intervalMs = Math.max(1, pollingIntervalMs);
        if (syncLimit != maxConcurrentSyncs || fetchLimit != maxConcurrentFetches || intervalMs != pollingIntervalMs) {
            LOG.warn("Large segment concurrency and polling limits were clamped to safe minimum values");
        }
        _pollingIntervalMs = intervalMs;
        if (_disabled) {
            LOG.warn("Large segment coordinator is disabled because required dependencies are missing");
            _initialReady.countDown();
            _rfdExecutor = null;
            _syncExecutor = null;
            _pollExecutor = null;
            return;
        }
        ThreadFactory actualThreadFactory = namedDaemonThreadFactory(threadFactory);
        _rfdExecutor = boundedExecutor(fetchLimit, actualThreadFactory);
        _syncExecutor = boundedExecutor(syncLimit, actualThreadFactory);
        _pollExecutor = Executors.newSingleThreadScheduledExecutor(actualThreadFactory);
    }

    private static ExecutorService boundedExecutor(int threads, ThreadFactory threadFactory) {
        return new ThreadPoolExecutor(threads, threads, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(MAX_REFERENCED_SEGMENTS), threadFactory,
                new ThreadPoolExecutor.AbortPolicy());
    }

    /** Applies added and removed flag/RBS references without blocking the caller; oversized sets are rejected. */
    public void onDefinitionsChanged(Set<String> referencedNames) {
        if (_disabled) {
            return;
        }
        if (referencedNames == null) {
            LOG.warn("Ignoring a null large-segment reference set");
            return;
        }
        if (referencedNames.size() > MAX_REFERENCED_SEGMENTS) {
            synchronized (_lifecycleLock) {
                if (_lastOversizeReferenceCount != referencedNames.size()) {
                    _lastOversizeReferenceCount = referencedNames.size();
                    LOG.error("Ignoring {} large-segment references, exceeding the {} reference cap",
                            referencedNames.size(), MAX_REFERENCED_SEGMENTS);
                }
                return;
            }
        }
        Set<String> references = new HashSet<>(referencedNames);
        if (references.remove(null)) {
            LOG.warn("Ignoring a null large-segment name");
        }
        Set<String> added;
        Set<String> removed;
        synchronized (_lifecycleLock) {
            _lastOversizeReferenceCount = -1;
            added = new HashSet<>(references);
            added.removeAll(_references);
            removed = new HashSet<>(_references);
            removed.removeAll(references);
            if (!_referencesInitialized) {
                removed.clear();
                _referencesInitialized = true;
            }
            _references = Collections.unmodifiableSet(references);
            for (String name : removed) {
                cancelAndRemove(name);
            }
            for (String name : added) {
                trigger(name, UNKNOWN_TARGET_CN, false);
            }
            evictIdleSlots();
            updateInitialReadiness();
        }
    }

    /**
     * Waits for the initial referenced large segments to become valid or empty.
     * Disabled coordinators and an initial empty reference set are ready immediately.
     */
    public boolean waitUntilReady(long milliseconds) throws InterruptedException {
        return _initialReady.await(Math.max(0, milliseconds), TimeUnit.MILLISECONDS);
    }

    private void updateInitialReadiness() {
        if (_initialReady.getCount() == 0) {
            return;
        }
        if (_storage instanceof LargeSegmentConsumerStorage
                && ((LargeSegmentConsumerStorage) _storage).isDisabled()) {
            _initialReady.countDown();
            return;
        }
        if (!_referencesInitialized) {
            return;
        }
        for (String name : _references) {
            if (!isSegmentReady(name)) {
                return;
            }
        }
        _initialReady.countDown();
    }

    private boolean isSegmentReady(String name) {
        if (_storage instanceof LargeSegmentConsumerStorage) {
            LargeSegmentConsumerStorage storage = (LargeSegmentConsumerStorage) _storage;
            if (storage.isDisabled()) {
                return true;
            }
            LargeSegmentConsumerStorage.State state = storage.contains(name, null).state();
            return storage.isDisabled() || state == LargeSegmentConsumerStorage.State.VALID
                    || state == LargeSegmentConsumerStorage.State.EMPTY;
        }
        return _storage.changeNumber(name) >= 0 && _storage.segmentNames().contains(name);
    }

    private void evictIdleSlots() {
        if (_slots.size() <= MAX_REFERENCED_SEGMENTS) {
            return;
        }
        for (Slot slot : _slots.values()) {
            synchronized (slot._lock) {
                if (!slot._running && slot._pending == null && slot._retryTask == null
                        && (slot._pushTask == null || slot._pushTask.isDone())) {
                    _slots.remove(slot._name, slot);
                }
            }
            if (_slots.size() <= MAX_REFERENCED_SEGMENTS) {
                return;
            }
        }
    }

    /** Schedules a referenced, newer definition update after a random delay in [0, intervalMs). */
    public void onDefinitionUpdate(String name, long changeNumber, long intervalMs) {
        if (_disabled || _shutdown.get()) {
            return;
        }
        synchronized (_lifecycleLock) {
            if (!_references.contains(name) || changeNumber <= _storage.changeNumber(name)) {
                return;
            }
            Slot slot = _slots.computeIfAbsent(name, Slot::new);
            synchronized (slot._lock) {
                if (slot._pushTask != null && !slot._pushTask.isDone()) {
                    if (changeNumber <= slot._pushChangeNumber) {
                        return;
                    }
                    slot._pushTask.cancel(false);
                }
                slot._pushChangeNumber = changeNumber;
                long pushToken = ++slot._pushToken;
                if (_telemetry != null) {
                    LargeSegmentTelemetry.updateFromSse(_telemetry);
                }
                long delayMs = intervalMs <= 0 ? 0 : Math.floorMod(_jitter.applyAsLong(intervalMs), intervalMs);
                try {
                    slot._pushTask = _pollExecutor.schedule(() -> triggerPush(slot, changeNumber, pushToken), delayMs,
                            TimeUnit.MILLISECONDS);
                } catch (RuntimeException e) {
                    slot._pushTask = null;
                    LOG.debug("Large segment push trigger could not be scheduled", e);
                }
            }
            evictIdleSlots();
        }
    }

    /** Coalesces malformed update notifications into one delayed sweep of all references. */
    public void debouncedSweep() {
        if (_disabled || _shutdown.get()) {
            return;
        }
        synchronized (_lifecycleLock) {
            if (_fallbackSweepTask != null && !_fallbackSweepTask.isDone()) {
                return;
            }
            try {
                _fallbackSweepTask = _pollExecutor.schedule(this::runDebouncedSweep, _pollingIntervalMs,
                        TimeUnit.MILLISECONDS);
            } catch (RuntimeException e) {
                LOG.debug("Large segment fallback sweep could not be scheduled", e);
            }
        }
    }

    private void triggerPush(Slot slot, long changeNumber, long pushToken) {
        if (_beforeSlotLock != null) {
            _beforeSlotLock.run();
        }
        synchronized (_lifecycleLock) {
            synchronized (slot._lock) {
                if (slot._pushToken != pushToken || slot._cancelled) {
                    return;
                }
                slot._pushTask = null;
                if (changeNumber < slot._pushChangeNumber) {
                    return;
                }
                if (!_shutdown.get() && _references.contains(slot._name) && changeNumber > _storage.changeNumber(slot._name)) {
                    trigger(slot._name, changeNumber, false);
                }
            }
        }
    }

    private void runDebouncedSweep() {
        synchronized (_lifecycleLock) {
            _fallbackSweepTask = null;
        }
        sweep();
    }

    /** Triggers a conditional synchronization of every currently referenced segment. */
    public void sweep() {
        if (_disabled || _shutdown.get()) {
            return;
        }
        for (String name : references()) {
            triggerIfReferenced(name);
        }
    }

    private void triggerIfReferenced(String name) {
        synchronized (_lifecycleLock) {
            if (!_disabled && !_shutdown.get() && _references.contains(name)) {
                trigger(name, UNKNOWN_TARGET_CN, false);
            }
        }
    }

    /** Sweeps references after a token refresh only while polling is active. */
    public void onTokenRefresh() {
        if (!_disabled && _polling.get()) {
            sweep();
        }
    }

    /** Schedules a full snapshot for a corrupt referenced segment without a since parameter. */
    public void onCorrupt(String name) {
        synchronized (_lifecycleLock) {
            if (!_disabled && !_shutdown.get() && _references.contains(name)) {
                trigger(name, UNKNOWN_TARGET_CN, true);
            }
        }
    }

    /** Starts staggered periodic synchronization with an immediate first sweep. */
    public void startPolling() {
        if (_disabled) {
            return;
        }
        synchronized (_lifecycleLock) {
            if (_shutdown.get() || _pollingTask != null) {
                return;
            }
            _polling.set(true);
            _pollingTask = _pollExecutor.scheduleWithFixedDelay(this::pollTick, 0, _pollingIntervalMs,
                    TimeUnit.MILLISECONDS);
        }
    }

    /** Stops future polling ticks while allowing active synchronizations to finish. */
    public void stopPolling() {
        if (_disabled) {
            return;
        }
        synchronized (_lifecycleLock) {
            _polling.set(false);
            if (_pollingTask != null) {
                _pollingTask.cancel(false);
                _pollingTask = null;
            }
        }
    }

    /** Cancels pending work and closes the large-segment HTTP client. */
    public void shutdown() {
        if (_disabled) {
            return;
        }
        if (!_shutdown.compareAndSet(false, true)) {
            return;
        }
        stopPolling();
        synchronized (_lifecycleLock) {
            if (_fallbackSweepTask != null) {
                _fallbackSweepTask.cancel(false);
                _fallbackSweepTask = null;
            }
        }
        for (Slot slot : _slots.values()) {
            synchronized (slot._lock) {
                slot._cancelled = true;
                slot._pending = null;
                if (slot._retryTask != null) {
                    slot._retryTask.cancel(false);
                    slot._retryTask = null;
                }
                if (slot._pushTask != null) {
                    slot._pushTask.cancel(false);
                    slot._pushTask = null;
                }
                slot._pushToken++;
            }
        }
        _rfdExecutor.shutdownNow();
        _syncExecutor.shutdownNow();
        _pollExecutor.shutdownNow();
        try {
            if (!_syncExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                LOG.warn("Timed out waiting for large-segment writer synchronization to stop");
            }
        } catch (InterruptedException e) {
            LOG.warn("Interrupted while waiting for large-segment writer synchronization to stop");
            Thread.currentThread().interrupt();
        }
        try {
            _httpClient.close();
        } catch (IOException e) {
            LOG.warn("Error closing large segment HTTP client during shutdown", e);
        }
    }

    private void pollTick() {
        if (!_polling.get() || _shutdown.get()) {
            return;
        }
        List<String> names = new ArrayList<>(references());
        names.sort(Comparator.naturalOrder());
        int count = names.size();
        for (int index = 0; index < count; index++) {
            String name = names.get(index);
            long delay = count <= 1 ? 0 : index * _pollingIntervalMs / count;
            _pollExecutor.schedule(() -> {
                if (_polling.get()) {
                    triggerIfReferenced(name);
                }
            }, delay, TimeUnit.MILLISECONDS);
        }
    }

    private Set<String> references() {
        synchronized (_lifecycleLock) {
            return new HashSet<>(_references);
        }
    }

    private void trigger(String name, long targetCn, boolean forceFullSync) {
        if (_shutdown.get()) {
            return;
        }
        if (!forceFullSync && targetCn != UNKNOWN_TARGET_CN && targetCn <= _storage.changeNumber(name)) {
            return;
        }
        while (true) {
            Slot slot = _slots.computeIfAbsent(name, Slot::new);
            if (_beforeSlotLock != null) {
                _beforeSlotLock.run();
            }
            synchronized (slot._lock) {
                if (_slots.get(name) != slot) {
                    continue;
                }
                if (slot._cancelled) {
                    if (!slot._running) {
                        _slots.remove(name, slot);
                        continue;
                    }
                    slot._cancelled = false;
                }
                slot._pending = merge(slot._pending, new Trigger(targetCn, forceFullSync));
                startSlotIfIdle(slot);
                return;
            }
        }
    }

    private void startSlotIfIdle(Slot slot) {
        if (slot._running || slot._retryTask != null || slot._pending == null || _shutdown.get()) {
            return;
        }
        if (slot._consecutiveRetries >= MAX_CONSECUTIVE_RETRIES) {
            slot._consecutiveRetries = 0;
            slot._backoff.reset();
        }
        Trigger trigger = slot._pending;
        slot._pending = null;
        slot._running = true;
        runSlot(slot, trigger);
    }

    private void runSlot(Slot slot, Trigger trigger) {
        long generation = slot._generation;
        try {
            // Capture both identities before the first network call so removal invalidates this entire run.
            RunState state = new RunState(_storage.commitToken(slot._name), _storage.changeNumber(slot._name),
                    trigger._forceFullSync, generation);
            synchronize(slot, state).whenComplete((outcome, error) -> {
                if (error != null || outcome == null) {
                    outcome = failedOutcome(slot, error);
                }
                finish(slot, trigger, generation, outcome);
            });
        } catch (Throwable e) {
            finish(slot, trigger, generation, failedOutcome(slot, e));
        }
    }

    private Outcome failedOutcome(Slot slot, Throwable error) {
        if (_shutdown.get()) {
            return Outcome.success();
        }
        return Outcome.retry(null).withDiagnostics("sync", error == null ? "unknown" : error.getMessage(), null, error);
    }

    private CompletableFuture<Outcome> synchronize(Slot slot, RunState state) {
        if (!isRunCurrent(slot, state._generation)) {
            return CompletableFuture.completedFuture(Outcome.success());
        }
        return CompletableFuture.supplyAsync(() -> fetchDefinition(slot, state), _rfdExecutor)
                .thenCompose(rfd -> applyDefinition(slot, state, rfd));
    }

    private CompletableFuture<Outcome> applyDefinition(Slot slot, RunState state, RfdResult rfd) {
        if (rfd == null || rfd instanceof RfdResult.NotModified) {
            return CompletableFuture.completedFuture(Outcome.success());
        }
        if (rfd instanceof RfdResult.NotFound) {
            return CompletableFuture.completedFuture(Outcome.rfdNotFound());
        }
        if (rfd instanceof RfdResult.Forbidden) {
            return CompletableFuture.completedFuture(Outcome.retry(null).withDiagnostics("rfd", "http_403", 403, null));
        }
        if (rfd instanceof RfdResult.RetryableError) {
            RfdResult.RetryableError error = (RfdResult.RetryableError) rfd;
            return CompletableFuture.completedFuture(Outcome.retry(retryAfter(error.retryAfter()))
                    .withDiagnostics("rfd", error.reason(), error.statusCode(), error.cause()));
        }
        if (rfd instanceof RfdResult.Failure) {
            RfdResult.Failure failure = (RfdResult.Failure) rfd;
            return CompletableFuture.completedFuture(Outcome.terminal()
                    .withDiagnostics("rfd", failure.reason(), failure.statusCode(), failure.cause()));
        }
        if (rfd instanceof RfdResult.InvalidDefinition) {
            RfdResult.InvalidDefinition invalid = (RfdResult.InvalidDefinition) rfd;
            return CompletableFuture.completedFuture(Outcome.retry(null)
                    .withDiagnostics("rfd", invalid.reason(), null, invalid.cause()));
        }
        if (!(rfd instanceof RfdResult.Success)) {
            return CompletableFuture.completedFuture(Outcome.retry(null).withDiagnostics("rfd", "unexpected_result", null, null));
        }

        LargeSegmentDefinitionV2 definition = ((RfdResult.Success) rfd).definition();
        String validationError = definition == null ? "dto_malformed" : definition.validate();
        if (validationError != null) {
            return CompletableFuture.completedFuture(Outcome.retry(null).withDiagnostics("rfd", validationError, null, null));
        }
        if (LargeSegmentDefinitionV2.TYPE_EMPTY.equals(definition.type)) {
            if (!isRunCurrent(slot, state._generation)) {
                return CompletableFuture.completedFuture(Outcome.success());
            }
            Outcome capacity = sqlitePreflightOutcome(state, slot._name);
            if (capacity != null) {
                return CompletableFuture.completedFuture(capacity);
            }
            return CompletableFuture.completedFuture(fromApplyResult(slot,
                    _storage.setEmpty(state._commitToken, slot._name, state._startCn, definition.changeNumber)));
        }
        if (!LargeSegmentDefinitionV2.TYPE_NEW_DEFINITION.equals(definition.type)) {
            return CompletableFuture.completedFuture(Outcome.retry(null));
        }

        List<LargeSegmentDefinitionV2.File> chain = state._forceFullSync
                ? null
                : usableDeltaChain(definition, state._startCn);
        CompletableFuture<Outcome> outcome;
        if (chain != null) {
            outcome = CompletableFuture.supplyAsync(
                    () -> downloadAndApplyDelta(slot, state, definition.changeNumber, chain), _syncExecutor)
                    .thenCompose(deltaOutcome -> {
                        if (deltaOutcome._kind == OutcomeKind.SUCCESS || deltaOutcome._kind == OutcomeKind.STALE
                                || deltaOutcome._kind == OutcomeKind.CAPACITY || deltaOutcome._forceFullOnRetry) {
                            return CompletableFuture.completedFuture(deltaOutcome);
                        }
                        return CompletableFuture.supplyAsync(
                                () -> downloadAndApplySnapshot(slot, state, definition), _syncExecutor);
                    });
        } else {
            outcome = CompletableFuture.supplyAsync(
                    () -> downloadAndApplySnapshot(slot, state, definition), _syncExecutor);
        }
        return outcome.thenCompose(result -> {
            if (result._kind == OutcomeKind.CONTENT_NOT_FOUND && state._refetchAfterContentNotFound) {
                state._refetchAfterContentNotFound = false;
                return synchronize(slot, state);
            }
            return CompletableFuture.completedFuture(result);
        });
    }

    private RfdResult fetchDefinition(Slot slot, RunState state) {
        if (!isRunCurrent(slot, state._generation)) {
            return null;
        }
        return _rfdClient.fetch(slot._name, state._since);
    }

    private List<LargeSegmentDefinitionV2.File> usableDeltaChain(LargeSegmentDefinitionV2 definition, long startCn) {
        if (startCn < 0 || definition.deltas == null || definition.deltas.isEmpty()) {
            return null;
        }
        long expected = startCn;
        for (LargeSegmentDefinitionV2.File hop : definition.deltas) {
            if (!(hop instanceof LargeSegmentContentFile)) {
                return null;
            }
            LargeSegmentContentFile contentFile = (LargeSegmentContentFile) hop;
            if (contentFile.sourceChangeNumber() != expected) {
                return null;
            }
            expected = contentFile.targetChangeNumber();
        }
        return expected == definition.changeNumber ? definition.deltas : null;
    }

    private Outcome sqlitePreflightOutcome(RunState state, String name) {
        if (_storage instanceof SqliteArtifactStorage) {
            if (((SqliteArtifactStorage) _storage).isCapacityExceeded(state._commitToken, name)) {
                return Outcome.capacity().withDiagnostics("storage", "capacity_exceeded", null, null);
            }
            if (state._commitToken == null) {
                return Outcome.retry(null).withDiagnostics("storage", "storage_unavailable", null, null);
            }
        }
        return null;
    }

    private LargeSegmentContentResult downloadContent(Slot slot, RunState state,
                                                       LargeSegmentDefinitionV2.File file) {
        BooleanSupplier cancelled = () -> !isRunCurrent(slot, state._generation);
        if (_storage instanceof SqliteArtifactStorage) {
            SqliteArtifactStorage sqlite = (SqliteArtifactStorage) _storage;
            if (!sqlite.hasDiskSpace(slot._name, file)) {
                return new LargeSegmentContentResult.Failure("disk_full", null, new IOException("ENOSPC"));
            }
            if (sqlite.supportsTemporaryDownloads()) {
                try {
                    Path directory = sqlite.createDownloadDirectory(slot._name);
                    return _contentClient.downloadToDirectory(file, cancelled, directory);
                } catch (IOException e) {
                    if ("temporary_downloads_unsupported".equals(e.getMessage())) {
                        return _contentClient.download(file, cancelled);
                    }
                    if ("temporary_download_security".equals(e.getMessage())) {
                        return new LargeSegmentContentResult.Failure("local_io", null, e);
                    }
                    return new LargeSegmentContentResult.Failure("stream_error", null, e);
                } catch (RuntimeException e) {
                    return new LargeSegmentContentResult.Failure("stream_error", null, e);
                }
            }
        }
        return _contentClient.download(file, cancelled);
    }

    private Outcome downloadAndApplySnapshot(Slot slot, RunState state, LargeSegmentDefinitionV2 definition) {
        Outcome capacity = sqlitePreflightOutcome(state, slot._name);
        if (capacity != null) {
            return capacity;
        }
        if (_storage instanceof SqliteArtifactStorage
                && ((SqliteArtifactStorage) _storage).preferSqliteArtifact()
                && definition.snapshotAlternates != null) {
            for (LargeSegmentDefinitionV2.File candidate : definition.snapshotAlternates) {
                if (candidate == null || candidate.format != 3) {
                    continue;
                }
                LargeSegmentContentResult result = downloadContent(slot, state, candidate);
                String fallbackReason = contentDiagnostics(result);
                if (result instanceof LargeSegmentContentResult.Success) {
                    InputStream stream = ((LargeSegmentContentResult.Success) result).decompressingStream();
                    if (!isRunCurrent(slot, state._generation)) {
                        closeContentStream(slot._name, stream);
                        return Outcome.success();
                    }
                    LargeSegmentProducerStorage.ApplyResult adopted =
                            ((SqliteArtifactStorage) _storage).adoptFile(state._commitToken, slot._name,
                                    state._startCn, definition.changeNumber, candidate.keyCount, stream);
                    if (adopted instanceof LargeSegmentProducerStorage.Invalid
                            || adopted instanceof LargeSegmentProducerStorage.Error) {
                        fallbackReason = applyDiagnostics(adopted);
                    } else {
                        return fromSnapshotApplyResult(slot, adopted, "sqlite");
                    }
                }
                if (!isRunCurrent(slot, state._generation)) {
                    return Outcome.success();
                }
                LOG.debug("Large segment {} SQLite artifact could not be adopted ({}); using the text snapshot",
                        slot._name, fallbackReason);
            }
        }
        LargeSegmentDefinitionV2.File snapshot = definition.snapshot;
        if (snapshot == null) {
            return Outcome.retry(null);
        }
        if (!isRunCurrent(slot, state._generation)) {
            return Outcome.success();
        }
        boolean admitted = _storage.canAdmit(state._commitToken, slot._name, snapshot.keyCount);
        if (!admitted || !isRunCurrent(slot, state._generation)) {
            return Outcome.success();
        }
        LargeSegmentContentResult result = downloadContent(slot, state, snapshot);
        if (result instanceof LargeSegmentContentResult.Success) {
            InputStream stream = ((LargeSegmentContentResult.Success) result).decompressingStream();
            if (!isRunCurrent(slot, state._generation)) {
                closeContentStream(slot._name, stream);
                return Outcome.success();
            }
            return fromSnapshotApplyResult(slot, _storage.applySnapshot(state._commitToken, slot._name, state._startCn,
                    definition.changeNumber, snapshot.keyCount, stream));
        }
        return fromContentResult(slot, result, true);
    }

    private Outcome downloadAndApplyDelta(Slot slot, RunState state, long targetCn,
                                          List<LargeSegmentDefinitionV2.File> files) {
        if (!isRunCurrent(slot, state._generation)) {
            return Outcome.success();
        }
        if (_storage instanceof SqliteArtifactStorage
                && !((SqliteArtifactStorage) _storage).ensureFresh(slot._name)) {
            return Outcome.retryFull(null).withDiagnostics("storage", "stale_storage", null, null);
        }
        List<LargeSegmentProducerStorage.DeltaHop> hops = new ArrayList<>();
        boolean applied = false;
        try {
            for (LargeSegmentDefinitionV2.File file : files) {
                if (!isRunCurrent(slot, state._generation)) {
                    return Outcome.success();
                }
                LargeSegmentContentResult result = downloadContent(slot, state, file);
                if (!(result instanceof LargeSegmentContentResult.Success)) {
                    return fromContentResult(slot, result, false);
                }
                LargeSegmentContentFile fileWithChanges = (LargeSegmentContentFile) file;
                hops.add(new LargeSegmentProducerStorage.DeltaHop(fileWithChanges.sourceChangeNumber(),
                        fileWithChanges.targetChangeNumber(),
                        ((LargeSegmentContentResult.Success) result).decompressingStream()));
            }
            if (!isRunCurrent(slot, state._generation)) {
                return Outcome.success();
            }
            applied = true;
            LargeSegmentProducerStorage.ApplyResult applyResult = _storage.applyDeltaChain(
                    state._commitToken, slot._name, state._startCn, targetCn, hops);
            if (applyResult instanceof LargeSegmentProducerStorage.Invalid
                    || applyResult instanceof LargeSegmentProducerStorage.Error) {
                LOG.debug("Large segment {} delta could not be applied ({}); snapshot fallback remains available",
                        slot._name, applyDiagnostics(applyResult));
            }
            return fromApplyResult(slot, applyResult, "delta");
        } finally {
            if (!applied) {
                closeHops(slot._name, hops);
            }
        }
    }

    private static String applyDiagnostics(LargeSegmentProducerStorage.ApplyResult result) {
        if (result instanceof LargeSegmentProducerStorage.Invalid) {
            return ((LargeSegmentProducerStorage.Invalid) result).reason();
        }
        if (result instanceof LargeSegmentProducerStorage.Error) {
            LargeSegmentProducerStorage.Error error = (LargeSegmentProducerStorage.Error) result;
            return error.reason() + ",cause=" + causeType(error.cause());
        }
        return result.getClass().getSimpleName();
    }

    private static String contentDiagnostics(LargeSegmentContentResult result) {
        if (result instanceof LargeSegmentContentResult.Failure) {
            LargeSegmentContentResult.Failure failure = (LargeSegmentContentResult.Failure) result;
            return failure.reason() + ",status=" + failure.statusCode() + ",cause=" + causeType(failure.cause());
        }
        if (result instanceof LargeSegmentContentResult.RetryableError) {
            LargeSegmentContentResult.RetryableError error = (LargeSegmentContentResult.RetryableError) result;
            return error.reason() + ",status=" + error.statusCode() + ",cause=" + causeType(error.cause());
        }
        if (result instanceof LargeSegmentContentResult.CapacityExceeded) {
            LargeSegmentContentResult.CapacityExceeded exceeded = (LargeSegmentContentResult.CapacityExceeded) result;
            return "capacity_exceeded,size=" + exceeded.size() + ",limit=" + exceeded.limit();
        }
        return result.getClass().getSimpleName();
    }

    private static String causeType(Throwable cause) {
        return cause == null ? "none" : cause.getClass().getSimpleName();
    }

    private Outcome fromApplyResult(Slot slot, LargeSegmentProducerStorage.ApplyResult result) {
        return fromApplyResult(slot, result, null);
    }

    private Outcome fromApplyResult(Slot slot, LargeSegmentProducerStorage.ApplyResult result, String source) {
        if (result instanceof LargeSegmentProducerStorage.Committed) {
            LargeSegmentTelemetry.success(_telemetry);
            LargeSegmentProducerStorage.Committed committed = (LargeSegmentProducerStorage.Committed) result;
            if (source != null) {
                LOG.info("Large segment {} loaded at cn={} with {} keys from {}", slot._name,
                        committed.changeNumber(), committed.keys(), source);
            }
            return Outcome.success();
        }
        if (result instanceof LargeSegmentProducerStorage.CapacityExceeded) {
            return Outcome.success();
        }
        if (result instanceof LargeSegmentProducerStorage.StaleCommit) {
            return Outcome.stale();
        }
        if (result instanceof LargeSegmentProducerStorage.Invalid) {
            return Outcome.retry(null).withDiagnostics("storage",
                    ((LargeSegmentProducerStorage.Invalid) result).reason(), null, null);
        }
        if (result instanceof LargeSegmentProducerStorage.Error) {
            LargeSegmentProducerStorage.Error error = (LargeSegmentProducerStorage.Error) result;
            return Outcome.retry(null).withDiagnostics("storage", error.reason(), null, error.cause());
        }
        return Outcome.retry(null).withDiagnostics("storage", "apply_failed", null, null);
    }

    private Outcome fromSnapshotApplyResult(Slot slot, LargeSegmentProducerStorage.ApplyResult result) {
        return fromSnapshotApplyResult(slot, result, "snapshot");
    }

    private Outcome fromSnapshotApplyResult(Slot slot, LargeSegmentProducerStorage.ApplyResult result, String source) {
        if (result instanceof LargeSegmentProducerStorage.Invalid) {
            return Outcome.retryFull(null).withDiagnostics("snapshot",
                    ((LargeSegmentProducerStorage.Invalid) result).reason(), null, null);
        }
        if (result instanceof LargeSegmentProducerStorage.Error) {
            LargeSegmentProducerStorage.Error error = (LargeSegmentProducerStorage.Error) result;
            return Outcome.retryFull(null).withDiagnostics("snapshot", error.reason(), null, error.cause());
        }
        return fromApplyResult(slot, result, source);
    }

    private Outcome fromContentResult(Slot slot, LargeSegmentContentResult result, boolean forceFullOnRetry) {
        if (result instanceof LargeSegmentContentResult.NotFound) {
            return Outcome.contentNotFound();
        }
        if (result instanceof LargeSegmentContentResult.Forbidden) {
            return Outcome.retry(null).withDiagnostics("content", "http_403", 403, null);
        }
        if (result instanceof LargeSegmentContentResult.Cancelled) {
            return Outcome.success();
        }
        if (result instanceof LargeSegmentContentResult.CapacityExceeded) {
            LargeSegmentContentResult.CapacityExceeded capacity = (LargeSegmentContentResult.CapacityExceeded) result;
            return Outcome.capacity().withDiagnostics("content",
                    "capacity_exceeded size=" + capacity.size() + " limit=" + capacity.limit(), null, null);
        }
        if (result instanceof LargeSegmentContentResult.RetryableError) {
            LargeSegmentContentResult.RetryableError error = (LargeSegmentContentResult.RetryableError) result;
            Outcome outcome = forceFullOnRetry
                    ? Outcome.retryFull(retryAfter(error.retryAfter()))
                    : Outcome.retry(retryAfter(error.retryAfter()));
            return outcome.withDiagnostics("content", error.reason(), error.statusCode(), error.cause());
        }
        if (result instanceof LargeSegmentContentResult.Failure
                && ((LargeSegmentContentResult.Failure) result).statusCode() != null) {
            if (!forceFullOnRetry) {
                LOG.debug("Large segment {} delta fetch failed with HTTP {}; falling back to a snapshot", slot._name,
                        ((LargeSegmentContentResult.Failure) result).statusCode());
            }
            LargeSegmentContentResult.Failure failure = (LargeSegmentContentResult.Failure) result;
            return Outcome.terminal().withDiagnostics("content", failure.reason(), failure.statusCode(), failure.cause());
        }
        LargeSegmentContentResult.Failure failure = (LargeSegmentContentResult.Failure) result;
        if (isConfigurationFailure(failure.reason())) {
            return Outcome.terminal().withDiagnostics("content", failure.reason(), failure.statusCode(), failure.cause());
        }
        Outcome outcome = forceFullOnRetry ? Outcome.retryFull(null) : Outcome.retry(null);
        return outcome.withDiagnostics("content", failure.reason(), failure.statusCode(), failure.cause());
    }

    private static boolean isConfigurationFailure(String reason) {
        return "http_client_missing".equals(reason) || "token_source_missing".equals(reason);
    }

    private void finish(Slot slot, Trigger trigger, long generation, Outcome outcome) {
        try {
            finishInternal(slot, trigger, generation, outcome);
        } finally {
            synchronized (_lifecycleLock) {
                updateInitialReadiness();
            }
        }
    }

    private void finishInternal(Slot slot, Trigger trigger, long generation, Outcome outcome) {
        if (outcome._kind == OutcomeKind.STALE) {
            LOG.debug("Large segment {} changed while applying a generation; triggering a fresh sync", slot._name);
            synchronized (slot._lock) {
                slot._pending = merge(slot._pending, new Trigger(trigger._targetCn, true));
            }
            outcome = Outcome.success();
        }
        synchronized (slot._lock) {
            slot._running = false;
            if (slot._generation != generation) {
                if (slot._cancelled) {
                    if (!_shutdown.get()) {
                        _storage.remove(slot._name);
                        _slots.remove(slot._name, slot);
                    }
                } else if (!_shutdown.get()) {
                    startSlotIfIdle(slot);
                }
                return;
            }
            logForbiddenOutcome(slot, outcome);
            if (_shutdown.get()) {
                return;
            }
            if (slot._cancelled) {
                _storage.remove(slot._name);
                _slots.remove(slot._name, slot);
                return;
            }
            if (outcome._kind == OutcomeKind.TERMINAL || outcome._kind == OutcomeKind.CAPACITY) {
                logTerminalOutcome(slot, outcome);
                startSlotIfIdle(slot);
                return;
            }
            if (outcome._kind == OutcomeKind.SUCCESS) {
                slot._lastForbiddenDiagnostic = null;
                slot._lastTerminalDiagnostic = null;
                slot._consecutiveRetries = 0;
                slot._backoff.reset();
                _notFoundLogged.remove(slot._name);
                long localCn = _storage.changeNumber(slot._name);
                if (slot._pending != null && !slot._pending._forceFullSync
                        && slot._pending._targetCn <= localCn) {
                    slot._pending = null;
                }
                startSlotIfIdle(slot);
                return;
            }

            long delayMs = _pollingIntervalMs;
            slot._consecutiveRetries++;
            if (slot._consecutiveRetries >= MAX_CONSECUTIVE_RETRIES) {
                if (slot._pending != null) {
                    LOG.error("Large segment {} reached {} consecutive failures; starting queued trigger; "
                                    + "last operation={}, reason={}, status={}, causeTypes={}", slot._name,
                            MAX_CONSECUTIVE_RETRIES, outcome._operation, outcome._reason, outcome._statusCode,
                            safeCauseTypes(outcome._cause));
                    startSlotIfIdle(slot);
                } else {
                    LOG.error("Large segment {} reached {} consecutive failures; pausing retries until the next trigger; "
                                    + "last operation={}, reason={}, status={}, causeTypes={}", slot._name,
                            MAX_CONSECUTIVE_RETRIES, outcome._operation, outcome._reason, outcome._statusCode,
                            safeCauseTypes(outcome._cause));
                }
                return;
            }
            if (outcome._kind == OutcomeKind.RFD_NOT_FOUND) {
                delayMs = Math.min(_pollingIntervalMs, _jitter.applyAsLong(slot._backoff.interval()));
                if (_notFoundLogged.add(slot._name)) {
                    LOG.warn("Large segment {} definition was not found; retrying with backoff up to the polling cadence",
                            slot._name);
                }
            } else {
                long backoffDelay = _jitter.applyAsLong(slot._backoff.interval());
                delayMs = outcome._retryAfterMs == null
                        ? backoffDelay
                        : boundedRetryDelay(outcome._retryAfterMs, backoffDelay);
            }
            slot._pending = merge(slot._pending,
                    new Trigger(trigger._targetCn, trigger._forceFullSync || outcome._forceFullOnRetry));
            if (slot._retryTask == null) {
                slot._retryTask = _pollExecutor.schedule(() -> retry(slot), delayMs, TimeUnit.MILLISECONDS);
            }
        }
    }

    private void logForbiddenOutcome(Slot slot, Outcome outcome) {
        if (outcome._statusCode == null || outcome._statusCode != 403) {
            return;
        }
        String diagnostic = outcome._operation + "|" + outcome._reason;
        if (diagnostic.equals(slot._lastForbiddenDiagnostic)) {
            return;
        }
        slot._lastForbiddenDiagnostic = diagnostic;
        LOG.error("Large segment {} {} request was forbidden", slot._name, outcome._operation);
    }

    private void logTerminalOutcome(Slot slot, Outcome outcome) {
        String diagnostic = outcome._operation + "|" + outcome._reason + "|" + outcome._statusCode;
        if (diagnostic.equals(slot._lastTerminalDiagnostic)) {
            return;
        }
        slot._lastTerminalDiagnostic = diagnostic;
        LOG.error("Large segment {} terminal {} failure: reason={}, status={}, causeTypes={}", slot._name,
                outcome._operation, outcome._reason, outcome._statusCode, safeCauseTypes(outcome._cause));
    }

    private void retry(Slot slot) {
        synchronized (slot._lock) {
            slot._retryTask = null;
            if (!slot._cancelled && !_shutdown.get()) {
                startSlotIfIdle(slot);
            }
        }
    }

    private void cancelAndRemove(String name) {
        _notFoundLogged.remove(name);
        Slot slot = _slots.get(name);
        if (slot == null) {
            _storage.remove(name);
            return;
        }
        synchronized (slot._lock) {
            slot._generation++;
            slot._cancelled = true;
            slot._pending = null;
            if (slot._retryTask != null) {
                slot._retryTask.cancel(false);
                slot._retryTask = null;
            }
            if (slot._pushTask != null) {
                slot._pushTask.cancel(false);
                slot._pushTask = null;
            }
            slot._pushChangeNumber = 0;
            slot._pushToken++;
            _storage.remove(name);
            if (!slot._running) {
                _slots.remove(name, slot);
            }
        }
    }

    private boolean isRunCurrent(Slot slot, long generation) {
        return !slot._cancelled && slot._generation == generation && !_shutdown.get();
    }

    private static void closeContentStream(String name, InputStream stream) {
        try (InputStream input = stream) {
            // The stale generation was not handed to storage, so this run still owns the stream.
        } catch (IOException e) {
            LOG.warn("Error closing stale large segment {} content stream", name, e);
        }
    }

    private static void closeHops(String name, List<LargeSegmentProducerStorage.DeltaHop> hops) {
        for (LargeSegmentProducerStorage.DeltaHop hop : hops) {
            try (InputStream stream = hop.stream()) {
                // Closing each unhanded stream is required before snapshot fallback.
            } catch (IOException e) {
                LOG.warn("Error closing large segment {} delta stream {} -> {}", name, hop.sc(), hop.tc(), e);
            }
        }
    }

    static ThreadFactory defaultThreadFactory() {
        return namedDaemonThreadFactory(null);
    }

    static ThreadFactory namedDaemonThreadFactory(ThreadFactory threadFactory) {
        ThreadFactoryBuilder builder = new ThreadFactoryBuilder().setDaemon(true).setNameFormat("split-large-segment-%d");
        if (threadFactory != null) {
            builder.setThreadFactory(threadFactory);
        }
        return builder.build();
    }

    private static Trigger merge(Trigger current, Trigger next) {
        if (current == null) {
            return next;
        }
        if (next._targetCn > current._targetCn
                || (next._targetCn == current._targetCn && next._forceFullSync && !current._forceFullSync)) {
            return next;
        }
        return current;
    }

    static String safeCauseTypes(Throwable cause) {
        if (cause == null) {
            return "none";
        }
        StringBuilder types = new StringBuilder();
        Throwable current = cause;
        for (int depth = 0; current != null && depth < 3; depth++) {
            if (types.length() > 0) {
                types.append(',');
            }
            types.append(current.getClass().getSimpleName());
            current = current.getCause();
        }
        return types.toString();
    }

    /** Bounds Retry-After to 1 second through 5 minutes and never below the jittered backoff. */
    static long boundedRetryDelay(long retryAfterMs, long backoffDelayMs) {
        return Math.max(BACKOFF_BASE_MS, Math.min(BACKOFF_MAX_MS, Math.max(retryAfterMs, backoffDelayMs)));
    }

    // The random lower bound is 1 ms; boundedRetryDelay applies the 1 second Retry-After floor.
    private static long fullJitter(long upperBoundMs) {
        return upperBoundMs <= 0 ? 0 : 1 + ThreadLocalRandom.current().nextLong(upperBoundMs);
    }

    private static Long retryAfter(RetryAfter retryAfter) {
        return retryAfter == null || retryAfter.delaySeconds() == null
                ? null
                : TimeUnit.SECONDS.toMillis(retryAfter.delaySeconds());
    }

    @FunctionalInterface
    interface ContentDownloader {
        LargeSegmentContentResult download(LargeSegmentDefinitionV2.File file, BooleanSupplier cancelled);

        default LargeSegmentContentResult downloadToDirectory(LargeSegmentDefinitionV2.File file,
                                                              BooleanSupplier cancelled, Path directory) {
            return download(file, cancelled);
        }
    }

    private enum OutcomeKind {
        SUCCESS,
        RETRY,
        RFD_NOT_FOUND,
        CONTENT_NOT_FOUND,
        TERMINAL,
        CAPACITY,
        STALE
    }

    private static final class Outcome {
        private final OutcomeKind _kind;
        private final Long _retryAfterMs;
        private final boolean _forceFullOnRetry;
        private final String _operation;
        private final String _reason;
        private final Integer _statusCode;
        private final Throwable _cause;

        private Outcome(OutcomeKind kind, Long retryAfterMs) {
            this(kind, retryAfterMs, false);
        }

        private Outcome(OutcomeKind kind, Long retryAfterMs, boolean forceFullOnRetry) {
            this(kind, retryAfterMs, forceFullOnRetry, null, null, null, null);
        }

        private Outcome(OutcomeKind kind, Long retryAfterMs, boolean forceFullOnRetry,
                        String operation, String reason, Integer statusCode, Throwable cause) {
            _kind = kind;
            _retryAfterMs = retryAfterMs;
            _forceFullOnRetry = forceFullOnRetry;
            _operation = operation;
            _reason = reason;
            _statusCode = statusCode;
            _cause = cause;
        }

        Outcome withDiagnostics(String operation, String reason, Integer statusCode, Throwable cause) {
            return new Outcome(_kind, _retryAfterMs, _forceFullOnRetry, operation, reason, statusCode, cause);
        }

        static Outcome success() {
            return new Outcome(OutcomeKind.SUCCESS, null);
        }

        static Outcome retry(Long retryAfterMs) {
            return new Outcome(OutcomeKind.RETRY, retryAfterMs);
        }

        static Outcome retryFull(Long retryAfterMs) {
            return new Outcome(OutcomeKind.RETRY, retryAfterMs, true);
        }

        static Outcome rfdNotFound() {
            return new Outcome(OutcomeKind.RFD_NOT_FOUND, null).withDiagnostics("rfd", "http_404", 404, null);
        }

        static Outcome contentNotFound() {
            return new Outcome(OutcomeKind.CONTENT_NOT_FOUND, null).withDiagnostics("content", "http_404", 404, null);
        }

        static Outcome terminal() {
            return new Outcome(OutcomeKind.TERMINAL, null);
        }

        static Outcome capacity() {
            return new Outcome(OutcomeKind.CAPACITY, null);
        }

        static Outcome stale() {
            return new Outcome(OutcomeKind.STALE, null);
        }
    }

    private static final class RunState {
        private final LargeSegmentProducerStorage.CommitToken _commitToken;
        private final long _startCn;
        private final Long _since;
        private final boolean _forceFullSync;
        private final long _generation;
        private boolean _refetchAfterContentNotFound = true;

        RunState(LargeSegmentProducerStorage.CommitToken commitToken, long startCn,
                 boolean forceFullSync, long generation) {
            _commitToken = commitToken;
            _startCn = startCn;
            _since = forceFullSync || startCn < 0 ? null : startCn;
            _forceFullSync = forceFullSync;
            _generation = generation;
        }
    }

    private static final class Trigger {
        private final long _targetCn;
        private final boolean _forceFullSync;

        Trigger(long targetCn, boolean forceFullSync) {
            _targetCn = targetCn;
            _forceFullSync = forceFullSync;
        }
    }

    private static final class Slot {
        private final String _name;
        private final Object _lock = new Object();
        private final Backoff _backoff = new Backoff(BACKOFF_BASE_MS, BACKOFF_MAX_MS);
        private boolean _running;
        private int _consecutiveRetries;
        private volatile long _generation;
        private volatile boolean _cancelled;
        private String _lastForbiddenDiagnostic;
        private String _lastTerminalDiagnostic;
        private Trigger _pending;
        private ScheduledFuture<?> _retryTask;
        private ScheduledFuture<?> _pushTask;
        private long _pushChangeNumber;
        private long _pushToken;

        Slot(String name) {
            _name = name;
        }
    }
}
