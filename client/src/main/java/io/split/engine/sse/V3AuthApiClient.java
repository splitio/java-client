package io.split.engine.sse;

import com.google.gson.JsonObject;
import io.split.auth.AuthError;
import io.split.auth.TokenSource;
import io.split.engine.sse.dtos.AuthenticationResponse;
import io.split.engine.sse.dtos.RawAuthResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/** Adapts the large-segment V3 token flow to the streaming auth contract. */
public final class V3AuthApiClient implements AuthApiClient {
    private static final Logger LOG = LoggerFactory.getLogger(V3AuthApiClient.class);

    private final TokenSource.Fetcher _fetcher;

    /** Creates an adapter, retaining retry behavior even for a missing fetcher. */
    public V3AuthApiClient(TokenSource.Fetcher fetcher) {
        _fetcher = fetcher;
    }

    /** Authenticates streaming, preserving retry behavior for network and malformed-response failures. */
    @Override
    public AuthenticationResponse Authenticate() {
        if (_fetcher == null) {
            LOG.warn("V3 streaming auth fetcher is missing; retrying");
            return new AuthenticationResponse(false, true);
        }
        try {
            TokenSource.TokenResponse response = _fetcher.fetch();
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
            return new AuthenticationResponse(false, e.retryable());
        } catch (RuntimeException e) {
            LOG.warn("V3 streaming auth response could not be parsed; retrying: {}", e.getClass().getSimpleName());
            return new AuthenticationResponse(false, true);
        }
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
