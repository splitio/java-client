package io.split.auth;

import com.google.gson.JsonObject;
import io.split.client.utils.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Base64;
import java.util.Objects;

/** Internal SDK token source. Not for public use or extension. */
public final class DefaultTokenSource implements TokenSource {
    private static final Logger _log = LoggerFactory.getLogger(DefaultTokenSource.class);
    static final long DEFAULT_REFRESH_MARGIN_SECONDS = 60;

    private final Object _lock = new Object();
    private final Fetcher _fetcher;
    private final Clock _clock;
    private final long _refreshMarginSeconds;
    private Grant _current;
    private volatile Runnable _onRefresh = () -> { };

    public DefaultTokenSource(Fetcher fetcher) {
        this(fetcher, Clock.systemUTC(), DEFAULT_REFRESH_MARGIN_SECONDS);
    }

    DefaultTokenSource(Fetcher fetcher, Clock clock, long refreshMarginSeconds) {
        _fetcher = Objects.requireNonNull(fetcher, "fetcher");
        _clock = Objects.requireNonNull(clock, "clock");
        if (refreshMarginSeconds < 0) {
            throw new IllegalArgumentException("refreshMarginSeconds must not be negative");
        }
        _refreshMarginSeconds = refreshMarginSeconds;
    }

    @Override
    public Grant current() throws AuthError {
        synchronized (_lock) {
            if (_current != null && !expiresWithinMargin(_current)) {
                return _current;
            }
            return fetchLocked(_current == null ? "initial" : "expiry");
        }
    }

    @Override
    public Grant refresh(Grant stale) throws AuthError {
        Objects.requireNonNull(stale, "stale");
        synchronized (_lock) {
            if (_current != null && _current != stale) {
                return _current;
            }
            Grant refreshed = fetchLocked("401");
            if (refreshed == stale) {
                throw new AuthError("stale_token", true);
            }
            return refreshed;
        }
    }

    @Override
    public void onRefresh(Runnable callback) {
        _onRefresh = Objects.requireNonNull(callback, "callback");
    }

    private boolean expiresWithinMargin(Grant grant) {
        return grant.expiresAt() - _clock.instant().getEpochSecond() < _refreshMarginSeconds;
    }

    private Grant fetchLocked(String trigger) throws AuthError {
        TokenResponse response = _fetcher.fetch();
        Grant fetched = toGrant(response);
        if (_current == null || fetched.expiresAt() > _current.expiresAt()) {
            _current = fetched;
        }
        _log.info("Token grant fetched with expires_at={} after {}", fetched.expiresAt(), trigger);
        try {
            _onRefresh.run();
        } catch (RuntimeException e) {
            _log.warn("Token refresh callback failed", e);
        }
        return _current;
    }

    private static Grant toGrant(TokenResponse response) throws AuthError {
        if (response == null) {
            throw new AuthError("invalid_response", false);
        }
        try {
            String[] parts = response.jwt().split("\\.", -1);
            if (parts.length != 3) {
                throw new IllegalArgumentException("JWT must have three parts");
            }
            byte[] payload = Base64.getUrlDecoder().decode(parts[1]);
            JsonObject claims = Json.fromJson(new String(payload, StandardCharsets.UTF_8), JsonObject.class);
            long expiresAt = claims.get("exp").getAsLong();
            String envId = claims.has("x-fme-envId") && !claims.get("x-fme-envId").isJsonNull()
                    ? claims.get("x-fme-envId").getAsString() : null;
            return new Grant(response.jwt(), expiresAt, response.response(), envId);
        } catch (Exception e) {
            throw new AuthError("invalid_token", false, e);
        }
    }
}
