package io.split.auth;

/** Internal immutable token grant. Not for public use or extension. */
public final class Grant {
    private final String _jwt;
    private final long _expiresAt;
    private final Object _response;

    public Grant(String jwt, long expiresAt, Object response) {
        _jwt = jwt;
        _expiresAt = expiresAt;
        _response = response;
    }

    public String jwt() {
        return _jwt;
    }

    /** Seconds since the Unix epoch, decoded from the JWT exp claim without verifying the token. */
    public long expiresAt() {
        return _expiresAt;
    }

    /** The auth response as received. Its schema is owned by the consumer, not by TokenSource. */
    public Object response() {
        return _response;
    }
}
