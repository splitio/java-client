package io.split.client.largesegments;

import io.split.auth.Grant;
import io.split.auth.TokenSource;
import io.split.storages.LargeSegmentConsumerStorage;
import io.split.storages.LargeSegmentProducerStorage;
import io.split.telemetry.storage.TelemetryRuntimeProducer;
import io.split.storages.memory.InMemoryLargeSegmentStorage;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.log4j.Level;
import org.apache.log4j.Logger;
import org.apache.log4j.SimpleLayout;
import org.apache.log4j.WriterAppender;
import org.junit.Assert;
import org.junit.Test;
import org.mockito.Mockito;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.LongUnaryOperator;
import java.util.function.Supplier;

/** Tests for {@link LargeSegmentSynchronizer}. */
public class LargeSegmentSynchronizerTest {
    private static final long TIMEOUT_MS = 5000;

    /** Covers coalescesTenTriggersIntoOneRfdAndOneCommit. */
    @Test
    public void coalescesTenTriggersIntoOneRfdAndOneCommit() throws Exception {
        try (Fixture fixture = new Fixture(10000)) {
            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinition(fixture, 1, "/snapshot", 1))
                    .setHeadersDelay(200, TimeUnit.MILLISECONDS));
            fixture.server.enqueue(new MockResponse().setBody("a\n"));

            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            for (int i = 0; i < 10; i++) {
                fixture.synchronizer.sweep();
            }

