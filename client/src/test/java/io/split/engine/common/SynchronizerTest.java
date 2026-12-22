package io.split.engine.common;

import io.split.auth.Grant;
import io.split.auth.TokenSource;
import io.split.client.events.EventsTask;
import io.split.client.impressions.ImpressionsManager;
import io.split.client.impressions.UniqueKeysTracker;
import io.split.client.interceptors.FlagSetsFilter;
import io.split.client.interceptors.FlagSetsFilterImpl;
import io.split.client.lifecycle.SdkEventsNotifier;
import io.split.client.largesegments.LargeSegmentContentClient;
import io.split.client.largesegments.LargeSegmentHttpClient;
import io.split.client.largesegments.LargeSegmentRfdClient;
import io.split.client.largesegments.LargeSegmentSynchronizer;
import io.split.engine.segments.SegmentChangeFetcher;
import io.split.engine.segments.SegmentSynchronizationTaskImp;
import io.split.storages.*;
import io.split.storages.memory.InMemoryCacheImp;
import io.split.storages.memory.InMemoryLargeSegmentStorage;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import io.split.engine.experiments.FetchResult;
import io.split.engine.experiments.SplitFetcherImp;
import io.split.engine.experiments.SplitSynchronizationTask;
import io.split.engine.segments.SegmentFetcher;
import io.split.engine.segments.SegmentSynchronizationTask;
import io.split.telemetry.storage.TelemetryRuntimeProducer;
import io.split.telemetry.synchronizer.TelemetrySyncTask;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.mockito.internal.matchers.Any;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.mockito.Mockito.when;

public class SynchronizerTest {
    private static final FlagSetsFilter FLAG_SETS_FILTER = new FlagSetsFilterImpl(new HashSet<>());
    private SplitSynchronizationTask _refreshableSplitFetcherTask;
    private SegmentSynchronizationTask _segmentFetcher;
    private SplitFetcherImp _splitFetcher;
    private SplitCacheProducer _splitCacheProducer;
    private RuleBasedSegmentCacheProducer _ruleBasedSegmentCacheProducer;
    private Synchronizer _synchronizer;
    private SegmentCacheProducer _segmentCacheProducer;
    private SplitTasks _splitTasks;
    private TelemetrySyncTask _telemetrySyncTask;
    private ImpressionsManager _impressionsManager;
    private EventsTask _eventsTask;
    private UniqueKeysTracker _uniqueKeysTracker;

    @Before
    public void beforeMethod() {
        _refreshableSplitFetcherTask = Mockito.mock(SplitSynchronizationTask.class);
        _segmentFetcher = Mockito.mock(SegmentSynchronizationTask.class);
        _splitFetcher = Mockito.mock(SplitFetcherImp.class);
        _ruleBasedSegmentCacheProducer = Mockito.mock(RuleBasedSegmentCacheProducer.class);
        _splitCacheProducer = Mockito.mock(SplitCacheProducer.class);
        _segmentCacheProducer = Mockito.mock(SegmentCache.class);
        _telemetrySyncTask = Mockito.mock(TelemetrySyncTask.class);
        _impressionsManager = Mockito.mock(ImpressionsManager.class);
        _eventsTask = Mockito.mock(EventsTask.class);
        _uniqueKeysTracker = Mockito.mock(UniqueKeysTracker.class);

        _splitTasks = SplitTasks.build(_refreshableSplitFetcherTask, _segmentFetcher, _impressionsManager, _eventsTask, _telemetrySyncTask, _uniqueKeysTracker);

        _synchronizer = new SynchronizerImp(_splitTasks, _splitFetcher, _splitCacheProducer, _segmentCacheProducer, _ruleBasedSegmentCacheProducer, 50, 10, 5, new HashSet<>());
    }

