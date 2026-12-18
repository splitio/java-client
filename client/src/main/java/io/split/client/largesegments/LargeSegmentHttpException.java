package io.split.client.largesegments;

import java.io.IOException;

public final class LargeSegmentHttpException extends IOException {
    private final int _statusCode;
    private final String _retryAfter;

    LargeSegmentHttpException(int statusCode, String retryAfter) {
        super("Large segments HTTP request failed with status " + statusCode);
        _statusCode = statusCode;
        _retryAfter = retryAfter;
    }

    public int statusCode() {
        return _statusCode;
    }

    public String retryAfter() {
        return _retryAfter;
    }
}
