package io.split.client.largesegments;

import org.apache.hc.client5.http.utils.DateUtils;
import org.apache.hc.core5.http.HttpStatus;

import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;

final class LargeSegmentRetry {
    private LargeSegmentRetry() { }

    static boolean isRetryableStatus(int status) {
        return status == HttpStatus.SC_TOO_MANY_REQUESTS || status >= HttpStatus.SC_INTERNAL_SERVER_ERROR;
    }

    static RetryAfter parseRetryAfter(String value, Clock clock) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        Long delay = null;
        try {
            if (trimmed.matches("[0-9]+")) {
                delay = Long.parseLong(trimmed);
            } else {
                Instant retryAt = DateUtils.parseStandardDate(trimmed);
                if (retryAt != null) {
                    long differenceMillis = Duration.between(Instant.ofEpochMilli(clock.millis()), retryAt).toMillis();
                    delay = differenceMillis <= 0 ? 0 : 1 + (differenceMillis - 1) / 1000;
                }
            }
        } catch (DateTimeException | ArithmeticException | NumberFormatException ignored) {
            // An invalid Retry-After leaves delaySeconds null; the syncer will use its normal backoff.
        }
        return new RetryAfter(value, delay);
    }
}
