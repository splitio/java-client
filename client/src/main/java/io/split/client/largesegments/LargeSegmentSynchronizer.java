package io.split.client.largesegments;

import com.google.common.util.concurrent.ThreadFactoryBuilder;
import io.split.client.dtos.LargeSegmentDefinitionV2;
import io.split.engine.common.Backoff;
import io.split.storages.LargeSegmentProducerStorage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongUnaryOperator;

/** Coordinates bounded asynchronous large-segment synchronization and lifecycle. */
public final class LargeSegmentSynchronizer {
    private static final Logger LOG = LoggerFactory.getLogger(LargeSegmentSynchronizer.class);
    private static final long UNKNOWN_TARGET_CN = Long.MIN_VALUE;
    private static final long BACKOFF_BASE_MS = 1000;
    private static final long BACKOFF_MAX_MS = TimeUnit.MINUTES.toMillis(5);
    private static final int MAX_CONSECUTIVE_RETRIES = 10;

    private final LargeSegmentProducerStorage _storage;
    private final LargeSegmentRfdClient _rfdClient;
    private final LargeSegmentContentClient _contentClient;
    private final LargeSegmentHttpClient _httpClient;
    private final Semaphore _fetchPermits;
    private final Semaphore _syncPermits;
    private final ExecutorService _executor;
    private final ScheduledExecutorService _pollExecutor;
    private final long _pollingIntervalMs;
    private final LongUnaryOperator _jitter;
    private final ConcurrentHashMap<String, Slot> _slots = new ConcurrentHashMap<>();
    private final Set<String> _notFoundLogged = ConcurrentHashMap.newKeySet();
    private final Object _lifecycleLock = new Object();
    private final AtomicBoolean _shutdown = new AtomicBoolean();
    private final AtomicBoolean _polling = new AtomicBoolean();
    private Set<String> _references = Collections.emptySet();
    private boolean _referencesInitialized;
    private ScheduledFuture<?> _pollingTask;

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

    LargeSegmentSynchronizer(LargeSegmentProducerStorage storage,
                             LargeSegmentRfdClient rfdClient,
                             LargeSegmentContentClient contentClient,
                             LargeSegmentHttpClient httpClient,
                             int maxConcurrentSyncs,
                             int maxConcurrentFetches,
                             long pollingIntervalMs,
                             ThreadFactory threadFactory,
                             LongUnaryOperator jitter) {
        _storage = storage;
        _rfdClient = rfdClient;
        _contentClient = contentClient;
        _httpClient = httpClient;
        int syncLimit = Math.max(1, maxConcurrentSyncs);
        int fetchLimit = Math.max(1, maxConcurrentFetches);
        long intervalMs = Math.max(1, pollingIntervalMs);
        if (syncLimit != maxConcurrentSyncs || fetchLimit != maxConcurrentFetches || intervalMs != pollingIntervalMs) {
            LOG.warn("Large segment concurrency and polling limits were clamped to safe minimum values");
        }
        _fetchPermits = new Semaphore(fetchLimit);
        _syncPermits = new Semaphore(syncLimit);
        ThreadFactory actualThreadFactory = threadFactory == null ? defaultThreadFactory() : threadFactory;
        _executor = Executors.newFixedThreadPool(syncLimit + fetchLimit, actualThreadFactory);
        _pollExecutor = Executors.newSingleThreadScheduledExecutor(actualThreadFactory);
        _pollingIntervalMs = intervalMs;
        _jitter = jitter;
    }

    /** Applies added and removed flag/RBS references without blocking the caller. */
    public void onDefinitionsChanged(Set<String> referencedNames) {
        if (referencedNames == null) {
            LOG.warn("Ignoring a null large-segment reference set");
            return;
        }
        Set<String> references = new HashSet<>(referencedNames);
        if (references.remove(null)) {
            LOG.warn("Ignoring a null large-segment name");
        }
        Set<String> added;
        Set<String> removed;
        synchronized (_lifecycleLock) {
            added = new HashSet<>(references);
            added.removeAll(_references);
            removed = new HashSet<>(_references);
            removed.removeAll(references);
            if (!_referencesInitialized) {
                removed.clear();
                _referencesInitialized = true;
            }
            _references = Collections.unmodifiableSet(references);
            for (String name : added) {
                trigger(name, UNKNOWN_TARGET_CN, true);
            }
            for (String name : removed) {
                cancelAndRemove(name);
            }
        }
    }