    @Test
    public void syncAll() throws InterruptedException {
        Mockito.when(_splitFetcher.forceRefresh(Mockito.anyObject())).thenReturn(new FetchResult(true, false, new HashSet<>()));
        Mockito.when(_segmentFetcher.fetchAllSynchronous()).thenReturn(true);
        _synchronizer.syncAll();

        Thread.sleep(1000);
        Mockito.verify(_splitFetcher, Mockito.times(1)).forceRefresh(Mockito.anyObject());
        Mockito.verify(_segmentFetcher, Mockito.times(1)).fetchAllSynchronous();
    }

    /** Covers already-satisfied large-segment reconciliation. */
    @Test
    public void alreadySatisfiedRefreshStillReconcilesLargeSegments() {
        Mockito.when(_splitCacheProducer.getChangeNumber()).thenReturn(5L);
        Mockito.when(_ruleBasedSegmentCacheProducer.getChangeNumber()).thenReturn(5L);
        AtomicInteger notifications = new AtomicInteger();
        SynchronizerImp synchronizer = new SynchronizerImp(_splitTasks, _splitFetcher, _splitCacheProducer,
                _segmentCacheProducer, _ruleBasedSegmentCacheProducer, 50, 10, 5, new HashSet<>()) {
            @Override
            public void onDefinitionsChanged() {
                notifications.incrementAndGet();
            }
        };

        synchronizer.refreshSplits(4L, 4L);

        Assert.assertEquals(1, notifications.get());
        Mockito.verify(_splitFetcher, Mockito.never()).forceRefresh(Mockito.anyObject());
    }

    /** Covers shared callback use and failure containment. */
    @Test
    public void sharedDefinitionCallbackIsUsedAndContained() {
        Runnable callback = Mockito.mock(Runnable.class);
        SynchronizerImp synchronizer = new SynchronizerImp(_splitTasks, _splitFetcher, _splitCacheProducer,
                _segmentCacheProducer, _ruleBasedSegmentCacheProducer, 50, 10, 5, new HashSet<>(),
                SdkEventsNotifier.NOOP, null, callback);

        synchronizer.onDefinitionsChanged();
        Mockito.doThrow(new RuntimeException("callback failure")).when(callback).run();
        synchronizer.onDefinitionsChanged();

        Mockito.verify(callback, Mockito.times(2)).run();
        Mockito.verify(_splitCacheProducer, Mockito.never()).getLargeSegments();
    }

