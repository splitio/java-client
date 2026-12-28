package io.split.client.largesegments;

import io.split.telemetry.storage.TelemetryRuntimeProducer;

/** Contains telemetry failures so they never change large-segment behavior. */
final class LargeSegmentTelemetry {
    private LargeSegmentTelemetry() {
    }

    static void success(TelemetryRuntimeProducer producer) {
        if (producer == null) {
            return;
        }
        try {
            producer.recordLargeSegmentSuccessfulSync(System.currentTimeMillis());
        } catch (RuntimeException ignored) {
            // Telemetry must never affect SDK behavior.
        }
    }

    static void error(TelemetryRuntimeProducer producer, int status) {
        if (producer == null) {
            return;
        }
        try {
            producer.recordLargeSegmentSyncError(status);
        } catch (RuntimeException ignored) {
            // Telemetry must never affect SDK behavior.
        }
    }

    static void latency(TelemetryRuntimeProducer producer, long latency) {
        if (producer == null) {
            return;
        }
        try {
            producer.recordLargeSegmentSyncLatency(latency);
        } catch (RuntimeException ignored) {
            // Telemetry must never affect SDK behavior.
        }
    }

    static void updateFromSse(TelemetryRuntimeProducer producer) {
        if (producer == null) {
            return;
        }
        try {
            producer.recordLargeSegmentUpdateFromSSE();
        } catch (RuntimeException ignored) {
            // Telemetry must never affect SDK behavior.
        }
    }
}