    /** Triggers a conditional synchronization of every currently referenced segment. */
    public void sweep() {
        if (_shutdown.get()) {
            return;
        }
        for (String name : references()) {
            triggerIfReferenced(name);
        }
    }

    private void triggerIfReferenced(String name) {
        synchronized (_lifecycleLock) {
            if (!_shutdown.get() && _references.contains(name)) {
                trigger(name, UNKNOWN_TARGET_CN, false);
            }
        }
    }

    /** Sweeps references after a token refresh only while polling is active. */
    public void onTokenRefresh() {
        if (_polling.get()) {
            sweep();
        }
    }

    /** Marks a segment corrupt and schedules a full snapshot without a since parameter. */
    public void onCorrupt(String name) {
        if (_shutdown.get()) {
            return;
        }
        _storage.markCorrupt(name);
        trigger(name, UNKNOWN_TARGET_CN, true);
    }

    /** Starts staggered periodic synchronization with an immediate first sweep. */
    public void startPolling() {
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
        if (!_shutdown.compareAndSet(false, true)) {
            return;
        }
        stopPolling();
        for (Slot slot : _slots.values()) {
            synchronized (slot._lock) {
                slot._cancelled = true;
                slot._pending = null;
                if (slot._retryTask != null) {
                    slot._retryTask.cancel(false);
                    slot._retryTask = null;
                }
            }
        }
        _executor.shutdownNow();
        _pollExecutor.shutdownNow();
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
        Slot slot = _slots.computeIfAbsent(name, Slot::new);
        synchronized (slot._lock) {
            if (slot._cancelled) {
                if (!slot._running) {
                    return;
                }
                slot._cancelled = false;
            }
            slot._pending = merge(slot._pending, new Trigger(targetCn, forceFullSync));
            startSlotIfIdle(slot);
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
        _executor.submit(() -> runSlot(slot, trigger));
    }

    private void runSlot(Slot slot, Trigger trigger) {
        Outcome outcome = Outcome.retry(null);
        try {
            outcome = synchronize(slot, trigger._forceFullSync);
        } catch (Throwable e) {
            if (_shutdown.get()) {
                outcome = Outcome.success();
            } else {
                LOG.error("Large segment {} sync failed unexpectedly", slot._name, e);
                outcome = Outcome.retry(null);
            }
        } finally {
            finish(slot, trigger, outcome);
        }
    }

    private Outcome synchronize(Slot slot, boolean forceFullSync) {
        long startCn = _storage.changeNumber(slot._name);
        Long since = forceFullSync || startCn < 0 ? null : startCn;
        boolean refetchAfterContentNotFound = true;
        while (true) {
            if (slot._cancelled || _shutdown.get()) {
                return Outcome.success();
            }
            RfdResult rfd = fetchDefinition(slot, since);
            if (rfd == null) {
                return Outcome.success();
            }
            if (rfd instanceof RfdResult.NotModified) {
                return Outcome.success();
            }
            if (rfd instanceof RfdResult.NotFound) {
                return Outcome.rfdNotFound();
            }
            if (rfd instanceof RfdResult.Forbidden) {
                LOG.error("Large segment {} definition fetch was forbidden", slot._name);
                return Outcome.retry(null);
            }
            if (rfd instanceof RfdResult.RetryableError) {
                return Outcome.retry(retryAfter(((RfdResult.RetryableError) rfd).retryAfter()));
            }
            if (!(rfd instanceof RfdResult.Success)) {
                return Outcome.retry(null);
            }

            LargeSegmentDefinitionV2 definition = ((RfdResult.Success) rfd).definition();
            if (definition == null || definition.validate() != null) {
                return Outcome.retry(null);
            }
            if (LargeSegmentDefinitionV2.TYPE_EMPTY.equals(definition.type)) {
                return fromApplyResult(slot, _storage.setEmpty(slot._name, startCn, definition.changeNumber));
            }
            if (!LargeSegmentDefinitionV2.TYPE_NEW_DEFINITION.equals(definition.type)) {
                return Outcome.retry(null);
            }

            List<LargeSegmentDefinitionV2.File> chain = forceFullSync ? null : usableDeltaChain(definition, startCn);
            Outcome outcome;
            if (chain != null) {
                outcome = downloadAndApplyDelta(slot, startCn, definition.changeNumber, chain);
                if (outcome._kind == OutcomeKind.SUCCESS || outcome._kind == OutcomeKind.STALE) {
                    return outcome;
                }
            }
            outcome = downloadAndApplySnapshot(slot, startCn, definition);
            if (outcome._kind == OutcomeKind.CONTENT_NOT_FOUND && refetchAfterContentNotFound) {
                refetchAfterContentNotFound = false;
                continue;
            }
            return outcome;
        }
    }

    private RfdResult fetchDefinition(Slot slot, Long since) {
        _fetchPermits.acquireUninterruptibly();
        try {
            if (slot._cancelled || _shutdown.get()) {
                return null;
            }
            return _rfdClient.fetch(slot._name, since);
        } finally {
            _fetchPermits.release();
        }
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

    private Outcome downloadAndApplySnapshot(Slot slot, long startCn, LargeSegmentDefinitionV2 definition) {
        LargeSegmentDefinitionV2.File snapshot = definition.snapshot;
        if (snapshot == null) {
            return Outcome.retry(null);
        }
        if (slot._cancelled || _shutdown.get()) {
            return Outcome.success();
        }
        if (!_storage.canAdmit(slot._name, snapshot.keyCount)) {
            return Outcome.success();
        }
        _syncPermits.acquireUninterruptibly();
        try {
            if (slot._cancelled || _shutdown.get()) {
                return Outcome.success();
            }
            LargeSegmentContentResult result = _contentClient.download(snapshot, () -> slot._cancelled || _shutdown.get());
            if (result instanceof LargeSegmentContentResult.Success) {
                return fromSnapshotApplyResult(slot, _storage.applySnapshot(slot._name, startCn, definition.changeNumber,
                        snapshot.keyCount, ((LargeSegmentContentResult.Success) result).decompressingStream()));
            }
            return fromContentResult(result, true);
        } finally {
            _syncPermits.release();
        }
    }

    private Outcome downloadAndApplyDelta(Slot slot, long startCn, long targetCn,
                                          List<LargeSegmentDefinitionV2.File> files) {
        _syncPermits.acquireUninterruptibly();
        List<LargeSegmentProducerStorage.DeltaHop> hops = new ArrayList<>();
        boolean applied = false;
        try {
            for (LargeSegmentDefinitionV2.File file : files) {
                if (slot._cancelled || _shutdown.get()) {
                    return Outcome.success();
                }
                LargeSegmentContentResult result = _contentClient.download(file, () -> slot._cancelled || _shutdown.get());
                if (!(result instanceof LargeSegmentContentResult.Success)) {
                    return fromContentResult(result, false);
                }
                LargeSegmentContentFile fileWithChanges = (LargeSegmentContentFile) file;
                hops.add(new LargeSegmentProducerStorage.DeltaHop(fileWithChanges.sourceChangeNumber(),
                        fileWithChanges.targetChangeNumber(),
                        ((LargeSegmentContentResult.Success) result).decompressingStream()));
            }
            applied = true;
            return fromApplyResult(slot, _storage.applyDeltaChain(slot._name, startCn, targetCn, hops));
        } finally {
            if (!applied) {
                closeHops(slot._name, hops);
            }
            _syncPermits.release();
        }
    }

    private Outcome fromApplyResult(Slot slot, LargeSegmentProducerStorage.ApplyResult result) {
        if (result instanceof LargeSegmentProducerStorage.Committed) {
            return Outcome.success();
        }
        if (result instanceof LargeSegmentProducerStorage.CapacityExceeded) {
            return Outcome.success();
        }
        if (result instanceof LargeSegmentProducerStorage.StaleCommit) {
            return Outcome.stale();
        }
        return Outcome.retry(null);
    }

    private Outcome fromSnapshotApplyResult(Slot slot, LargeSegmentProducerStorage.ApplyResult result) {
        if (result instanceof LargeSegmentProducerStorage.Invalid || result instanceof LargeSegmentProducerStorage.Error) {
            return Outcome.retryFull(null);
        }
        return fromApplyResult(slot, result);
    }

    private Outcome fromContentResult(LargeSegmentContentResult result, boolean forceFullOnRetry) {
        if (result instanceof LargeSegmentContentResult.NotFound) {
            return Outcome.contentNotFound();
        }
        if (result instanceof LargeSegmentContentResult.Forbidden) {
            LOG.error("Large segment content fetch was forbidden");
            return Outcome.retry(null);
        }
        if (result instanceof LargeSegmentContentResult.Cancelled
                || result instanceof LargeSegmentContentResult.CapacityExceeded) {
            return Outcome.success();
        }
        if (result instanceof LargeSegmentContentResult.RetryableError) {
            return forceFullOnRetry
                    ? Outcome.retryFull(retryAfter(((LargeSegmentContentResult.RetryableError) result).retryAfter()))
                    : Outcome.retry(retryAfter(((LargeSegmentContentResult.RetryableError) result).retryAfter()));
        }
        if (result instanceof LargeSegmentContentResult.Failure
                && ((LargeSegmentContentResult.Failure) result).statusCode() != null) {
            LOG.error("Large segment content fetch failed terminally with HTTP {}",
                    ((LargeSegmentContentResult.Failure) result).statusCode());
            return Outcome.success();
        }
        return forceFullOnRetry ? Outcome.retryFull(null) : Outcome.retry(null);
    }

    private void finish(Slot slot, Trigger trigger, Outcome outcome) {
        if (outcome._kind == OutcomeKind.STALE) {
            LOG.error("Large segment {} changed while applying a generation; triggering a fresh sync", slot._name);
            synchronized (slot._lock) {
                slot._pending = merge(slot._pending, new Trigger(trigger._targetCn, true));
            }
            outcome = Outcome.success();
        }
        synchronized (slot._lock) {
            slot._running = false;
            if (slot._cancelled) {
                _storage.remove(slot._name);
                _slots.remove(slot._name, slot);
                return;
            }
            if (_shutdown.get()) {
                return;
            }
            if (outcome._kind == OutcomeKind.SUCCESS) {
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

            slot._consecutiveRetries++;
            if (slot._consecutiveRetries >= MAX_CONSECUTIVE_RETRIES) {
                slot._pending = null;
                LOG.error("Large segment {} reached {} consecutive failures; pausing retries until the next trigger",
                        slot._name, MAX_CONSECUTIVE_RETRIES);
                return;
            }

            long delayMs;
            if (outcome._kind == OutcomeKind.RFD_NOT_FOUND) {
                if (_notFoundLogged.add(slot._name)) {
                    LOG.warn("Large segment {} definition was not found; retrying at the polling cadence", slot._name);
                }
                delayMs = _pollingIntervalMs;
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
            slot._cancelled = true;
            slot._pending = null;
            if (slot._retryTask != null) {
                slot._retryTask.cancel(false);
                slot._retryTask = null;
            }
            _storage.remove(name);
            if (!slot._running) {
                _slots.remove(name, slot);
            }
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
        return new ThreadFactoryBuilder().setDaemon(true).setNameFormat("split-large-segment-%d").build();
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

    static long boundedRetryDelay(long retryAfterMs, long backoffDelayMs) {
        return Math.max(BACKOFF_BASE_MS, Math.min(BACKOFF_MAX_MS, Math.max(retryAfterMs, backoffDelayMs)));
    }

    private static long fullJitter(long upperBoundMs) {
        return upperBoundMs <= 0 ? 0 : 1 + ThreadLocalRandom.current().nextLong(upperBoundMs);
    }

    private static Long retryAfter(RetryAfter retryAfter) {
        return retryAfter == null || retryAfter.delaySeconds() == null
                ? null
                : TimeUnit.SECONDS.toMillis(retryAfter.delaySeconds());
    }

    private enum OutcomeKind {
        SUCCESS,
        RETRY,
        RFD_NOT_FOUND,
        CONTENT_NOT_FOUND,
        STALE
    }

    private static final class Outcome {
        private final OutcomeKind _kind;
        private final Long _retryAfterMs;
        private final boolean _forceFullOnRetry;

        private Outcome(OutcomeKind kind, Long retryAfterMs) {
            this(kind, retryAfterMs, false);
        }

        private Outcome(OutcomeKind kind, Long retryAfterMs, boolean forceFullOnRetry) {
            _kind = kind;
            _retryAfterMs = retryAfterMs;
            _forceFullOnRetry = forceFullOnRetry;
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
            return new Outcome(OutcomeKind.RFD_NOT_FOUND, null);
        }

        static Outcome contentNotFound() {
            return new Outcome(OutcomeKind.CONTENT_NOT_FOUND, null);
        }

        static Outcome stale() {
            return new Outcome(OutcomeKind.STALE, null);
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
        private volatile boolean _cancelled;
        private Trigger _pending;
        private ScheduledFuture<?> _retryTask;

        Slot(String name) {
            _name = name;
        }
    }
}