    /** Covers merged flag and rule-based large-segment references. */
    @Test
    public void onDefinitionsChangedMergesSplitAndRuleBasedLargeSegments() throws Exception {
        MockWebServer server = new MockWebServer();
        server.start();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                return new MockResponse().setResponseCode(304);
            }
        });
        TokenSource tokens = Mockito.mock(TokenSource.class);
        Mockito.when(tokens.current()).thenReturn(new Grant("jwt", Long.MAX_VALUE, null));
        LargeSegmentHttpClient httpClient = new LargeSegmentHttpClient(HttpClients.custom()
                .disableAutomaticRetries().disableContentCompression().disableRedirectHandling().build(), tokens);
        InMemoryLargeSegmentStorage storage = Mockito.spy(new InMemoryLargeSegmentStorage(10));
        LargeSegmentSynchronizer coordinator = new LargeSegmentSynchronizer(storage,
                new LargeSegmentRfdClient(server.url("/").uri(), httpClient),
                new LargeSegmentContentClient(httpClient), httpClient, 1, 2, 1, null);
        try {
            Mockito.when(_splitCacheProducer.getLargeSegments()).thenReturn(Collections.emptySet());
            new SynchronizerImp(_splitTasks, _splitFetcher, _splitCacheProducer, _segmentCacheProducer,
                    _ruleBasedSegmentCacheProducer, 50, 10, 5, new HashSet<>(), SdkEventsNotifier.NOOP, coordinator)
                    .onDefinitionsChanged();

            RuleBasedSegmentCache ruleBasedSegmentCache = Mockito.mock(RuleBasedSegmentCache.class);
            Mockito.when(_splitCacheProducer.getLargeSegments()).thenReturn(Stream.of("fromSplit").collect(Collectors.toSet()));
            Mockito.when(ruleBasedSegmentCache.getLargeSegments()).thenReturn(Stream.of("fromRbs").collect(Collectors.toSet()));
            SynchronizerImp synchronizer = new SynchronizerImp(_splitTasks, _splitFetcher, _splitCacheProducer,
                    _segmentCacheProducer, ruleBasedSegmentCache, 50, 10, 5, new HashSet<>(),
                    SdkEventsNotifier.NOOP, coordinator);
            synchronizer.onDefinitionsChanged();
            Mockito.verify(storage, Mockito.timeout(1000).atLeast(2)).changeNumber("fromSplit");
            Mockito.verify(storage, Mockito.timeout(1000).atLeast(2)).changeNumber("fromRbs");
            synchronizer.sweepLargeSegments();

            List<String> paths = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                RecordedRequest request = server.takeRequest(1, java.util.concurrent.TimeUnit.SECONDS);
                Assert.assertNotNull(request);
                paths.add(request.getPath());
            }
            Assert.assertEquals(2, Collections.frequency(paths, "/v2/largeSegmentDefinition/fromSplit"));
            Assert.assertEquals(2, Collections.frequency(paths, "/v2/largeSegmentDefinition/fromRbs"));

            synchronizer.onLargeSegmentDefinitionUpdateError();
            RecordedRequest fallback = server.takeRequest(1, java.util.concurrent.TimeUnit.SECONDS);
            Assert.assertNotNull(fallback);
            paths.add(fallback.getPath());
            Assert.assertTrue(fallback.getPath().startsWith("/v2/largeSegmentDefinition/"));
            Assert.assertEquals(5, paths.size());

            Mockito.when(_splitCacheProducer.getChangeNumber()).thenReturn(5L);
            Mockito.when(ruleBasedSegmentCache.getChangeNumber()).thenReturn(5L);
            Mockito.when(_splitCacheProducer.getLargeSegments()).thenThrow(new RuntimeException("cache failure"));
            synchronizer.refreshSplits(4L, 4L);
        } finally {
            coordinator.shutdown();
            server.shutdown();
        }
    }

    @Test
    public void testSyncAllSegments() throws InterruptedException, NoSuchFieldException, IllegalAccessException {
        SegmentSynchronizationTask segmentSynchronizationTask = new SegmentSynchronizationTaskImp(Mockito.mock(SegmentChangeFetcher.class),
                20L, 1, _segmentCacheProducer, Mockito.mock(TelemetryRuntimeProducer.class),
                Mockito.mock(SplitCacheConsumer.class), null, Mockito.mock(RuleBasedSegmentCache.class));
        Field synchronizerSegmentFetcher = SynchronizerImp.class.getDeclaredField("_segmentSynchronizationTaskImp");
        synchronizerSegmentFetcher.setAccessible(true);
        Field modifiersField = Field.class.getDeclaredField("modifiers");
        modifiersField.setAccessible(true);
        modifiersField.setInt(synchronizerSegmentFetcher, synchronizerSegmentFetcher.getModifiers() & ~Modifier.FINAL);
        synchronizerSegmentFetcher.set(_synchronizer, segmentSynchronizationTask);
        Mockito.when(_splitFetcher.forceRefresh(Mockito.anyObject())).thenReturn(new FetchResult(true, false, Stream.of("Segment1", "Segment2").collect(Collectors.toSet())));
        Mockito.when(_segmentFetcher.fetchAllSynchronous()).thenReturn(true);
        _synchronizer.syncAll();

        Thread.sleep(1000);
        Mockito.verify(_splitFetcher, Mockito.times(1)).forceRefresh(Mockito.anyObject());
        Assert.assertNotNull(segmentSynchronizationTask.getFetcher("Segment1"));
        Assert.assertNotNull(segmentSynchronizationTask.getFetcher("Segment2"));
    }

    @Test
    public void startPeriodicFetching() {
        _synchronizer.startPeriodicFetching();

        Mockito.verify(_refreshableSplitFetcherTask, Mockito.times(1)).start();
        Mockito.verify(_segmentFetcher, Mockito.times(1)).start();
    }

    @Test
    public void stopPeriodicFetching() {
        _synchronizer.stopPeriodicFetching();

        Mockito.verify(_refreshableSplitFetcherTask, Mockito.times(1)).stop();
        Mockito.verify(_segmentFetcher, Mockito.times(1)).stop();
    }

    @Test
    public void streamingRetryOnSplit() {
        when(_splitCacheProducer.getChangeNumber()).thenReturn(0l).thenReturn(0l).thenReturn(1l);
        when(_splitFetcher.forceRefresh(Mockito.anyObject())).thenReturn(new FetchResult(true, false, new HashSet<>()));
        _synchronizer.refreshSplits(1L, 0L);

        Mockito.verify(_splitCacheProducer, Mockito.times(3)).getChangeNumber();
    }

    @Test
    public void streamingRetryOnSegment() {
        SegmentFetcher fetcher = Mockito.mock(SegmentFetcher.class);
        when(_segmentFetcher.getFetcher(Mockito.anyString())).thenReturn(fetcher);
        when(_segmentCacheProducer.getChangeNumber(Mockito.anyString())).thenReturn(0l).thenReturn(0l).thenReturn(1l);
        _synchronizer.refreshSegment("Segment",1l);

        Mockito.verify(_segmentCacheProducer, Mockito.times(3)).getChangeNumber(Mockito.anyString());
    }

    @Test
    public void streamingRetryOnSplitAndSegment() {
        when(_splitCacheProducer.getChangeNumber()).thenReturn(0l).thenReturn(0l).thenReturn(1l);
        Set<String> segments = new HashSet<>();
        segments.add("segment1");
        segments.add("segment2");
        when(_splitFetcher.forceRefresh(Mockito.anyObject())).thenReturn(new FetchResult(true, false, segments));
        SegmentFetcher fetcher = Mockito.mock(SegmentFetcher.class);
        when(_segmentCacheProducer.getChangeNumber(Mockito.anyString())).thenReturn(0l).thenReturn(0l).thenReturn(1l);
        when(_segmentFetcher.getFetcher(Mockito.anyString())).thenReturn(fetcher);
        _synchronizer.refreshSplits(1L, 0L);

        Mockito.verify(_splitCacheProducer, Mockito.times(3)).getChangeNumber();
        Mockito.verify(_segmentFetcher, Mockito.times(2)).getFetcher(Mockito.anyString());
    }

    @Test
    public void testCDNBypassIsRequestedAfterNFailures() {
        SplitCache cache = new InMemoryCacheImp(FLAG_SETS_FILTER);
        Synchronizer imp = new SynchronizerImp(_splitTasks,
                _splitFetcher,
                cache,
                _segmentCacheProducer,
                _ruleBasedSegmentCacheProducer,
                50,
                3,
                1,
                new HashSet<>());

        ArgumentCaptor<FetchOptions> optionsCaptor = ArgumentCaptor.forClass(FetchOptions.class);
        AtomicInteger calls = new AtomicInteger();
        Mockito.doAnswer(invocationOnMock -> {
            calls.getAndIncrement();
            switch (calls.get()) {
                case 4: cache.setChangeNumber(123);
            }
            return new FetchResult(true, false, new HashSet<>());
        }).when(_splitFetcher).forceRefresh(optionsCaptor.capture());

        imp.refreshSplits(123L, 0L);

        List<FetchOptions> options = optionsCaptor.getAllValues();
        Assert.assertEquals(options.size(), 4);
        Assert.assertFalse(options.get(0).hasCustomCN());
        Assert.assertFalse(options.get(1).hasCustomCN());
        Assert.assertFalse(options.get(2).hasCustomCN());
        Assert.assertTrue(options.get(3).hasCustomCN());
    }

    @Test
    public void testCDNBypassRequestLimitAndBackoff() throws NoSuchFieldException, IllegalAccessException {
        SplitCache cache = new InMemoryCacheImp(FLAG_SETS_FILTER);
        Synchronizer imp = new SynchronizerImp(_splitTasks,
                _splitFetcher,
                cache,
                _segmentCacheProducer,
                _ruleBasedSegmentCacheProducer,
                50,
                3,
                1,
                new HashSet<>());

        ArgumentCaptor<FetchOptions> optionsCaptor = ArgumentCaptor.forClass(FetchOptions.class);
        AtomicInteger calls = new AtomicInteger();
        Mockito.doAnswer(invocationOnMock -> {
            calls.getAndIncrement();
            switch (calls.get()) {
                case 14: Assert.assertTrue(false); // should never get here
            }
            return null;
        }).when(_splitFetcher).forceRefresh(optionsCaptor.capture());

        // Before executing, we'll update the backoff via reflection, to avoid waiting minutes for the test to run.
        Field backoffBase = SynchronizerImp.class.getDeclaredField("ON_DEMAND_FETCH_BACKOFF_BASE_MS");
        backoffBase.setAccessible(true);
        Field modifiersField = Field.class.getDeclaredField("modifiers");
        modifiersField.setAccessible(true);
        modifiersField.setInt(backoffBase, backoffBase.getModifiers() & ~Modifier.FINAL);
        backoffBase.set(imp, 1); // 1ms

        long before = System.currentTimeMillis();
        imp.refreshSplits(1L, 0L);
        long after = System.currentTimeMillis();

        List<FetchOptions> options = optionsCaptor.getAllValues();
        Assert.assertEquals(options.size(), 13);
        Assert.assertFalse(options.get(0).hasCustomCN());
        Assert.assertFalse(options.get(1).hasCustomCN());
        Assert.assertFalse(options.get(2).hasCustomCN());
        Assert.assertTrue(options.get(3).hasCustomCN());
        Assert.assertTrue(options.get(4).hasCustomCN());
        Assert.assertTrue(options.get(5).hasCustomCN());
        Assert.assertTrue(options.get(6).hasCustomCN());
        Assert.assertTrue(options.get(7).hasCustomCN());
        Assert.assertTrue(options.get(8).hasCustomCN());
        Assert.assertTrue(options.get(9).hasCustomCN());
        Assert.assertTrue(options.get(10).hasCustomCN());
        Assert.assertTrue(options.get(11).hasCustomCN());
        Assert.assertTrue(options.get(12).hasCustomCN());
        
        Assert.assertEquals(calls.get(), 13);
        long minDiffExpected = 1 + 2 + 4 + 8 + 16 + 32 + 64 + 128 + 256;
        Assert.assertTrue((after - before) > minDiffExpected);
    }

    @Test
    public void testCDNBypassRequestLimitAndForSegmentsBackoff() throws NoSuchFieldException, IllegalAccessException {
        SplitCache cache = new InMemoryCacheImp(FLAG_SETS_FILTER);
        Synchronizer imp = new SynchronizerImp(_splitTasks,
                _splitFetcher,
                cache,
                _segmentCacheProducer,
                _ruleBasedSegmentCacheProducer,
                50,
                3,
                1,
                new HashSet<>());

        SegmentFetcher fetcher = Mockito.mock(SegmentFetcher.class);
        when(_segmentFetcher.getFetcher("someSegment")).thenReturn(fetcher);

        ArgumentCaptor<FetchOptions> optionsCaptor = ArgumentCaptor.forClass(FetchOptions.class);
        AtomicInteger calls = new AtomicInteger();
        Mockito.doAnswer(invocationOnMock -> {
            calls.getAndIncrement();
            switch (calls.get()) {
                case 14: Assert.assertTrue(false); // should never get here
            }
            return null;
        }).when(fetcher).fetch(optionsCaptor.capture());

        // Before executing, we'll update the backoff via reflection, to avoid waiting minutes for the test to run.
        Field backoffBase = SynchronizerImp.class.getDeclaredField("ON_DEMAND_FETCH_BACKOFF_BASE_MS");
        backoffBase.setAccessible(true);
        Field modifiersField = Field.class.getDeclaredField("modifiers");
        modifiersField.setAccessible(true);
        modifiersField.setInt(backoffBase, backoffBase.getModifiers() & ~Modifier.FINAL);
        backoffBase.set(imp, 1); // 1ms

        long before = System.currentTimeMillis();
        imp.refreshSegment("someSegment",1L);
        long after = System.currentTimeMillis();

        List<FetchOptions> options = optionsCaptor.getAllValues();
        Assert.assertEquals(options.size(), 13);
        Assert.assertFalse(options.get(0).hasCustomCN());
        Assert.assertFalse(options.get(1).hasCustomCN());
        Assert.assertFalse(options.get(2).hasCustomCN());
        Assert.assertTrue(options.get(3).hasCustomCN());
        Assert.assertTrue(options.get(4).hasCustomCN());
        Assert.assertTrue(options.get(5).hasCustomCN());
        Assert.assertTrue(options.get(6).hasCustomCN());
        Assert.assertTrue(options.get(7).hasCustomCN());
        Assert.assertTrue(options.get(8).hasCustomCN());
        Assert.assertTrue(options.get(9).hasCustomCN());
        Assert.assertTrue(options.get(10).hasCustomCN());
        Assert.assertTrue(options.get(11).hasCustomCN());
        Assert.assertTrue(options.get(12).hasCustomCN());

        Assert.assertEquals(calls.get(), 13);
        long minDiffExpected = 1 + 2 + 4 + 8 + 16 + 32 + 64 + 128 + 256;
        Assert.assertTrue((after - before) > minDiffExpected);
    }

    @Test
    public void testDataRecording(){
        SplitCache cache = new InMemoryCacheImp(FLAG_SETS_FILTER);
        Synchronizer imp = new SynchronizerImp(_splitTasks,
                _splitFetcher,
                cache,
                _segmentCacheProducer,
                _ruleBasedSegmentCacheProducer,
                50,
                3,
                1,
                new HashSet<>());
        imp.startPeriodicDataRecording();

        Mockito.verify(_eventsTask, Mockito.times(1)).start();
        Mockito.verify(_impressionsManager, Mockito.times(1)).start();
        Mockito.verify(_uniqueKeysTracker, Mockito.times(1)).start();
        Mockito.verify(_telemetrySyncTask, Mockito.times(1)).startScheduledTask();

        imp.stopPeriodicDataRecording();

        Mockito.verify(_eventsTask, Mockito.times(1)).close();
        Mockito.verify(_impressionsManager, Mockito.times(1)).close();
        Mockito.verify(_uniqueKeysTracker, Mockito.times(1)).stop();
        Mockito.verify(_telemetrySyncTask, Mockito.times(1)).stopScheduledTask();
    }

    @Test
    public void skipSyncWhenChangeNumbersAreZero() {
        _synchronizer.refreshSplits(0L, 0L);
        Mockito.verify(_splitFetcher, Mockito.times(0)).forceRefresh(Mockito.anyObject());
    }

    @Test
    public void testSyncRuleBasedSegment() {
        when(_ruleBasedSegmentCacheProducer.getChangeNumber()).thenReturn(-1l).thenReturn(-1l).thenReturn(123l);
        when(_splitFetcher.forceRefresh(Mockito.anyObject())).thenReturn(new FetchResult(true, false, new HashSet<>()));
        _synchronizer.refreshSplits(0L, 123L);
        Mockito.verify(_splitFetcher, Mockito.times(2)).forceRefresh(Mockito.anyObject());
    }
}