            await(() -> fixture.storage.contains("seg", "a").state() == LargeSegmentConsumerStorage.State.VALID);
            Thread.sleep(300);
            Assert.assertEquals(2, fixture.server.getRequestCount());
            Assert.assertEquals(1, fixture.storage.changeNumber("seg"));
        }
    }

    /** Covers commitTokenIsCapturedBeforeFirstRfdRequest. */
    @Test
    public void commitTokenIsCapturedBeforeFirstRfdRequest() throws Exception {
        InMemoryLargeSegmentStorage spy = Mockito.spy(new InMemoryLargeSegmentStorage(1));
        List<String> events = new CopyOnWriteArrayList<>();
        Mockito.doAnswer(invocation -> {
            events.add("commitToken");
            return invocation.callRealMethod();
        }).when(spy).commitToken("seg");
        try (Fixture fixture = new Fixture(10000, spy)) {
            fixture.server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    events.add("rfd");
                    return new MockResponse().setResponseCode(304);
                }
            });
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> events.size() >= 2);
            Assert.assertEquals(Arrays.asList("commitToken", "rfd"), events);
        }
    }

    /** Covers deltaFailureFallsBackToSnapshotAndBrokenChainIsSkipped. */
    @Test
    public void deltaFailureFallsBackToSnapshotAndBrokenChainIsSkipped() throws Exception {
        try (Fixture fixture = new Fixture(10000)) {
            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinition(fixture, 5, "/snapshot5", 1)));
            fixture.server.enqueue(new MockResponse().setBody("a\n"));
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.storage.changeNumber("seg") == 5);

            fixture.server.enqueue(new MockResponse().setBody(deltaDefinition(fixture, 6, 5, 6,
                    "/delta6", "/snapshot6")));
            fixture.server.enqueue(new MockResponse().setBody("+b\r\n"));
            fixture.server.enqueue(new MockResponse().setBody("b\n"));
            fixture.synchronizer.sweep();
            await(() -> fixture.storage.contains("seg", "b").isMember());

            fixture.server.enqueue(new MockResponse().setBody(deltaDefinition(fixture, 7, 99, 7,
                    "/unused-delta", "/snapshot7")));
            fixture.server.enqueue(new MockResponse().setBody("c\n"));
            fixture.synchronizer.sweep();
            await(() -> fixture.storage.contains("seg", "c").isMember());

            Set<String> paths = new HashSet<>();
            for (RecordedRequest request = fixture.server.takeRequest(10, TimeUnit.MILLISECONDS);
                 request != null; request = fixture.server.takeRequest(10, TimeUnit.MILLISECONDS)) {
                paths.add(request.getPath());
            }
            Assert.assertTrue(paths.contains("/delta6"));
            Assert.assertTrue(paths.contains("/snapshot6"));
            Assert.assertTrue(paths.contains("/snapshot7"));
            Assert.assertFalse(paths.contains("/unused-delta"));
        }
    }

    /** Verifies a successful load logs name, change number, key count, and source once. */
    @Test
    public void successfulSnapshotLoadLogsCommitDetails() throws Exception {
        Logger logger = Logger.getLogger(LargeSegmentSynchronizer.class);
        StringWriter output = new StringWriter();
        WriterAppender appender = new WriterAppender(new SimpleLayout(), output);
        Level previousLevel = logger.getLevel();
        logger.addAppender(appender);
        logger.setLevel(Level.INFO);
        try (Fixture fixture = new Fixture(10000)) {
            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinition(fixture, 5, "/snapshot5", 1)));
            fixture.server.enqueue(new MockResponse().setBody("a\n"));
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.storage.changeNumber("seg") == 5);
            await(() -> output.toString().contains(
                    "Large segment seg loaded at cn=5 with 1 keys from snapshot"));

            String log = output.toString();
            Assert.assertTrue(log.contains("Large segment seg loaded at cn=5 with 1 keys from snapshot"));
            Assert.assertEquals(1, log.split("loaded at", -1).length - 1);
            Assert.assertFalse(log.contains("jwt"));
        } finally {
            logger.removeAppender(appender);
            logger.setLevel(previousLevel);
            appender.close();
        }
    }

    /** Verifies an initial empty reference set is ready immediately. */
    @Test
    public void initialEmptyReferencesAreReadyImmediately() throws Exception {
        try (Fixture fixture = new Fixture(10000)) {
            fixture.synchronizer.onDefinitionsChanged(Collections.emptySet());
            Assert.assertTrue(fixture.synchronizer.waitUntilReady(0));
        }
    }

    /** Verifies initial readiness follows a successful referenced-segment load. */
    @Test
    public void initialReferencedSegmentBecomesReadyAfterSuccessfulLoad() throws Exception {
        try (Fixture fixture = new Fixture(10000)) {
            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinition(fixture, 5, "/snapshot5", 1))
                    .setBodyDelay(200, TimeUnit.MILLISECONDS));
            fixture.server.enqueue(new MockResponse().setBody("a\n"));
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            Assert.assertFalse(fixture.synchronizer.waitUntilReady(0));
            await(() -> largeSegmentsReady(fixture.synchronizer));
            Assert.assertEquals(LargeSegmentConsumerStorage.State.VALID,
                    fixture.storage.contains("seg", "a").state());
        }
    }

    /** Verifies warm valid and empty stores satisfy initial readiness immediately. */
    @Test
    public void warmValidAndEmptyStoresAreReadyImmediately() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(2);
        try (Fixture fixture = new Fixture(10000, storage)) {
            storage.applySnapshot("valid", -1, 1, 1,
                    new ByteArrayInputStream("a\n".getBytes(StandardCharsets.UTF_8)));
            storage.setEmpty("empty", -1, 1);
            fixture.synchronizer.onDefinitionsChanged(new HashSet<>(Arrays.asList("valid", "empty")));
            Assert.assertTrue(fixture.synchronizer.waitUntilReady(0));
        }
    }

    /** Verifies a missing storage engine has nothing to wait for. */
    @Test
    public void missingEngineIsReadyImmediately() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(1) {
            @Override
            public boolean isEngineMissing() {
                return true;
            }
        };
        try (Fixture fixture = new Fixture(10000, storage)) {
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            Assert.assertTrue(fixture.synchronizer.waitUntilReady(0));
        }
    }

    /** Verifies producer-only storage uses its committed generation metadata for readiness. */
    @Test
    public void producerOnlyStorageCanSignalInitialReadiness() throws Exception {
        try (Fixture fixture = new Fixture(10000)) {
            LargeSegmentProducerStorage storage = Mockito.mock(LargeSegmentProducerStorage.class);
            Mockito.when(storage.segmentNames()).thenReturn(Collections.singleton("seg"));
            Mockito.when(storage.changeNumber("seg")).thenReturn(1L);
            LargeSegmentSynchronizer synchronizer = new LargeSegmentSynchronizer(storage,
                    new LargeSegmentRfdClient(fixture.server.url("/").uri(), fixture.httpClient),
                    new LargeSegmentContentClient(fixture.httpClient), fixture.httpClient,
                    1, 1, 10000, Executors.defaultThreadFactory());
            synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            Assert.assertTrue(synchronizer.waitUntilReady(0));
            synchronizer.shutdown();
        }
    }

    /** Verifies later references never reset the one-time initial readiness signal. */
    @Test
    public void laterReferencesDoNotResetInitialReadiness() throws Exception {
        try (Fixture fixture = new Fixture(10000)) {
            fixture.synchronizer.onDefinitionsChanged(Collections.emptySet());
            Assert.assertTrue(fixture.synchronizer.waitUntilReady(0));
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("later"));
            Assert.assertTrue(fixture.synchronizer.waitUntilReady(0));
        }
    }

    /** Verifies synchronization failures keep the initial wait pending. */
    @Test
    public void failedInitialLoadDoesNotSignalReadiness() throws Exception {
        try (Fixture fixture = new Fixture(10000)) {
            fixture.server.enqueue(new MockResponse().setResponseCode(500));
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            Assert.assertFalse(fixture.synchronizer.waitUntilReady(50));
        }
    }

    /** Covers emptyDefinitionCommitsEmptyState. */
    @Test
    public void emptyDefinitionCommitsEmptyState() throws Exception {
        try (Fixture fixture = new Fixture(10000)) {
            fixture.server.enqueue(new MockResponse().setBody("{\"v\":2,\"t\":\"LS_EMPTY\",\"cn\":8}"));
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.storage.contains("seg", "a").state() == LargeSegmentConsumerStorage.State.EMPTY);
            Assert.assertEquals(8, fixture.storage.changeNumber("seg"));
            Assert.assertEquals(1, fixture.server.getRequestCount());
        }
    }

    /** Covers notModifiedCompletesWhileAnotherSegmentDownloads. */
    @Test
    public void notModifiedCompletesWhileAnotherSegmentDownloads() throws Exception {
        InMemoryLargeSegmentStorage spy = Mockito.spy(new InMemoryLargeSegmentStorage(1));
        try (Fixture fixture = new Fixture(10000, spy)) {
            CountDownLatch slowDownload = new CountDownLatch(1);
            CountDownLatch releaseDownload = new CountDownLatch(1);
            fixture.server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                    if (request.getPath().startsWith("/api/v2/largeSegmentRFD/a")) {
                        return new MockResponse().setBody(snapshotDefinition(fixture, 1, "/slow", 1));
                    }
                    if (request.getPath().startsWith("/api/v2/largeSegmentRFD/b")) {
                        return new MockResponse().setResponseCode(304);
                    }
                    if ("/slow".equals(request.getPath())) {
                        slowDownload.countDown();
                        releaseDownload.await(2, TimeUnit.SECONDS);
                        return new MockResponse().setBody("a\n");
                    }
                    return new MockResponse().setResponseCode(404);
                }
            });
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("a"));
            Assert.assertTrue(slowDownload.await(1, TimeUnit.SECONDS));

            fixture.synchronizer.onDefinitionsChanged(new HashSet<>(Arrays.asList("a", "b")));
            Mockito.verify(spy, Mockito.timeout(1000).atLeast(2)).changeNumber("b");
            Assert.assertEquals(-1, fixture.storage.changeNumber("a"));
            releaseDownload.countDown();
        }
    }

    /** Covers referencesAddAndRemoveAndFirstEmptyDiffDoesNotEvict. */
    @Test
    public void referencesAddAndRemoveAndFirstEmptyDiffDoesNotEvict() throws Exception {
        try (Fixture fixture = new Fixture(10000, new InMemoryLargeSegmentStorage(2))) {
            fixture.storage.applySnapshot("orphan", -1, 1, 1,
                    new ByteArrayInputStream("keep\n".getBytes(StandardCharsets.UTF_8)));
            fixture.synchronizer.onDefinitionsChanged(Collections.emptySet());
            Assert.assertTrue(fixture.storage.contains("orphan", "keep").isMember());

            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinition(fixture, 1, "/snapshot", 1)));
            fixture.server.enqueue(new MockResponse().setBody("a\n"));
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.storage.contains("seg", "a").isMember());
            fixture.synchronizer.onDefinitionsChanged(Collections.emptySet());
            Assert.assertEquals(LargeSegmentConsumerStorage.State.NOT_READY,
                    fixture.storage.contains("seg", "a").state());

            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinition(fixture, 2, "/snapshot2", 1)));
            fixture.server.enqueue(new MockResponse().setBody("b\n"));
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.storage.contains("seg", "b").isMember());
        }
    }

    /** Covers removedAndReaddedReferenceRejectsOldDownload. */
    @Test
    public void removedAndReaddedReferenceRejectsOldDownload() throws Exception {
        AtomicInteger downloads = new AtomicInteger();
        CountDownLatch oldDownload = new CountDownLatch(1);
        CountDownLatch releaseOldDownload = new CountDownLatch(1);
        LargeSegmentSynchronizer.ContentDownloader contentClient = (file, cancelled) -> {
            downloads.incrementAndGet();
            oldDownload.countDown();
            try {
                Assert.assertTrue(releaseOldDownload.await(2, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
            return new LargeSegmentContentResult.Success(
                    new ByteArrayInputStream("stale\n".getBytes(StandardCharsets.UTF_8)), 1);
        };
        try (Fixture fixture = new Fixture(10000, new InMemoryLargeSegmentStorage(1),
                upperBound -> Math.max(1, upperBound / 2), contentClient)) {
            AtomicInteger rfdRequests = new AtomicInteger();
            CountDownLatch secondRfd = new CountDownLatch(1);
            fixture.server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    if (rfdRequests.incrementAndGet() == 1) {
                        return new MockResponse().setBody(snapshotDefinition(fixture, 1, "/old", 1));
                    }
                    secondRfd.countDown();
                    return new MockResponse().setResponseCode(304);
                }
            });
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            Assert.assertTrue(oldDownload.await(1, TimeUnit.SECONDS));
            fixture.synchronizer.onDefinitionsChanged(Collections.emptySet());
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            releaseOldDownload.countDown();
            Assert.assertTrue(secondRfd.await(1, TimeUnit.SECONDS));
            Thread.sleep(100);
            Assert.assertEquals(-1, fixture.storage.changeNumber("seg"));
            Assert.assertEquals(LargeSegmentConsumerStorage.State.NOT_READY,
                    fixture.storage.contains("seg", "stale").state());
            Assert.assertEquals(1, downloads.get());
        }
    }

    /** Covers readdedReferenceRetriesAfterCancelledSlotRemoval. */
    @Test
    public void readdedReferenceRetriesAfterCancelledSlotRemoval() throws Exception {
        AtomicInteger downloads = new AtomicInteger();
        CountDownLatch oldDownload = new CountDownLatch(1);
        CountDownLatch releaseOldDownload = new CountDownLatch(1);
        CountDownLatch readdLookup = new CountDownLatch(1);
        CountDownLatch releaseReadd = new CountDownLatch(1);
        AtomicBoolean armReaddHook = new AtomicBoolean();
        LargeSegmentSynchronizer.ContentDownloader contentClient = (file, cancelled) -> {
            downloads.incrementAndGet();
            oldDownload.countDown();
            try {
                Assert.assertTrue(releaseOldDownload.await(2, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
            return new LargeSegmentContentResult.Success(
                    new ByteArrayInputStream("stale\n".getBytes(StandardCharsets.UTF_8)), 1);
        };
        Runnable beforeSlotLock = () -> {
            if (!armReaddHook.get()) {
                return;
            }
            readdLookup.countDown();
            try {
                Assert.assertTrue(releaseReadd.await(2, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        };
        ExecutorService lifecycleExecutor = Executors.newSingleThreadExecutor(
                LargeSegmentSynchronizer.defaultThreadFactory());
        try (Fixture fixture = new Fixture(10000, new InMemoryLargeSegmentStorage(1),
                upperBound -> Math.max(1, upperBound / 2), contentClient, beforeSlotLock)) {
            AtomicInteger rfdRequests = new AtomicInteger();
            CountDownLatch secondRfd = new CountDownLatch(1);
            fixture.server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    if (rfdRequests.incrementAndGet() == 1) {
                        return new MockResponse().setBody(snapshotDefinition(fixture, 1, "/old", 1));
                    }
                    secondRfd.countDown();
                    return new MockResponse().setResponseCode(304);
                }
            });
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            Assert.assertTrue(oldDownload.await(1, TimeUnit.SECONDS));
            fixture.synchronizer.onDefinitionsChanged(Collections.emptySet());
            armReaddHook.set(true);
            Future<?> readded = lifecycleExecutor.submit(
                    () -> fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg")));
            Assert.assertTrue(readdLookup.await(1, TimeUnit.SECONDS));

            releaseOldDownload.countDown();
            await(() -> slotCount(fixture) == 0);
            releaseReadd.countDown();

            Assert.assertTrue(secondRfd.await(1, TimeUnit.SECONDS));
            readded.get(1, TimeUnit.SECONDS);
            Assert.assertEquals(1, downloads.get());
            Assert.assertEquals(LargeSegmentConsumerStorage.State.NOT_READY,
                    fixture.storage.contains("seg", "stale").state());
        } finally {
            releaseOldDownload.countDown();
            releaseReadd.countDown();
            lifecycleExecutor.shutdownNow();
        }
    }

    /** Covers storageApplyDoesNotBlockReferenceLifecycle. */
    @Test
    public void storageApplyDoesNotBlockReferenceLifecycle() throws Exception {
        CountDownLatch applyStarted = new CountDownLatch(1);
        CountDownLatch releaseApply = new CountDownLatch(1);
        LargeSegmentSynchronizer.ContentDownloader contentClient = (file, cancelled) -> {
            InputStream stream = new ByteArrayInputStream("stale\n".getBytes(StandardCharsets.UTF_8)) {
                private boolean _firstRead = true;

                @Override
                public int read(byte[] buffer, int offset, int length) {
                    if (_firstRead) {
                        _firstRead = false;
                        applyStarted.countDown();
                        try {
                            if (!releaseApply.await(2, TimeUnit.SECONDS)) {
                                throw new RuntimeException("timed out waiting to release apply");
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new RuntimeException(e);
                        }
                    }
                    return super.read(buffer, offset, length);
                }
            };
            return new LargeSegmentContentResult.Success(stream, 1);
        };
        ExecutorService lifecycleExecutor = Executors.newSingleThreadExecutor(
                LargeSegmentSynchronizer.defaultThreadFactory());
        try (Fixture fixture = new Fixture(10000, new InMemoryLargeSegmentStorage(1),
                upperBound -> Math.max(1, upperBound / 2), contentClient)) {
            AtomicInteger rfdRequests = new AtomicInteger();
            CountDownLatch secondRfd = new CountDownLatch(1);
            fixture.server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    if (rfdRequests.incrementAndGet() == 1) {
                        return new MockResponse().setBody(snapshotDefinition(fixture, 1, "/old", 1));
                    }
                    secondRfd.countDown();
                    return new MockResponse().setResponseCode(304);
                }
            });
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            Assert.assertTrue(applyStarted.await(1, TimeUnit.SECONDS));
            Future<?> lifecycle = lifecycleExecutor.submit(() -> {
                fixture.synchronizer.onDefinitionsChanged(Collections.emptySet());
                fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            });
            try {
                lifecycle.get(250, TimeUnit.MILLISECONDS);
            } finally {
                releaseApply.countDown();
            }
            Assert.assertTrue(secondRfd.await(1, TimeUnit.SECONDS));
            Thread.sleep(100);
            Assert.assertEquals(-1, fixture.storage.changeNumber("seg"));
            Assert.assertEquals(LargeSegmentConsumerStorage.State.NOT_READY,
                    fixture.storage.contains("seg", "stale").state());
        } finally {
            releaseApply.countDown();
            lifecycleExecutor.shutdownNow();
        }
    }

    /** Covers pollingStartsImmediatelyStopsAndTokenRefreshSweeps. */
    @Test
    public void pollingStartsImmediatelyStopsAndTokenRefreshSweeps() throws Exception {
        try (Fixture fixture = new Fixture(60)) {
            fixture.server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    return new MockResponse().setResponseCode(304);
                }
            });
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.server.getRequestCount() >= 1);
            fixture.synchronizer.startPolling();
            await(() -> fixture.server.getRequestCount() >= 2);
            fixture.synchronizer.stopPolling();
            Thread.sleep(100);
            int stopped = fixture.server.getRequestCount();
            Thread.sleep(150);
            Assert.assertEquals(stopped, fixture.server.getRequestCount());
            fixture.synchronizer.onTokenRefresh();
            Thread.sleep(100);
            Assert.assertEquals(stopped, fixture.server.getRequestCount());
        }
    }

    /** Covers tokenRefreshSweepsWhilePolling. */
    @Test
    public void tokenRefreshSweepsWhilePolling() throws Exception {
        InMemoryLargeSegmentStorage spy = Mockito.spy(new InMemoryLargeSegmentStorage(1));
        try (Fixture fixture = new Fixture(10000, spy)) {
            fixture.server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    return new MockResponse().setResponseCode(304);
                }
            });
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.server.getRequestCount() == 1);
            fixture.synchronizer.startPolling();
            await(() -> fixture.server.getRequestCount() == 2);
            Mockito.verify(spy, Mockito.timeout(1000).atLeast(4)).changeNumber("seg");
            fixture.synchronizer.onTokenRefresh();
            await(() -> fixture.server.getRequestCount() == 3);
        }
    }

    /** Covers bounded 404 retries followed by recovery through an external trigger. */
    @Test
    public void rfdNotFoundRetriesAtPollingCadenceWithoutStateChange() throws Exception {
        try (Fixture fixture = new Fixture(50)) {
            List<Long> requestTimes = new CopyOnWriteArrayList<>();
            fixture.server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    requestTimes.add(System.nanoTime());
                    return new MockResponse().setResponseCode(404);
                }
            });
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> requestTimes.size() >= 10);
            Thread.sleep(100);
            Assert.assertEquals(10, requestTimes.size());
            fixture.synchronizer.sweep();
            await(() -> requestTimes.size() >= 11);
            Assert.assertTrue(TimeUnit.NANOSECONDS.toMillis(requestTimes.get(1) - requestTimes.get(0)) >= 30);
            Assert.assertTrue(TimeUnit.NANOSECONDS.toMillis(requestTimes.get(2) - requestTimes.get(1)) >= 30);
            Assert.assertEquals(LargeSegmentConsumerStorage.State.NOT_READY,
                    fixture.storage.contains("seg", "a").state());
        }
    }

    /** Covers retryableFailureBackoffRecovers. */
    @Test
    public void retryableFailureBackoffRecovers() throws Exception {
        try (Fixture fixture = new Fixture(10000)) {
            List<Long> requestTimes = new CopyOnWriteArrayList<>();
            fixture.server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    if (request.getPath().startsWith("/api/v2/")) {
                        requestTimes.add(System.nanoTime());
                        if (requestTimes.size() <= 2) {
                            return new MockResponse().setResponseCode(500);
                        }
                        return new MockResponse().setBody(snapshotDefinition(fixture, 1, "/snapshot", 1));
                    }
                    return new MockResponse().setBody("a\n");
                }
            });
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.storage.contains("seg", "a").isMember());
            long firstGap = TimeUnit.NANOSECONDS.toMillis(requestTimes.get(1) - requestTimes.get(0));
            long secondGap = TimeUnit.NANOSECONDS.toMillis(requestTimes.get(2) - requestTimes.get(1));
            Assert.assertTrue("First retry gap: " + firstGap, firstGap >= 400 && firstGap <= 1500);
            Assert.assertTrue("Second retry gap: " + secondGap, secondGap >= 900 && secondGap <= 2500);
            Assert.assertEquals(4, fixture.server.getRequestCount());
        }
    }

    /** Covers delayedPollDoesNotRestoreRemovedReference. */
    @Test
    public void delayedPollDoesNotRestoreRemovedReference() throws Exception {
        try (Fixture fixture = new Fixture(1000)) {
            AtomicInteger aRequests = new AtomicInteger();
            AtomicInteger bRequests = new AtomicInteger();
            fixture.server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    if (request.getPath().startsWith("/api/v2/largeSegmentRFD/a")) {
                        aRequests.incrementAndGet();
                    } else if (request.getPath().startsWith("/api/v2/largeSegmentRFD/b")) {
                        bRequests.incrementAndGet();
                    }
                    return new MockResponse().setBody("{\"v\":2,\"t\":\"LS_EMPTY\",\"cn\":1}");
                }
            });
            fixture.synchronizer.onDefinitionsChanged(new HashSet<>(Arrays.asList("a", "b")));
            await(() -> aRequests.get() == 1 && bRequests.get() == 1
                    && fixture.storage.changeNumber("a") == 1 && fixture.storage.changeNumber("b") == 1);
            fixture.synchronizer.startPolling();
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("a"));
            Thread.sleep(700);
            Assert.assertTrue(aRequests.get() >= 2);
            Assert.assertEquals(1, bRequests.get());
        }
    }

    /** Covers cancelledQueuedRfdDoesNotIssueRequest. */
    @Test
    public void cancelledQueuedRfdDoesNotIssueRequest() throws Exception {
        try (Fixture fixture = new Fixture(10000)) {
            CountDownLatch started = new CountDownLatch(2);
            CountDownLatch release = new CountDownLatch(1);
            AtomicInteger cRequests = new AtomicInteger();
            fixture.server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                    if (request.getPath().startsWith("/api/v2/largeSegmentRFD/c")) {
                        cRequests.incrementAndGet();
                        return new MockResponse().setResponseCode(304);
                    }
                    started.countDown();
                    release.await(2, TimeUnit.SECONDS);
                    return new MockResponse().setResponseCode(304);
                }
            });
            fixture.synchronizer.onDefinitionsChanged(new HashSet<>(Arrays.asList("a", "b", "c")));
            Assert.assertTrue(started.await(1, TimeUnit.SECONDS));
            fixture.synchronizer.onDefinitionsChanged(new HashSet<>(Arrays.asList("a", "b")));
            release.countDown();
            Thread.sleep(300);
            Assert.assertEquals(0, cRequests.get());
        }
    }

    /** Covers shutdownDuringDownloadDoesNotThrowOrScheduleMoreWork. */
    @Test
    public void shutdownDuringDownloadDoesNotThrowOrScheduleMoreWork() throws Exception {
        try (Fixture fixture = new Fixture(10000)) {
            CountDownLatch contentStarted = new CountDownLatch(1);
            fixture.server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                    if (request.getPath().startsWith("/api/v2/largeSegmentRFD/")) {
                        return new MockResponse().setBody(snapshotDefinition(fixture, 1, "/slow", 1));
                    }
                    contentStarted.countDown();
                    Thread.sleep(1000);
                    return new MockResponse().setBody("a\n");
                }
            });
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            Assert.assertTrue(contentStarted.await(1, TimeUnit.SECONDS));
            fixture.synchronizer.shutdown();
            int requests = fixture.server.getRequestCount();
            Thread.sleep(200);
            Assert.assertEquals(requests, fixture.server.getRequestCount());
            Assert.assertEquals(LargeSegmentConsumerStorage.State.NOT_READY,
                    fixture.storage.contains("seg", "a").state());
        }
    }

    /** Covers retryAfterIsHonoredBeforeRecovery. */
    @Test
    public void retryAfterIsHonoredBeforeRecovery() throws Exception {
        try (Fixture fixture = new Fixture(10000)) {
            AtomicLong firstRequest = new AtomicLong();
            AtomicLong secondRequest = new AtomicLong();
            fixture.server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    if (firstRequest.compareAndSet(0, System.nanoTime())) {
                        return new MockResponse().setResponseCode(429).addHeader("Retry-After", "1");
                    }
                    secondRequest.set(System.nanoTime());
                    return new MockResponse().setResponseCode(304);
                }
            });
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> secondRequest.get() != 0);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(secondRequest.get() - firstRequest.get());
            Assert.assertTrue("Retry-After was not honored: " + elapsedMs, elapsedMs >= 900);
        }
    }

    /** Covers retryAfterDelayIsBounded. */
    @Test
    public void retryAfterDelayIsBounded() {
        Assert.assertEquals(1000, LargeSegmentSynchronizer.boundedRetryDelay(0, 500));
        Assert.assertEquals(1000, LargeSegmentSynchronizer.boundedRetryDelay(500, 500));
        Assert.assertEquals(2000, LargeSegmentSynchronizer.boundedRetryDelay(2000, 500));
        Assert.assertEquals(300000, LargeSegmentSynchronizer.boundedRetryDelay(Long.MAX_VALUE, 500));
    }

    /** Covers zeroRetryAfterStillWaitsForMinimumBackoff. */
    @Test
    public void zeroRetryAfterStillWaitsForMinimumBackoff() throws Exception {
        try (Fixture fixture = new Fixture(10000)) {
            AtomicLong firstRequest = new AtomicLong();
            AtomicLong secondRequest = new AtomicLong();
            fixture.server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    if (firstRequest.compareAndSet(0, System.nanoTime())) {
                        return new MockResponse().setResponseCode(429).addHeader("Retry-After", "0");
                    }
                    secondRequest.set(System.nanoTime());
                    return new MockResponse().setResponseCode(304);
                }
            });
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> secondRequest.get() != 0);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(secondRequest.get() - firstRequest.get());
            Assert.assertTrue("Zero Retry-After caused a tight retry: " + elapsedMs, elapsedMs >= 900);
        }
    }

    /** Covers contentNotFoundRefetchesDefinitionOnce. */
    @Test
    public void contentNotFoundRefetchesDefinitionOnce() throws Exception {
        try (Fixture fixture = new Fixture(10000)) {
            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinition(fixture, 1, "/missing", 1)));
            fixture.server.enqueue(new MockResponse().setResponseCode(404));
            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinition(fixture, 1, "/found", 1)));
            fixture.server.enqueue(new MockResponse().setBody("a\n"));
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.storage.contains("seg", "a").isMember());
            Assert.assertEquals(4, fixture.server.getRequestCount());
        }
    }

    /** Covers rejectedRfdSubmissionFinishesSlot. */
    @Test
    public void rejectedRfdSubmissionFinishesSlot() throws Exception {
        InMemoryLargeSegmentStorage spy = Mockito.spy(new InMemoryLargeSegmentStorage(1));
        try (Fixture fixture = new Fixture(10000, spy)) {
            Field executorField = LargeSegmentSynchronizer.class.getDeclaredField("_rfdExecutor");
            executorField.setAccessible(true);
            ExecutorService rfdExecutor = (ExecutorService) executorField.get(fixture.synchronizer);
            Mockito.doAnswer(invocation -> {
                rfdExecutor.shutdownNow();
                return -1L;
            }).when(spy).changeNumber("seg");

            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            Thread.sleep(100);

            Field slotsField = LargeSegmentSynchronizer.class.getDeclaredField("_slots");
            slotsField.setAccessible(true);
            Object slot = ((java.util.Map<?, ?>) slotsField.get(fixture.synchronizer)).get("seg");
            Field runningField = slot.getClass().getDeclaredField("_running");
            runningField.setAccessible(true);
            Assert.assertFalse(runningField.getBoolean(slot));
        }
    }

    /** Covers errorDuringSyncReleasesSlotAndRetries. */
    @Test
    public void errorDuringSyncReleasesSlotAndRetries() throws Exception {
        InMemoryLargeSegmentStorage spy = Mockito.spy(new InMemoryLargeSegmentStorage(1));
        try (Fixture fixture = new Fixture(10000, spy)) {
            Mockito.doThrow(new StackOverflowError("test")).doCallRealMethod().when(spy).changeNumber("seg");
            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinition(fixture, 1, "/snapshot", 1)));
            fixture.server.enqueue(new MockResponse().setBody("a\n"));

            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));

            await(() -> fixture.storage.contains("seg", "a").isMember());
            Mockito.verify(spy, Mockito.atLeast(2)).changeNumber("seg");
        }
    }

    /** Covers staleSnapshotApplyForcesFullResync. */
    @Test
    public void staleSnapshotApplyForcesFullResync() throws Exception {
        InMemoryLargeSegmentStorage spy = Mockito.spy(new InMemoryLargeSegmentStorage(1));
        try (Fixture fixture = new Fixture(10000, spy)) {
            Mockito.doReturn(new LargeSegmentProducerStorage.StaleCommit()).doCallRealMethod().when(spy)
                    .applySnapshot(Mockito.any(), Mockito.anyString(), Mockito.anyLong(), Mockito.anyLong(),
                            Mockito.anyInt(), Mockito.any());
            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinition(fixture, 1, "/snapshot1", 1)));
            fixture.server.enqueue(new MockResponse().setBody("a\n"));
            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinition(fixture, 2, "/snapshot2", 1)));
            fixture.server.enqueue(new MockResponse().setBody("b\n"));
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.storage.contains("seg", "b").isMember());
            Assert.assertEquals(4, fixture.server.getRequestCount());
        }
    }

    /** Covers invalidSnapshotApplyForcesFullResync. */
    @Test
    public void invalidSnapshotApplyForcesFullResync() throws Exception {
        InMemoryLargeSegmentStorage spy = Mockito.spy(new InMemoryLargeSegmentStorage(1));
        try (Fixture fixture = new Fixture(10000, spy)) {
            Mockito.doReturn(new LargeSegmentProducerStorage.Invalid("snapshot_invalid")).doCallRealMethod().when(spy)
                    .applySnapshot(Mockito.any(), Mockito.anyString(), Mockito.anyLong(), Mockito.anyLong(),
                            Mockito.anyInt(), Mockito.any());
            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinition(fixture, 1, "/snapshot1", 1)));
            fixture.server.enqueue(new MockResponse().setBody("a\n"));
            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinition(fixture, 2, "/snapshot2", 1)));
            fixture.server.enqueue(new MockResponse().setBody("b\n"));
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.storage.contains("seg", "b").isMember());
            Assert.assertEquals(4, fixture.server.getRequestCount());
        }
    }

    /** Covers capacityExceededApplyIsTerminal. */
    @Test
    public void capacityExceededApplyIsTerminal() throws Exception {
        InMemoryLargeSegmentStorage spy = Mockito.spy(new InMemoryLargeSegmentStorage(1));
        try (Fixture fixture = new Fixture(10000, spy)) {
            Mockito.doReturn(new LargeSegmentProducerStorage.CapacityExceeded()).when(spy)
                    .applySnapshot(Mockito.any(), Mockito.anyString(), Mockito.anyLong(), Mockito.anyLong(),
                            Mockito.anyInt(), Mockito.any());
            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinition(fixture, 1, "/snapshot", 1)));
            fixture.server.enqueue(new MockResponse().setBody("a\n"));
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.server.getRequestCount() == 2);
            Thread.sleep(200);
            Assert.assertEquals(2, fixture.server.getRequestCount());
        }
    }

    /** Covers terminal RFD responses with no automatic retry and explicit external recovery. */
    @Test
    public void terminalRfdHttpFailuresDoNotRetry() throws Exception {
        assertTerminalRfdDoesNotRetry(400, 1);
        assertTerminalRfdDoesNotRetry(204, 1);
        assertTerminalRfdDoesNotRetry(401, 2);
    }

    private static void assertTerminalRfdDoesNotRetry(int status, int expectedRequests) throws Exception {
        try (Fixture fixture = new Fixture(10000)) {
            if (status == 401) {
                Mockito.when(fixture.tokens.refresh(Mockito.any())).thenReturn(new Grant("new-jwt", Long.MAX_VALUE, null));
                fixture.server.enqueue(new MockResponse().setResponseCode(status));
            }
            fixture.server.enqueue(new MockResponse().setResponseCode(status));
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.server.getRequestCount() == expectedRequests);
            Thread.sleep(1200);
            Assert.assertEquals(expectedRequests, fixture.server.getRequestCount());

            fixture.server.enqueue(new MockResponse().setResponseCode(304));
            fixture.synchronizer.sweep();
            await(() -> fixture.server.getRequestCount() == expectedRequests + 1);
        }
    }

    /** Covers forbiddenDefinitionRetries. */
    @Test
    public void forbiddenDefinitionRetries() throws Exception {
        Logger logger = Logger.getLogger(LargeSegmentSynchronizer.class);
        StringWriter output = new StringWriter();
        WriterAppender appender = new WriterAppender(new SimpleLayout(), output);
        logger.addAppender(appender);
        try (Fixture fixture = new Fixture(10000)) {
            fixture.server.enqueue(new MockResponse().setResponseCode(403));
            fixture.server.enqueue(new MockResponse().setResponseCode(304));
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.server.getRequestCount() == 2);
            Thread.sleep(100);
            Assert.assertEquals(1, output.toString().split("seg rfd request was forbidden", -1).length - 1);
        } finally {
            logger.removeAppender(appender);
            appender.close();
        }
    }

    /** Covers forbiddenContentRetriesWithFullSnapshot. */
    @Test
    public void forbiddenContentRetriesWithFullSnapshot() throws Exception {
        try (Fixture fixture = new Fixture(10000)) {
            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinition(fixture, 1, "/forbidden", 1)));
            fixture.server.enqueue(new MockResponse().setResponseCode(403));
            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinition(fixture, 1, "/allowed", 1)));
            fixture.server.enqueue(new MockResponse().setBody("a\n"));
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.storage.contains("seg", "a").isMember());
            Assert.assertEquals(4, fixture.server.getRequestCount());
        }
    }

    /** Covers terminalContentHttpFailureDoesNotRetry. */
    @Test
    public void terminalContentHttpFailureDoesNotRetry() throws Exception {
        try (Fixture fixture = new Fixture(10000)) {
            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinition(fixture, 1, "/bad-request", 1)));
            fixture.server.enqueue(new MockResponse().setResponseCode(400));
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.server.getRequestCount() == 2);
            Thread.sleep(200);
            Assert.assertEquals(2, fixture.server.getRequestCount());
            Assert.assertEquals(LargeSegmentConsumerStorage.State.NOT_READY,
                    fixture.storage.contains("seg", "a").state());
        }
    }

    /** Covers retryableContentHttpFailureRecovers. */
    @Test
    public void retryableContentHttpFailureRecovers() throws Exception {
        try (Fixture fixture = new Fixture(10000)) {
            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinition(fixture, 1, "/retry", 1)));
            fixture.server.enqueue(new MockResponse().setResponseCode(500));
            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinition(fixture, 1, "/success", 1)));
            fixture.server.enqueue(new MockResponse().setBody("a\n"));
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.storage.contains("seg", "a").isMember());
            Assert.assertEquals(4, fixture.server.getRequestCount());
        }
    }

    /** Covers terminalDeltaHttpFailureFallsBackToSnapshot. */
    @Test
    public void terminalDeltaHttpFailureFallsBackToSnapshot() throws Exception {
        try (Fixture fixture = new Fixture(10000, new InMemoryLargeSegmentStorage(2))) {
            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinition(fixture, 5, "/snapshot5", 1)));
            fixture.server.enqueue(new MockResponse().setBody("a\n"));
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.storage.changeNumber("seg") == 5);
            fixture.server.enqueue(new MockResponse().setBody(deltaDefinition(fixture, 6, 5, 6,
                    "/bad-delta", "/snapshot6")));
            fixture.server.enqueue(new MockResponse().setResponseCode(400));
            fixture.server.enqueue(new MockResponse().setBody("b\n"));
            fixture.synchronizer.sweep();
            await(() -> fixture.storage.contains("seg", "b").isMember());
            Assert.assertEquals(5, fixture.server.getRequestCount());
            Assert.assertEquals(6, fixture.storage.changeNumber("seg"));
        }
    }

    /** Covers validDeltaChainCommitsWithoutSnapshotFallback. */
    @Test
    public void validDeltaChainCommitsWithoutSnapshotFallback() throws Exception {
        try (Fixture fixture = new Fixture(10000, new InMemoryLargeSegmentStorage(2))) {
            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinition(fixture, 5, "/snapshot5", 1)));
            fixture.server.enqueue(new MockResponse().setBody("a\n"));
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.storage.changeNumber("seg") == 5);
            fixture.server.enqueue(new MockResponse().setBody(deltaDefinition(fixture, 6, 5, 6,
                    "/delta6", "/unused-snapshot")));
            fixture.server.enqueue(new MockResponse().setBody("+b\n"));
            fixture.synchronizer.sweep();
            await(() -> fixture.storage.contains("seg", "b").isMember());
            Assert.assertEquals(4, fixture.server.getRequestCount());
        }
    }

    /** Covers failedSecondDeltaHopFallsBackAndReleasesPermit. */
    @Test
    public void failedSecondDeltaHopFallsBackAndReleasesPermit() throws Exception {
        try (Fixture fixture = new Fixture(10000, new InMemoryLargeSegmentStorage(2))) {
            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinition(fixture, 5, "/snapshot5", 1)));
            fixture.server.enqueue(new MockResponse().setBody("a\n"));
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.storage.changeNumber("seg") == 5);
            fixture.server.enqueue(new MockResponse().setBody(twoHopDeltaDefinition(fixture)));
            fixture.server.enqueue(new MockResponse().setBody("+b\n"));
            fixture.server.enqueue(new MockResponse().setResponseCode(500));
            fixture.server.enqueue(new MockResponse().setBody("c\n"));
            fixture.synchronizer.sweep();
            await(() -> fixture.storage.contains("seg", "c").isMember());
            Assert.assertEquals(6, fixture.server.getRequestCount());
            Assert.assertEquals(7, fixture.storage.changeNumber("seg"));
        }
    }

    /** Covers corruptDuringRunningSweepUpgradesPendingSyncWithoutRemarking. */
    @Test
    public void corruptDuringRunningSweepUpgradesPendingSyncWithoutRemarking() throws Exception {
        InMemoryLargeSegmentStorage spy = Mockito.spy(new InMemoryLargeSegmentStorage(1));
        try (Fixture fixture = new Fixture(10000, spy)) {
            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinition(fixture, 1, "/snapshot1", 1)));
            fixture.server.enqueue(new MockResponse().setBody("a\n"));
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.storage.changeNumber("seg") == 1);
            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinition(fixture, 2, "/snapshot2", 1))
                    .setHeadersDelay(200, TimeUnit.MILLISECONDS));
            fixture.server.enqueue(new MockResponse().setBody("b\n"));
            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinition(fixture, 3, "/snapshot3", 1)));
            fixture.server.enqueue(new MockResponse().setBody("c\n"));
            fixture.synchronizer.sweep();
            fixture.synchronizer.onCorrupt("seg");
            await(() -> fixture.storage.contains("seg", "c").isMember());
            Mockito.verify(spy, Mockito.never()).markCorrupt("seg");
            Assert.assertEquals(6, fixture.server.getRequestCount());
        }
    }

    /** Covers removedSegmentCorruptionCallbackDoesNotResurrectIt. */
    @Test
    public void removedSegmentCorruptionCallbackDoesNotResurrectIt() throws Exception {
        try (Fixture fixture = new Fixture(10000)) {
            fixture.synchronizer.onDefinitionsChanged(Collections.emptySet());
            fixture.synchronizer.onCorrupt("seg");
            Assert.assertEquals(LargeSegmentConsumerStorage.State.NOT_READY,
                    fixture.storage.contains("seg", "a").state());
            Assert.assertEquals(0, fixture.server.getRequestCount());
        }
    }

    /** Covers replacementAtMemoryLimitEvictsBeforeAdding. */
    @Test
    public void replacementAtMemoryLimitEvictsBeforeAdding() throws Exception {
        try (Fixture fixture = new Fixture(10000)) {
            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinition(fixture, 1, "/a", 1)));
            fixture.server.enqueue(new MockResponse().setBody("a\n"));
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("a"));
            await(() -> fixture.storage.contains("a", "a").isMember());
            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinition(fixture, 1, "/b", 1)));
            fixture.server.enqueue(new MockResponse().setBody("b\n"));
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("b"));
            await(() -> fixture.storage.contains("b", "b").isMember());
            Assert.assertEquals(LargeSegmentConsumerStorage.State.NOT_READY,
                    fixture.storage.contains("a", "a").state());
        }
    }

    /** Covers rfdProgressContinuesWithQueuedDownloadsBeyondWorkerCount. */
    @Test
    public void rfdProgressContinuesWithQueuedDownloadsBeyondWorkerCount() throws Exception {
        InMemoryLargeSegmentStorage spy = Mockito.spy(new InMemoryLargeSegmentStorage(3));
        try (Fixture fixture = new Fixture(10000, spy)) {
            CountDownLatch slowDownload = new CountDownLatch(1);
            CountDownLatch releaseDownload = new CountDownLatch(1);
            fixture.server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                    String path = request.getPath();
                    if (path.startsWith("/api/v2/largeSegmentRFD/d")) {
                        return new MockResponse().setResponseCode(304);
                    }
                    if (path.startsWith("/api/v2/largeSegmentRFD/")) {
                        String name = path.substring(path.lastIndexOf('/') + 1).split("\\?")[0];
                        return new MockResponse().setBody(snapshotDefinition(fixture, 1, "/" + name, 1));
                    }
                    if ("/a".equals(path)) {
                        slowDownload.countDown();
                        releaseDownload.await(2, TimeUnit.SECONDS);
                    }
                    return new MockResponse().setBody("key\n");
                }
            });
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("a"));
            Assert.assertTrue(slowDownload.await(1, TimeUnit.SECONDS));
            fixture.synchronizer.onDefinitionsChanged(new HashSet<>(Arrays.asList("a", "b", "c", "d")));
            Mockito.verify(spy, Mockito.timeout(1000).atLeast(2)).changeNumber("d");
            releaseDownload.countDown();
            await(() -> fixture.storage.contains("a", "key").isMember()
                    && fixture.storage.contains("b", "key").isMember()
                    && fixture.storage.contains("c", "key").isMember());
        }
    }

    /** Covers shutdownMakesPublicTriggersNoops. */
    @Test
    public void shutdownMakesPublicTriggersNoops() throws Exception {
        try (Fixture fixture = new Fixture(10000)) {
            fixture.storage.applySnapshot("seg", -1, 1, 1,
                    new ByteArrayInputStream("a\n".getBytes(StandardCharsets.UTF_8)));
            fixture.synchronizer.shutdown();
            fixture.synchronizer.sweep();
            fixture.synchronizer.onCorrupt("seg");
            fixture.synchronizer.onTokenRefresh();
            fixture.synchronizer.startPolling();
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            Assert.assertTrue(fixture.storage.contains("seg", "a").isMember());
            Assert.assertEquals(0, fixture.server.getRequestCount());
        }
    }

    /** Covers contentCapacityExceededIsTerminal. */
    @Test
    public void contentCapacityExceededIsTerminal() throws Exception {
        Logger logger = Logger.getLogger(LargeSegmentSynchronizer.class);
        StringWriter output = new StringWriter();
        WriterAppender appender = new WriterAppender(new SimpleLayout(), output);
        logger.addAppender(appender);
        try (Fixture fixture = new Fixture(10000)) {
            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinitionWithSize(fixture, 134217729L)));
            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinitionWithSize(fixture, 134217729L)));
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.server.getRequestCount() == 1);
            Thread.sleep(100);
            fixture.synchronizer.sweep();
            await(() -> fixture.server.getRequestCount() == 2);
            Thread.sleep(100);
            Assert.assertEquals(2, fixture.server.getRequestCount());
            Assert.assertEquals(1, output.toString().split("capacity_exceeded size=134217729 limit=134217728", -1).length - 1);
        } finally {
            logger.removeAppender(appender);
            appender.close();
        }
    }

    /** Covers consecutiveRetriesPauseUntilExternalTrigger. */
    @Test
    public void consecutiveRetriesPauseUntilExternalTrigger() throws Exception {
        try (Fixture fixture = new Fixture(10000, new InMemoryLargeSegmentStorage(1), upperBound -> 1)) {
            fixture.server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    return new MockResponse().setResponseCode(500);
                }
            });
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.server.getRequestCount() == 10);
            Thread.sleep(100);
            Assert.assertEquals(10, fixture.server.getRequestCount());

            fixture.synchronizer.sweep();
            await(() -> fixture.server.getRequestCount() >= 11);
        }
    }

    /** Covers externalTriggerDuringFinalRetryIsNotDiscarded. */
    @Test
    public void externalTriggerDuringFinalRetryIsNotDiscarded() throws Exception {
        Logger logger = Logger.getLogger(LargeSegmentSynchronizer.class);
        StringWriter output = new StringWriter();
        WriterAppender appender = new WriterAppender(new SimpleLayout(), output);
        logger.addAppender(appender);
        CountDownLatch finalAttemptStarted = new CountDownLatch(1);
        CountDownLatch releaseFinalAttempt = new CountDownLatch(1);
        try (Fixture fixture = new Fixture(10000, new InMemoryLargeSegmentStorage(1), upperBound -> 1)) {
            AtomicInteger requests = new AtomicInteger();
            fixture.server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    if (requests.incrementAndGet() == 10) {
                        finalAttemptStarted.countDown();
                        try {
                            if (!releaseFinalAttempt.await(2, TimeUnit.SECONDS)) {
                                throw new AssertionError("Timed out waiting to release the final attempt");
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new AssertionError(e);
                        }
                    }
                    return new MockResponse().setResponseCode(500);
                }
            });
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            Assert.assertTrue(finalAttemptStarted.await(1, TimeUnit.SECONDS));

            fixture.synchronizer.sweep();
            releaseFinalAttempt.countDown();

            await(() -> requests.get() >= 11);
            Assert.assertTrue(output.toString().contains("starting queued trigger"));
            Assert.assertFalse(output.toString().contains("pausing retries until the next trigger"));
        } finally {
            logger.removeAppender(appender);
            appender.close();
            releaseFinalAttempt.countDown();
        }
    }

    /** Covers nullReferencesAreIgnoredWithoutEvicting. */
    @Test
    public void nullReferencesAreIgnoredWithoutEvicting() throws Exception {
        try (Fixture fixture = new Fixture(10000)) {
            fixture.storage.applySnapshot("seg", -1, 1, 1,
                    new ByteArrayInputStream("a\n".getBytes(StandardCharsets.UTF_8)));
            fixture.synchronizer.onDefinitionsChanged(null);
            Assert.assertTrue(fixture.storage.contains("seg", "a").isMember());
            Assert.assertEquals(0, fixture.server.getRequestCount());
        }
    }

    /** Covers oversizedReferenceSetIsRejectedBeforeCopying. */
    @Test
    public void oversizedReferenceSetIsRejectedBeforeCopying() throws Exception {
        Logger logger = Logger.getLogger(LargeSegmentSynchronizer.class);
        StringWriter output = new StringWriter();
        WriterAppender appender = new WriterAppender(new SimpleLayout(), output);
        logger.addAppender(appender);
        try (Fixture fixture = new Fixture(10000)) {
            fixture.server.enqueue(new MockResponse().setResponseCode(304));
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.server.getRequestCount() == 1);
            Set<String> oversized = new java.util.AbstractSet<String>() {
                @Override
                public int size() {
                    return 10001;
                }

                @Override
                public java.util.Iterator<String> iterator() {
                    throw new AssertionError("The oversized set must not be iterated");
                }
            };

            fixture.synchronizer.onDefinitionsChanged(oversized);
            fixture.synchronizer.onDefinitionsChanged(oversized);
            fixture.server.enqueue(new MockResponse().setResponseCode(304));
            fixture.synchronizer.sweep();
            await(() -> fixture.server.getRequestCount() == 2);
            Assert.assertEquals(1, output.toString().split("exceeding the 10000 reference cap", -1).length - 1);
        } finally {
            logger.removeAppender(appender);
            appender.close();
        }
    }

    /** Covers nullSegmentNamesAreFilteredWithoutBlockingValidReferences. */
    @Test
    public void nullSegmentNamesAreFilteredWithoutBlockingValidReferences() throws Exception {
        try (Fixture fixture = new Fixture(10000)) {
            fixture.server.enqueue(new MockResponse().setResponseCode(304));
            fixture.synchronizer.onDefinitionsChanged(new HashSet<>(Arrays.asList(null, "seg")));
            await(() -> fixture.server.getRequestCount() == 1);
        }
    }

    /** Covers notFoundReferenceCanBeRemovedAndAddedAgain. */
    @Test
    public void notFoundReferenceCanBeRemovedAndAddedAgain() throws Exception {
        try (Fixture fixture = new Fixture(50)) {
            fixture.server.enqueue(new MockResponse().setResponseCode(404));
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.server.getRequestCount() == 1);
            fixture.synchronizer.onDefinitionsChanged(Collections.emptySet());
            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinition(fixture, 1, "/snapshot", 1)));
            fixture.server.enqueue(new MockResponse().setBody("a\n"));
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.storage.contains("seg", "a").isMember());
        }
    }

    /** Covers executorQueuesAreBounded. */
    @Test
    public void executorQueuesAreBounded() throws Exception {
        try (Fixture fixture = new Fixture(10000)) {
            for (String fieldName : Arrays.asList("_rfdExecutor", "_syncExecutor")) {
                Field field = LargeSegmentSynchronizer.class.getDeclaredField(fieldName);
                field.setAccessible(true);
                java.util.concurrent.ThreadPoolExecutor executor =
                        (java.util.concurrent.ThreadPoolExecutor) field.get(fixture.synchronizer);
                Assert.assertTrue(executor.getQueue() instanceof java.util.concurrent.ArrayBlockingQueue);
                Assert.assertEquals(10000, executor.getQueue().size() + executor.getQueue().remainingCapacity());
            }
        }
    }

    /** Covers invalidLimitsClampAndDefaultThreadsAreNamedDaemons. */
    @Test
    public void invalidLimitsClampAndDefaultThreadsAreNamedDaemons() throws Exception {
        Thread thread = LargeSegmentSynchronizer.defaultThreadFactory().newThread(() -> { });
        Assert.assertTrue(thread.isDaemon());
        Assert.assertTrue(thread.getName().startsWith("split-large-segment-"));
        Thread custom = LargeSegmentSynchronizer.namedDaemonThreadFactory(Executors.defaultThreadFactory())
                .newThread(() -> { });
        Assert.assertTrue(custom.isDaemon());
        Assert.assertTrue(custom.getName().startsWith("split-large-segment-"));
        try (Fixture fixture = new Fixture(10000)) {
            LargeSegmentSynchronizer clamped = new LargeSegmentSynchronizer(fixture.storage,
                    new LargeSegmentRfdClient(fixture.server.url("/").uri(), fixture.httpClient),
                    new LargeSegmentContentClient(fixture.httpClient), fixture.httpClient,
                    0, 0, 0, null, upperBound -> 1);
            clamped.shutdown();
        }
    }

    /** Covers missingConstructorDependenciesCreateInertCoordinator. */
    @Test
    public void missingConstructorDependenciesCreateInertCoordinator() throws Exception {
        try (Fixture fixture = new Fixture(10000)) {
            assertInertCoordinator(() -> new LargeSegmentSynchronizer(null,
                    new LargeSegmentRfdClient(fixture.server.url("/").uri(), fixture.httpClient),
                    new LargeSegmentContentClient(fixture.httpClient), fixture.httpClient, 1, 1, 10000, null));
            assertInertCoordinator(() -> new LargeSegmentSynchronizer(fixture.storage, null,
                    new LargeSegmentContentClient(fixture.httpClient), fixture.httpClient, 1, 1, 10000, null));
            assertInertCoordinator(() -> new LargeSegmentSynchronizer(fixture.storage,
                    new LargeSegmentRfdClient(fixture.server.url("/").uri(), fixture.httpClient),
                    null, fixture.httpClient, 1, 1, 10000, null));
            assertInertCoordinator(() -> new LargeSegmentSynchronizer(fixture.storage,
                    new LargeSegmentRfdClient(fixture.server.url("/").uri(), fixture.httpClient),
                    new LargeSegmentContentClient(fixture.httpClient), null, 1, 1, 10000, null));
            assertInertCoordinator(() -> new LargeSegmentSynchronizer(fixture.storage,
                    new LargeSegmentRfdClient(fixture.server.url("/").uri(), fixture.httpClient),
                    new LargeSegmentContentClient(fixture.httpClient), fixture.httpClient, 1, 1, 10000, null, null));
            Assert.assertEquals(0, fixture.server.getRequestCount());
        }
    }

    /** Covers safeCauseTypes. */
    @Test
    public void safeCauseTypesExcludeMessages() {
        String types = LargeSegmentSynchronizer.safeCauseTypes(new IOException("io", new RuntimeException("secret")));
        Assert.assertEquals("IOException,RuntimeException", types);
        Assert.assertFalse(types.contains("secret"));
        Assert.assertEquals("none", LargeSegmentSynchronizer.safeCauseTypes(null));
    }

    /** Covers terminalFailureLogsOmitExceptionCauses. */
    @Test
    public void terminalFailureLogsOmitExceptionCauses() throws Exception {
        Logger logger = Logger.getLogger(LargeSegmentSynchronizer.class);
        StringWriter output = new StringWriter();
        WriterAppender appender = new WriterAppender(new SimpleLayout(), output);
        logger.addAppender(appender);
        try (Fixture fixture = new Fixture(10000, new InMemoryLargeSegmentStorage(1), upperBound -> 1)) {
            String definition = "{\"v\":2,\"t\":\"LS_NEW_DEFINITION\",\"cn\":1,\"sn\":{\"u\":\""
                    + "http://user:secret@example.com/%zz?token=secret"
                    + "\",\"f\":0,\"c\":0,\"k\":1},\"dl\":[]}";
            for (int i = 0; i < 10; i++) {
                fixture.server.enqueue(new MockResponse().setBody(definition));
            }
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.server.getRequestCount() == 10);
            Thread.sleep(100);
            String log = output.toString();
            Assert.assertTrue(log.contains("invalid_url"));
            Assert.assertTrue(log.contains("IllegalArgumentException"));
            Assert.assertFalse(log.contains("secret"));
            Assert.assertFalse(log.contains("example.com"));
        } finally {
            logger.removeAppender(appender);
            appender.close();
        }
    }

    /** Covers capacityAdmissionFailureDoesNotDownloadOrRetryImmediately. */
    @Test
    public void capacityAdmissionFailureDoesNotDownloadOrRetryImmediately() throws Exception {
        Logger logger = Logger.getLogger(InMemoryLargeSegmentStorage.class);
        StringWriter output = new StringWriter();
        WriterAppender appender = new WriterAppender(new SimpleLayout(), output);
        logger.addAppender(appender);
        try (Fixture fixture = new Fixture(10000)) {
            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinition(fixture, 1, "/unused", 2)));
            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinition(fixture, 1, "/unused", 2)));
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.storage.contains("seg", "a").state()
                    == LargeSegmentConsumerStorage.State.CAPACITY_EXCEEDED);
            fixture.synchronizer.sweep();
            await(() -> fixture.server.getRequestCount() == 2);
            Thread.sleep(100);
            Assert.assertEquals(2, fixture.server.getRequestCount());
            Assert.assertEquals(1, output.toString().split("requires 2 keys, exceeding memory cap 1", -1).length - 1);
        } finally {
            logger.removeAppender(appender);
            appender.close();
        }
    }

    /** Covers definitionUpdateFiltersUnreferencedAndStaleEntries. */
    @Test
    public void definitionUpdateFiltersUnreferencedAndStaleEntries() throws Exception {
        try (Fixture fixture = new Fixture(10000)) {
            fixture.server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    return new MockResponse().setResponseCode(304);
                }
            });
            fixture.synchronizer.onDefinitionUpdate("unreferenced", 1, 0);
            Assert.assertEquals(0, fixture.server.getRequestCount());
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.server.getRequestCount() == 1);
            fixture.synchronizer.onDefinitionUpdate("seg", -1, 0);
            Thread.sleep(50);
            Assert.assertEquals(1, fixture.server.getRequestCount());
            fixture.synchronizer.onDefinitionUpdate("seg", 0, 0);
            await(() -> fixture.server.getRequestCount() == 2);
        }
    }

    /** Covers definitionUpdateUsesHalfOpenRandomDelay. */
    @Test
    public void definitionUpdateUsesHalfOpenRandomDelay() throws Exception {
        try (Fixture fixture = new Fixture(10000, new InMemoryLargeSegmentStorage(1), upperBound -> upperBound - 1)) {
            fixture.server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    return new MockResponse().setResponseCode(304);
                }
            });
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.server.getRequestCount() == 1);
            long started = System.nanoTime();
            fixture.synchronizer.onDefinitionUpdate("seg", 1, 100);
            Thread.sleep(20);
            Assert.assertEquals(1, fixture.server.getRequestCount());
            await(() -> fixture.server.getRequestCount() == 2);
            Assert.assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) >= 80);
        }
    }

    /** Covers debouncedSweepRunsOnce. */
    @Test
    public void debouncedSweepRunsOnce() throws Exception {
        try (Fixture fixture = new Fixture(50)) {
            fixture.server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    return new MockResponse().setResponseCode(304);
                }
            });
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.server.getRequestCount() == 1);
            fixture.synchronizer.debouncedSweep();
            fixture.synchronizer.debouncedSweep();
            fixture.synchronizer.debouncedSweep();
            await(() -> fixture.server.getRequestCount() == 2);
            Thread.sleep(150);
            Assert.assertEquals(2, fixture.server.getRequestCount());
        }
    }

    /** Covers definitionUpdatesCoalescePendingPush. */
    @Test
    public void definitionUpdatesCoalescePendingPush() throws Exception {
        try (Fixture fixture = new Fixture(500, new InMemoryLargeSegmentStorage(1), upperBound -> upperBound - 1)) {
            fixture.server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    return new MockResponse().setResponseCode(304);
                }
            });
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.server.getRequestCount() == 1);
            for (int changeNumber = 1; changeNumber <= 10; changeNumber++) {
                fixture.synchronizer.onDefinitionUpdate("seg", changeNumber, 500);
            }
            fixture.synchronizer.onDefinitionUpdate("seg", 5, 500);
            Thread.sleep(100);
            Assert.assertEquals(1, fixture.server.getRequestCount());
            await(() -> fixture.server.getRequestCount() == 2);
            Thread.sleep(550);
            Assert.assertEquals(2, fixture.server.getRequestCount());
        }
    }

    /** Covers pendingPushIsNotEvictedAsIdle. */
    @Test
    public void pendingPushIsNotEvictedAsIdle() throws Exception {
        try (Fixture fixture = new Fixture(10000, new InMemoryLargeSegmentStorage(1), upperBound -> upperBound - 1)) {
            fixture.server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    return new MockResponse().setResponseCode(304);
                }
            });
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.server.getRequestCount() == 1);
            Field slotsField = LargeSegmentSynchronizer.class.getDeclaredField("_slots");
            slotsField.setAccessible(true);
            @SuppressWarnings("unchecked")
            java.util.Map<String, Object> slots =
                    (java.util.Map<String, Object>) slotsField.get(fixture.synchronizer);
            java.lang.reflect.Constructor<?> slotConstructor = slots.get("seg").getClass()
                    .getDeclaredConstructor(String.class);
            slotConstructor.setAccessible(true);
            int idle = 0;
            while (slots.size() < 10001) {
                String name = "idle-" + idle++;
                slots.put(name, slotConstructor.newInstance(name));
            }

            fixture.synchronizer.onDefinitionUpdate("seg", 1, 200);

            Assert.assertEquals(10000, slots.size());
            Assert.assertNotNull(slots.get("seg"));
            Assert.assertNotNull(pushTask(fixture));
            fixture.synchronizer.onDefinitionsChanged(Collections.emptySet());
            Thread.sleep(300);
            Assert.assertEquals(1, fixture.server.getRequestCount());
        }
    }

    /** Covers stalePushCallbackDoesNotOrphanReplacement. */
    @Test
    public void stalePushCallbackDoesNotOrphanReplacement() throws Exception {
        CountDownLatch oldCallbackStarted = new CountDownLatch(1);
        CountDownLatch releaseOldCallback = new CountDownLatch(1);
        AtomicBoolean armOldCallback = new AtomicBoolean();
        Runnable beforeSlotLock = () -> {
            if (!armOldCallback.get()) {
                return;
            }
            oldCallbackStarted.countDown();
            try {
                Assert.assertTrue(releaseOldCallback.await(2, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        };
        try (Fixture fixture = new Fixture(10000, new InMemoryLargeSegmentStorage(1),
                upperBound -> upperBound - 1, null, beforeSlotLock)) {
            fixture.server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    return new MockResponse().setResponseCode(304);
                }
            });
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.server.getRequestCount() == 1);

            armOldCallback.set(true);
            fixture.synchronizer.onDefinitionUpdate("seg", 1, 1);
            Assert.assertTrue(oldCallbackStarted.await(1, TimeUnit.SECONDS));
            ScheduledFuture<?> oldTask = pushTask(fixture);
            fixture.synchronizer.onDefinitionUpdate("seg", 2, 500);
            armOldCallback.set(false);
            releaseOldCallback.countDown();
            await(oldTask::isDone);

            fixture.synchronizer.onDefinitionsChanged(Collections.emptySet());
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.server.getRequestCount() == 2);
            Thread.sleep(600);
            Assert.assertEquals(2, fixture.server.getRequestCount());
        } finally {
            releaseOldCallback.countDown();
        }
    }

    /** Covers removedReferenceCancelsPendingPush. */
    @Test
    public void removedReferenceCancelsPendingPush() throws Exception {
        try (Fixture fixture = new Fixture(10000, new InMemoryLargeSegmentStorage(1), upperBound -> upperBound - 1)) {
            fixture.server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    return new MockResponse().setResponseCode(304);
                }
            });
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.server.getRequestCount() == 1);
            fixture.synchronizer.onDefinitionUpdate("seg", 1, 200);
            fixture.synchronizer.onDefinitionsChanged(Collections.emptySet());
            Thread.sleep(300);
            Assert.assertEquals(1, fixture.server.getRequestCount());
        }
    }

    /** Covers shutdownCancelsPendingPush. */
    @Test
    public void shutdownCancelsPendingPush() throws Exception {
        try (Fixture fixture = new Fixture(10000, new InMemoryLargeSegmentStorage(1), upperBound -> upperBound - 1)) {
            fixture.server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    return new MockResponse().setResponseCode(304);
                }
            });
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            await(() -> fixture.server.getRequestCount() == 1);
            fixture.synchronizer.onDefinitionUpdate("seg", 1, 200);
            fixture.synchronizer.debouncedSweep();
            fixture.synchronizer.shutdown();
            Thread.sleep(300);
            Assert.assertEquals(1, fixture.server.getRequestCount());
        }
    }

    private static void assertInertCoordinator(Supplier<LargeSegmentSynchronizer> constructor) {
        LargeSegmentSynchronizer coordinator = constructor.get();
        coordinator.onDefinitionsChanged(Collections.singleton("seg"));
        coordinator.sweep();
        coordinator.onCorrupt("seg");
        coordinator.onTokenRefresh();
        coordinator.onDefinitionUpdate("seg", 1, 0);
        coordinator.debouncedSweep();
        coordinator.startPolling();
        coordinator.stopPolling();
        coordinator.shutdown();
        Assert.assertTrue(largeSegmentsReady(coordinator));
    }

    /** Verifies large-segment push notifications update the aggregate SSE counter. */
    @Test
    public void pushNotificationRecordsTelemetry() throws Exception {
        Fixture fixture = new Fixture(10_000);
        try {
            TelemetryRuntimeProducer telemetry = Mockito.mock(TelemetryRuntimeProducer.class);
            LargeSegmentSynchronizer synchronizer = new LargeSegmentSynchronizer(telemetry, fixture.storage,
                    new LargeSegmentRfdClient(fixture.server.url("/").uri(), fixture.httpClient),
                    new LargeSegmentContentClient(fixture.httpClient), fixture.httpClient,
                    1, 2, 10_000, Executors.defaultThreadFactory());
            try {
                synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
                synchronizer.onDefinitionUpdate("seg", 1, 0);
            } finally {
                synchronizer.shutdown();
            }

            Mockito.verify(telemetry).recordLargeSegmentUpdateFromSSE();
        } finally {
            fixture.close();
        }
    }

    /** Verifies last sync is recorded after a successful storage commit. */
    @Test
    public void committedSynchronizationRecordsLastSync() throws Exception {
        Fixture fixture = new Fixture(10_000);
        try {
            TelemetryRuntimeProducer telemetry = Mockito.mock(TelemetryRuntimeProducer.class);
            LargeSegmentSynchronizer synchronizer = new LargeSegmentSynchronizer(telemetry, fixture.storage,
                    new LargeSegmentRfdClient(fixture.server.url("/").uri(), fixture.httpClient),
                    new LargeSegmentContentClient(fixture.httpClient), fixture.httpClient,
                    1, 2, 10_000, Executors.defaultThreadFactory());
            fixture.server.enqueue(new MockResponse().setBody("{\"v\":2,\"t\":\"LS_EMPTY\",\"cn\":8}"));
            try {
                synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
                Mockito.verify(telemetry, Mockito.timeout(1000)).recordLargeSegmentSuccessfulSync(Mockito.anyLong());
            } finally {
                synchronizer.shutdown();
            }
        } finally {
            fixture.close();
        }
    }

    /** Verifies storage failures do not advance last sync. */
    @Test
    public void storageFailureDoesNotRecordLastSync() throws Exception {
        InMemoryLargeSegmentStorage storage = Mockito.spy(new InMemoryLargeSegmentStorage(10));
        Mockito.doReturn(new LargeSegmentProducerStorage.Error("storage", null)).when(storage)
                .setEmpty(Mockito.any(LargeSegmentProducerStorage.CommitToken.class),
                        Mockito.eq("seg"), Mockito.anyLong(), Mockito.anyLong());
        Fixture fixture = new Fixture(10_000, storage);
        try {
            TelemetryRuntimeProducer telemetry = Mockito.mock(TelemetryRuntimeProducer.class);
            LargeSegmentSynchronizer synchronizer = new LargeSegmentSynchronizer(telemetry, storage,
                    new LargeSegmentRfdClient(fixture.server.url("/").uri(), fixture.httpClient),
                    new LargeSegmentContentClient(fixture.httpClient), fixture.httpClient,
                    1, 2, 10_000, Executors.defaultThreadFactory());
            fixture.server.enqueue(new MockResponse().setBody("{\"v\":2,\"t\":\"LS_EMPTY\",\"cn\":8}"));
            try {
                synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
                Mockito.verify(storage, Mockito.timeout(1000)).setEmpty(
                        Mockito.any(LargeSegmentProducerStorage.CommitToken.class), Mockito.eq("seg"),
                        Mockito.anyLong(), Mockito.anyLong());
                Mockito.verify(telemetry, Mockito.never()).recordLargeSegmentSuccessfulSync(Mockito.anyLong());
            } finally {
                synchronizer.shutdown();
            }
        } finally {
            fixture.close();
        }
    }

    /** Verifies permanent HTTP configuration errors do not schedule retries. */
    @Test
    public void missingDependenciesAreTerminal() throws Exception {
        InMemoryLargeSegmentStorage storage = Mockito.spy(new InMemoryLargeSegmentStorage(10));
        LargeSegmentHttpClient httpClient = new LargeSegmentHttpClient(null, null);
        LargeSegmentSynchronizer synchronizer = new LargeSegmentSynchronizer(storage,
                new LargeSegmentRfdClient(URI.create("http://localhost"), httpClient),
                new LargeSegmentContentClient(httpClient), httpClient,
                1, 2, 10_000, Executors.defaultThreadFactory(), upperBound -> 1);
        try {
            synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            Mockito.verify(storage, Mockito.timeout(1000)).commitToken("seg");
            Thread.sleep(50);
            Mockito.verify(storage, Mockito.times(1)).commitToken("seg");
        } finally {
            synchronizer.shutdown();
        }
    }

    /** Verifies the default temp-file capability delegates to the legacy download method. */
    @Test
    public void defaultDownloaderKeepsLegacyDownloadPath() {
        LargeSegmentSynchronizer.ContentDownloader downloader = (file, cancelled) ->
                new LargeSegmentContentResult.Failure("legacy", null, null);

        LargeSegmentContentResult result = downloader.downloadToDirectory(null, () -> false, null);

        Assert.assertEquals("legacy", ((LargeSegmentContentResult.Failure) result).reason());
    }

    /** Verifies shutdown preserves the caller's interrupted status. */
    @Test
    public void shutdownPreservesInterruption() throws Exception {
        CountDownLatch downloadStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        LargeSegmentSynchronizer.ContentDownloader content = (file, cancelled) -> {
            downloadStarted.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new LargeSegmentContentResult.Failure("cancelled", null, null);
        };
        Fixture fixture = new Fixture(10_000, new InMemoryLargeSegmentStorage(10), upperBound -> 1, content);
        try {
            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinition(fixture, 1, "/snapshot", 1)));
            fixture.server.enqueue(new MockResponse().setBody("a\n"));
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            Assert.assertTrue(downloadStarted.await(5, TimeUnit.SECONDS));
            Thread.currentThread().interrupt();
            try {
                fixture.synchronizer.shutdown();
            } finally {
                Assert.assertTrue(Thread.interrupted());
            }
        } finally {
            release.countDown();
            fixture.close();
        }
    }

    /** Verifies shutdown bounds its wait when writer work ignores interruption. */
    @Test
    public void shutdownTimesOutWhenWriterDoesNotStop() throws Exception {
        CountDownLatch downloadStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch contentReturned = new CountDownLatch(1);
        LargeSegmentSynchronizer.ContentDownloader content = (file, cancelled) -> {
            downloadStarted.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            contentReturned.countDown();
            return new LargeSegmentContentResult.Failure("cancelled", null, null);
        };
        Fixture fixture = new Fixture(10_000, new InMemoryLargeSegmentStorage(10), upperBound -> 1, content);
        ExecutorService closer = Executors.newSingleThreadExecutor();
        try {
            Assert.assertTrue(fixture.storage.applySnapshot("seg", -1, 1, 1,
                    new ByteArrayInputStream("a\n".getBytes(StandardCharsets.UTF_8)))
                    instanceof LargeSegmentProducerStorage.Committed);
            fixture.server.enqueue(new MockResponse().setBody(snapshotDefinition(fixture, 1, "/snapshot", 1)));
            fixture.server.enqueue(new MockResponse().setBody("a\n"));
            fixture.synchronizer.onDefinitionsChanged(Collections.singleton("seg"));
            Assert.assertTrue(downloadStarted.await(5, TimeUnit.SECONDS));
            Future<?> shutdown = closer.submit(fixture.synchronizer::shutdown);
            shutdown.get(7, TimeUnit.SECONDS);
            Assert.assertTrue(shutdown.isDone());
            release.countDown();
            Assert.assertTrue(contentReturned.await(5, TimeUnit.SECONDS));
            Thread.sleep(100);
            Assert.assertTrue(fixture.storage.contains("seg", "a").isMember());
        } finally {
            release.countDown();
            closer.shutdownNow();
            fixture.close();
        }
    }

    private static boolean largeSegmentsReady(LargeSegmentSynchronizer synchronizer) {
        try {
            return synchronizer.waitUntilReady(0);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadline) {
                Assert.fail("Condition was not met within " + TIMEOUT_MS + "ms");
            }
            Thread.sleep(10);
        }
    }

    private static String snapshotDefinition(Fixture fixture, long cn, String path, int keys) {
        return "{\"v\":2,\"t\":\"LS_NEW_DEFINITION\",\"cn\":" + cn
                + ",\"sn\":{\"u\":\"" + fixture.server.url(path) + "\",\"f\":0,\"c\":0,\"k\":" + keys + "},\"dl\":[]}";
    }

    private static String snapshotDefinitionWithSize(Fixture fixture, long size) {
        return "{\"v\":2,\"t\":\"LS_NEW_DEFINITION\",\"cn\":1,\"sn\":{\"u\":\""
                + fixture.server.url("/unused") + "\",\"f\":0,\"c\":0,\"k\":1,\"s\":" + size + "},\"dl\":[]}";
    }

    private static String twoHopDeltaDefinition(Fixture fixture) {
        return "{\"v\":2,\"t\":\"LS_NEW_DEFINITION\",\"cn\":7,\"sn\":{\"u\":\""
                + fixture.server.url("/snapshot7") + "\",\"f\":0,\"c\":0,\"k\":1},\"dl\":["
                + "{\"u\":\"" + fixture.server.url("/delta6") + "\",\"f\":0,\"c\":0,\"k\":1,\"sc\":5,\"tc\":6},"
                + "{\"u\":\"" + fixture.server.url("/delta7") + "\",\"f\":0,\"c\":0,\"k\":1,\"sc\":6,\"tc\":7}]}";
    }

    private static String deltaDefinition(Fixture fixture, long cn, long sc, long tc,
                                          String deltaPath, String snapshotPath) {
        return "{\"v\":2,\"t\":\"LS_NEW_DEFINITION\",\"cn\":" + cn
                + ",\"sn\":{\"u\":\"" + fixture.server.url(snapshotPath) + "\",\"f\":0,\"c\":0,\"k\":1}"
                + ",\"dl\":[{\"u\":\"" + fixture.server.url(deltaPath)
                + "\",\"f\":0,\"c\":0,\"k\":1,\"sc\":" + sc + ",\"tc\":" + tc + "}]}";
    }

    private static ScheduledFuture<?> pushTask(Fixture fixture) {
        try {
            Field slotsField = LargeSegmentSynchronizer.class.getDeclaredField("_slots");
            slotsField.setAccessible(true);
            Object slot = ((java.util.Map<?, ?>) slotsField.get(fixture.synchronizer)).get("seg");
            Field pushTaskField = slot.getClass().getDeclaredField("_pushTask");
            pushTaskField.setAccessible(true);
            return (ScheduledFuture<?>) pushTaskField.get(slot);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static int slotCount(Fixture fixture) {
        try {
            Field slotsField = LargeSegmentSynchronizer.class.getDeclaredField("_slots");
            slotsField.setAccessible(true);
            return ((java.util.Map<?, ?>) slotsField.get(fixture.synchronizer)).size();
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static final class Fixture implements AutoCloseable {
        final MockWebServer server = new MockWebServer();
        final LargeSegmentHttpClient httpClient;
        final TokenSource tokens;
        final InMemoryLargeSegmentStorage storage;
        final LargeSegmentSynchronizer synchronizer;

        Fixture(long pollingIntervalMs) throws Exception {
            this(pollingIntervalMs, new InMemoryLargeSegmentStorage(1));
        }

        Fixture(long pollingIntervalMs, InMemoryLargeSegmentStorage storage) throws Exception {
            this(pollingIntervalMs, storage, upperBound -> Math.max(1, upperBound / 2));
        }

        Fixture(long pollingIntervalMs, InMemoryLargeSegmentStorage storage, LongUnaryOperator jitter) throws Exception {
            this(pollingIntervalMs, storage, jitter, null);
        }

        Fixture(long pollingIntervalMs, InMemoryLargeSegmentStorage storage, LongUnaryOperator jitter,
                LargeSegmentSynchronizer.ContentDownloader contentClient) throws Exception {
            this(pollingIntervalMs, storage, jitter, contentClient, null);
        }

        Fixture(long pollingIntervalMs, InMemoryLargeSegmentStorage storage, LongUnaryOperator jitter,
                LargeSegmentSynchronizer.ContentDownloader contentClient, Runnable beforeSlotLock) throws Exception {
            this.storage = storage;
            server.start();
            tokens = Mockito.mock(TokenSource.class);
            Mockito.when(tokens.current()).thenReturn(new Grant("jwt", Long.MAX_VALUE, null));
            httpClient = new LargeSegmentHttpClient(HttpClients.custom()
                    .disableAutomaticRetries().disableContentCompression().disableRedirectHandling().build(), tokens);
            LargeSegmentSynchronizer.ContentDownloader downloader = contentClient;
            if (downloader == null) {
                downloader = new LargeSegmentContentClient(httpClient)::download;
            }
            synchronizer = new LargeSegmentSynchronizer(storage,
                    new LargeSegmentRfdClient(server.url("/").uri(), httpClient),
                    downloader, httpClient, 1, 2, pollingIntervalMs, Executors.defaultThreadFactory(), jitter,
                    beforeSlotLock);
        }

        @Override
        public void close() throws Exception {
            synchronizer.shutdown();
            server.shutdown();
        }
    }
}
