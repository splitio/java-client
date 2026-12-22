package io.split.engine.sse;

import com.google.gson.JsonObject;
import io.split.auth.AuthError;
import io.split.auth.Grant;
import io.split.auth.TokenSource;
import io.split.engine.sse.dtos.AuthenticationResponse;
import io.split.engine.sse.dtos.RawAuthResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/** Adapts the large-segment V3 token flow to the streaming auth contract. */
public final class V3AuthApiClient implements AuthApiClient {
    private static final Logger LOG = LoggerFactory.getLogger(V3AuthApiClient.class);

    private final TokenSource.Fetcher _fetcher;
    private final TokenSource _tokenSource;
    private Grant _lastGrant;

    /** Creates an adapter, retaining retry behavior even for a missing fetcher. */
    public V3AuthApiClient(TokenSource.Fetcher fetcher) {
        _fetcher = fetcher;
        _tokenSource = null;
    }

    /** Creates an adapter backed by the factory-owned token source. */
    public V3AuthApiClient(TokenSource tokenSource) {
        _fetcher = null;
        _tokenSource = tokenSource;
    }

    /** Authenticates streaming, preserving retry behavior for network and malformed-response failures. */
    @Override
    public AuthenticationResponse Authenticate() {
        if (_fetcher == null && _tokenSource == null) {
            LOG.warn("V3 streaming auth fetcher is missing; retrying");
            return new AuthenticationResponse(false, true);
        }
        try {
            TokenSource.TokenResponse response = nextToken();
            if (response.jwt() == null || response.jwt().isEmpty()) {
                LOG.warn("V3 streaming auth response contained no token; retrying");
                return new AuthenticationResponse(false, true);
            }
            RawAuthResponse raw = new RawAuthResponse(true, response.jwt());
            String channels = raw.getChannels();
            JsonObject body = response.response() instanceof JsonObject ? (JsonObject) response.response() : null;
            boolean pushEnabled = streamingEnabled(body) && !channels.isEmpty();
            return new AuthenticationResponse(pushEnabled, response.jwt(), channels, raw.getExpiration(), false);
        } catch (AuthError e) {
            boolean retryable = e.retryable() || _tokenSource != null
                    && ("invalid_token".equals(e.reason()) || "invalid_response".equals(e.reason()));
            return new AuthenticationResponse(false, retryable);
        } catch (RuntimeException e) {
            LOG.warn("V3 streaming auth response could not be parsed; retrying: {}", e.getClass().getSimpleName());
            return new AuthenticationResponse(false, true);
        }
    }

    private TokenSource.TokenResponse nextToken() throws AuthError {
        if (_tokenSource == null) {
            return _fetcher.fetch();
        }
        Grant grant = _lastGrant == null ? _tokenSource.current() : _tokenSource.refresh(_lastGrant);
        _lastGrant = grant;
        return new TokenSource.TokenResponse(grant.jwt(), grant.response());
    }

    private static boolean streamingEnabled(JsonObject response) {
        if (response == null || !response.has("config")) {
            return true;
        }
        JsonObject config = response.getAsJsonObject("config");
        if (config == null || !config.has("streaming")) {
            return true;
        }
        JsonObject streaming = config.getAsJsonObject("streaming");
        return streaming == null || !streaming.has("enabled") || streaming.get("enabled").getAsBoolean();
    }
}
