package io.split.client.largesegments;

/** Retry metadata shared by large-segment RFD and content outcomes. */
public class RetryAfter {
    private final String _value;
    private final Long _delaySeconds;

    RetryAfter(String value, Long delaySeconds) {
        _value = value;
        _delaySeconds = delaySeconds;
    }

    /** Returns the original header value. */
    public String value() {
        return _value;
    }

    /** Delay represented by the header, or null when the header is absent or invalid. No sleeping is performed. */
    public Long delaySeconds() {
        return _delaySeconds;
    }
}
