package io.split.telemetry;

import io.split.client.utils.Json;
import io.split.storages.LargeSegmentProducerStorage;
import io.split.storages.memory.InMemoryLargeSegmentStorage;
import io.split.telemetry.domain.Config;
import io.split.telemetry.domain.HTTPErrors;
import io.split.telemetry.domain.HTTPLatencies;
import io.split.telemetry.domain.Rates;
import io.split.telemetry.domain.Stats;
import io.split.telemetry.storage.InMemoryTelemetryStorage;
import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Verifies aggregate-only large-segment telemetry payloads. */
public class LargeSegmentTelemetryTest {
    private static final String SEGMENT_NAME = "customer-controlled-segment";
    private static final String KEY = "customer-key";

    /** Verifies usage fields and aggregate counts without serializing segment identifiers. */
    @Test
    public void usagePayloadContainsAggregatesWithoutSegmentNames() throws Exception {
        InMemoryTelemetryStorage telemetry = new InMemoryTelemetryStorage();
        telemetry.recordLargeSegmentSuccessfulSync(123);
        telemetry.recordLargeSegmentSyncError(500);
        telemetry.recordLargeSegmentSyncLatency(TimeUnit.MILLISECONDS.toMicros(1500));
        telemetry.recordLargeSegmentUpdateFromSSE();
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(10);
        storage.applySnapshot(SEGMENT_NAME, -1, 1, 1,
                new ByteArrayInputStream((KEY + "\n").getBytes(StandardCharsets.UTF_8)));
        Assert.assertTrue(storage.setEmpty("empty", -1, 2) instanceof LargeSegmentProducerStorage.Committed);
        Stats stats = new Stats();
        stats.setLastSynchronization(telemetry.getLastSynchronization());
        stats.setHttpErrors(telemetry.popHTTPErrors());
        stats.setHttpLatencies(telemetry.popHTTPLatencies());
        stats.setUpdatesFromSSE(telemetry.popUpdatesFromSSE());
        stats.setLargeSegmentCount(storage.getSegmentCount());
        stats.setLargeSegmentKeyCount(storage.getKeyCount());

        String payload = Json.toJson(stats);

        Assert.assertTrue(payload.contains("\"mls\""));
        Assert.assertTrue(payload.contains("\"lsC\":2"));
        Assert.assertTrue(payload.contains("\"lskC\":1"));
        Assert.assertEquals(123, stats.getLastSynchronization().getLargeSegments());
        Assert.assertEquals(1, stats.getHttpErrors().getLargeSegments().get(500L).longValue());
        Assert.assertEquals(1, stats.getUpdatesFromSSE().getLargeSegments());
        Assert.assertEquals(1, stats.getHttpLatencies().getLargeSegments().get(1).longValue());
        Assert.assertEquals(2, stats.getLargeSegmentCount());
        Assert.assertEquals(1, stats.getLargeSegmentKeyCount());
        Assert.assertFalse(payload.contains(SEGMENT_NAME));
        Assert.assertFalse(payload.contains(KEY));
    }

    /** Verifies last-sync timestamps never move backwards. */
    @Test
    public void lastSyncUsesTheNewestTimestamp() {
        InMemoryTelemetryStorage telemetry = new InMemoryTelemetryStorage();
        telemetry.recordLargeSegmentSuccessfulSync(200);
        telemetry.recordLargeSegmentSuccessfulSync(100);

        Assert.assertEquals(200, telemetry.getLastSynchronization().getLargeSegments());
    }

    /** Verifies concurrent same-status failures are counted atomically. */
    @Test
    public void concurrentHttpErrorsAreNotLost() throws Exception {
        InMemoryTelemetryStorage telemetry = new InMemoryTelemetryStorage();
        ExecutorService executor = Executors.newFixedThreadPool(4);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> updates = new ArrayList<>();
        long observed = 0;
        try {
            for (int thread = 0; thread < 4; thread++) {
                updates.add(executor.submit(() -> {
                    start.await();
                    for (int count = 0; count < 250; count++) {
                        telemetry.recordLargeSegmentSyncError(500);
                    }
                    return null;
                }));
            }
            start.countDown();
            boolean running;
            do {
                running = false;
                for (Future<?> update : updates) {
                    running |= !update.isDone();
                }
                Long count = telemetry.popHTTPErrors().getLargeSegments().get(500L);
                observed += count == null ? 0 : count;
            } while (running);
            for (Future<?> update : updates) {
                update.get();
            }
        } finally {
            executor.shutdownNow();
        }
        Long remaining = telemetry.popHTTPErrors().getLargeSegments().get(500L);
        observed += remaining == null ? 0 : remaining;

        Assert.assertEquals(1000, observed);
    }

    /** Verifies concurrent latency samples survive repeated drains. */
    @Test
    public void concurrentLatenciesAreNotLostDuringDrain() throws Exception {
        InMemoryTelemetryStorage telemetry = new InMemoryTelemetryStorage();
        ExecutorService executor = Executors.newFixedThreadPool(4);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> updates = new ArrayList<>();
        long observed = 0;
        try {
            for (int thread = 0; thread < 4; thread++) {
                updates.add(executor.submit(() -> {
                    start.await();
                    for (int count = 0; count < 250; count++) {
                        telemetry.recordLargeSegmentSyncLatency(TimeUnit.MILLISECONDS.toMicros(1));
                    }
                    return null;
                }));
            }
            start.countDown();
            boolean running;
            do {
                running = false;
                for (Future<?> update : updates) {
                    running |= !update.isDone();
                }
                observed += total(telemetry.popHTTPLatencies().getLargeSegments());
            } while (running);
            for (Future<?> update : updates) {
                update.get();
            }
        } finally {
            executor.shutdownNow();
        }
        observed += total(telemetry.popHTTPLatencies().getLargeSegments());

        Assert.assertEquals(1000, observed);
    }

    private static long total(List<Long> buckets) {
        long total = 0;
        for (Long count : buckets) {
            total += count;
        }
        return total;
    }

    /** Verifies aggregate key counts are visible after cross-thread storage updates. */
    @Test
    public void aggregateCountsAreVisibleAcrossThreads() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(10);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> update = executor.submit(() -> {
                storage.applySnapshot(SEGMENT_NAME, -1, 1, 1,
                        new ByteArrayInputStream((KEY + "\n").getBytes(StandardCharsets.UTF_8)));
                return null;
            });
            update.get();
        } finally {
            executor.shutdownNow();
        }

        Assert.assertEquals(1, storage.getKeyCount());
    }

    /** Verifies null telemetry collections become empty snapshots instead of failures. */
    @Test
    public void nullTelemetryCollectionsAreSafe() {
        HTTPErrors errors = new HTTPErrors();
        errors.setLargeSegments(null);
        HTTPLatencies latencies = new HTTPLatencies();
        latencies.setLargeSegments(null);

        Assert.assertTrue(errors.getLargeSegments().isEmpty());
        Assert.assertTrue(latencies.getLargeSegments().isEmpty());
    }

    /** Verifies the config payload never carries segment identifiers. */
    @Test
    public void configPayloadDoesNotContainSegmentNames() {
        Config config = new Config();
        config.setRates(new Rates());

        String payload = Json.toJson(config);

        Assert.assertFalse(payload.contains(SEGMENT_NAME));
        Assert.assertFalse(payload.contains(KEY));
    }
}
