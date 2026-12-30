package io.split.client;

import io.split.client.largesegments.LargeSegmentSynchronizer;
import io.split.engine.SDKReadinessGates;

import java.util.concurrent.TimeUnit;

/** Shared feature-flag and large-segment readiness budget. */
final class SdkReadiness {
    enum Result {
        READY,
        FLAGS_TIMED_OUT,
        LARGE_SEGMENTS_TIMED_OUT
    }

    private SdkReadiness() {
    }

    static Result await(SDKReadinessGates gates, LargeSegmentSynchronizer largeSegmentSynchronizer,
                        int timeoutMs, boolean waitForLargeSegments) throws InterruptedException {
        long start = System.nanoTime();
        if (!gates.waitUntilInternalReady(timeoutMs)) {
            return Result.FLAGS_TIMED_OUT;
        }
        if (!waitForLargeSegments || largeSegmentSynchronizer == null) {
            return Result.READY;
        }
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        long remainingMs = Math.max(0, timeoutMs - elapsedMs);
        return largeSegmentSynchronizer.waitUntilReady(remainingMs)
                ? Result.READY
                : Result.LARGE_SEGMENTS_TIMED_OUT;
    }
}
