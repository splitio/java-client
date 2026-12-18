package io.split.auth;

import java.io.IOException;

public final class AuthError extends IOException {
    private final String _reason;
    private final boolean _retryable;

    public AuthError(String reason, boolean retryable) {
        this(reason, retryable, null);
    }

    public AuthError(String reason, boolean retryable, Throwable cause) {
        super(reason, cause);
        _reason = reason;
        _retryable = retryable;
    }

    public String reason() {
        return _reason;
    }

    public boolean retryable() {
        return _retryable;
    }

    public Throwable cause() {
        return getCause();
    }
}
