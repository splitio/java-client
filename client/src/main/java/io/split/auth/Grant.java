package io.split.auth;

/** Internal immutable token grant. Not for public use or extension. */
public final class Grant {
    private final String _jwt;
    private final long _expiresAt;
    private final Object _response;
    private final String _envId;

    public Grant(String jwt, long expiresAt, Object response) {
        this(jwt, expiresAt, response, null);
    }

    /** Creates a grant with the environment identity decoded by the auth boundary. */
    public Grant(String jwt, long expiresAt, Object response, String envId) {
        _jwt = jwt;
        _expiresAt = expiresAt;
        _response = response;
        _envId = envId;
    }

    public String jwt() {
        return _jwt;
    }

    /** Seconds since the Unix epoch, decoded from the JWT exp claim without verifying the token. */
    public long expiresAt() {
        return _expiresAt;
    }

    /** Environment identifier decoded from x-fme-envId, or null when the claim is absent. */
    public String envId() {
        return _envId;
    }

    /** The auth response as received. Its schema is owned by the consumer, not by TokenSource. */
    public Object response() {
        return _response;
    }
}
