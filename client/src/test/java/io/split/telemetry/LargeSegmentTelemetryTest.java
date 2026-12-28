package io.split.telemetry;

import io.split.client.utils.Json;
import io.split.storages.LargeSegmentProducerStorage;
import io.split.storages.memory.InMemoryLargeSegmentStorage;
import io.split.telemetry.domain.Config;
import io.split.telemetry.domain.Rates;
import io.split.telemetry.domain.Stats;
import io.split.telemetry.domain.enums.HTTPLatenciesEnum;
import io.split.telemetry.domain.enums.LastSynchronizationRecordsEnum;
import io.split.telemetry.domain.enums.ResourceEnum;
import io.split.telemetry.domain.enums.UpdatesFromSSEEnum;
import io.split.telemetry.storage.InMemoryTelemetryStorage;
import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

/** Verifies aggregate-only large-segment telemetry payloads. */
public class LargeSegmentTelemetryTest {
    private static final String SEGMENT_NAME = "customer-controlled-segment";
    private static final String KEY = "customer-key";

    /** Verifies usage fields and aggregate counts without serializing segment identifiers. */
    @Test
    public void usagePayloadContainsAggregatesWithoutSegmentNames() throws Exception {
        InMemoryTelemetryStorage telemetry = new InMemoryTelemetryStorage();
        telemetry.recordSuccessfulSync(LastSynchronizationRecordsEnum.LARGE_SEGMENTS, 123);
        telemetry.recordSyncError(ResourceEnum.LARGE_SEGMENT_SYNC, 500);
        telemetry.recordSyncLatency(HTTPLatenciesEnum.LARGE_SEGMENTS, 1500);
        telemetry.recordUpdatesFromSSE(UpdatesFromSSEEnum.LARGE_SEGMENTS);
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
        Assert.assertEquals(2, stats.getLargeSegmentCount());
        Assert.assertEquals(1, stats.getLargeSegmentKeyCount());
        Assert.assertFalse(payload.contains(SEGMENT_NAME));
        Assert.assertFalse(payload.contains(KEY));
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
