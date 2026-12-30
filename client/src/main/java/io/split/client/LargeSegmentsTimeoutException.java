package io.split.client;

import java.util.concurrent.TimeoutException;

/** Indicates that feature flags became ready but initial large-segment loading exhausted the shared timeout. */
public final class LargeSegmentsTimeoutException extends TimeoutException {
    private static final long serialVersionUID = 1L;

    public LargeSegmentsTimeoutException(String message) {
        super(message);
    }
}
