package io.split.client.largesegments;

import io.split.telemetry.storage.TelemetryRuntimeProducer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Contains telemetry failures so they never change large-segment behavior. */
final class LargeSegmentTelemetry {
    private static final Logger LOG = LoggerFactory.getLogger(LargeSegmentTelemetry.class);
    private static final AtomicBoolean FAILURE_LOGGED = new AtomicBoolean();

    private LargeSegmentTelemetry() {
    }

    static void success(TelemetryRuntimeProducer producer) {
        if (producer == null) {
            return;
        }
        try {
            producer.recordLargeSegmentSuccessfulSync(System.currentTimeMillis());
        } catch (RuntimeException e) {
            logFailure("last-sync", e);
        }
    }

    static void error(TelemetryRuntimeProducer producer, int status) {
        if (producer == null) {
            return;
        }
        try {
            producer.recordLargeSegmentSyncError(status);
        } catch (RuntimeException e) {
            logFailure("http-error", e);
        }
    }

    static void latency(TelemetryRuntimeProducer producer, long latencyMillis) {
        if (producer == null) {
            return;
        }
        try {
            producer.recordLargeSegmentSyncLatency(TimeUnit.MILLISECONDS.toMicros(latencyMillis));
        } catch (RuntimeException e) {
            logFailure("http-latency", e);
        }
    }

    static void updateFromSse(TelemetryRuntimeProducer producer) {
        if (producer == null) {
            return;
        }
        try {
            producer.recordLargeSegmentUpdateFromSSE();
        } catch (RuntimeException e) {
            logFailure("sse-update", e);
        }
    }

    private static void logFailure(String operation, RuntimeException error) {
        if (FAILURE_LOGGED.compareAndSet(false, true)) {
            LOG.warn("Large-segment telemetry {} recording failed; further failures will not be logged ({})",
                    operation, error.getClass().getName());
        }
    }
}
