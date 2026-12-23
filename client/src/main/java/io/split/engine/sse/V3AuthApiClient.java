package io.split.engine.sse;

import com.google.gson.JsonObject;
import io.split.auth.AuthError;
import io.split.client.utils.Json;
import io.split.auth.Grant;
import io.split.auth.TokenSource;
import io.split.engine.sse.dtos.AuthenticationResponse;
import io.split.engine.sse.dtos.Jwt;
import io.split.telemetry.storage.TelemetryRuntimeProducer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;


/** Adapts the large-segment V3 token flow to the streaming auth contract. */
public final class V3AuthApiClient implements AuthApiClient {
    private static final Logger LOG = LoggerFactory.getLogger(V3AuthApiClient.class);
    private static final long PUSH_SECONDS_BEFORE_EXPIRATION = 600;

    private final TokenSource.Fetcher _fetcher;
    private final TokenSource _tokenSource;
    private final TelemetryRuntimeProducer _telemetryRuntimeProducer;
    private Grant _lastGrant;

    /** Creates an adapter, retaining retry behavior even for a missing fetcher. */
    public V3AuthApiClient(TokenSource.Fetcher fetcher) {
        this(fetcher, null);
    }

    /** Creates an adapter with streaming telemetry. */
    public V3AuthApiClient(TokenSource.Fetcher fetcher, TelemetryRuntimeProducer telemetryRuntimeProducer) {
        _fetcher = fetcher;
        _tokenSource = null;
        _telemetryRuntimeProducer = telemetryRuntimeProducer;
    }

    /** Creates an adapter backed by the factory-owned token source. */
    public V3AuthApiClient(TokenSource tokenSource) {
        this(tokenSource, null);
    }

    /** Creates an adapter backed by the factory-owned token source, with streaming telemetry. */
    public V3AuthApiClient(TokenSource tokenSource, TelemetryRuntimeProducer telemetryRuntimeProducer) {
        _fetcher = null;
        _tokenSource = tokenSource;
        _telemetryRuntimeProducer = telemetryRuntimeProducer;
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
            Jwt jwt = decodeJwt(response.jwt());
            String channels = getChannels(jwt);
            JsonObject body = response.response() instanceof JsonObject ? (JsonObject) response.response() : null;
            boolean pushEnabled = streamingEnabled(body) && !channels.isEmpty();
            if (_telemetryRuntimeProducer != null && _tokenSource == null) {
                _telemetryRuntimeProducer.recordTokenRefreshes();
            }
            return new AuthenticationResponse(pushEnabled, response.jwt(), channels, getExpiration(jwt), false);
        } catch (AuthError e) {
            boolean retryable = e.retryable() || _tokenSource != null
                    && ("invalid_token".equals(e.reason()) || "invalid_response".equals(e.reason()));
            LOG.warn("V3 streaming auth failed: reason={}, retryable={}", e.reason(), retryable);
            return new AuthenticationResponse(false, retryable);
        } catch (RuntimeException e) {
            LOG.warn("V3 streaming auth response could not be parsed; retrying: {}", e.getClass().getSimpleName());
            return new AuthenticationResponse(false, true);
        }
    }

    private synchronized TokenSource.TokenResponse nextToken() throws AuthError {
        if (_tokenSource == null) {
            return _fetcher.fetch();
        }
        Grant grant = _lastGrant == null ? _tokenSource.current() : _tokenSource.refresh(_lastGrant);
        _lastGrant = grant;
        return new TokenSource.TokenResponse(grant.jwt(), grant.response());
    }

    private static Jwt decodeJwt(String token) {
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3) {
            throw new IllegalArgumentException("JWT must have three parts");
        }
        byte[] payload = Base64.getUrlDecoder().decode(parts[1]);
        return Json.fromJson(new String(payload, StandardCharsets.UTF_8), Jwt.class);
    }

    private static String getChannels(Jwt jwt) {
        JsonObject capabilities = Json.fromJson(jwt.getCapability(), JsonObject.class);
        List<String> channels = new ArrayList<>();
        capabilities.entrySet().forEach(entry -> channels.add(entry.getKey()));
        return String.join(",", channels)
                .replace("control_pri", "[?occupancy=metrics.publishers]control_pri")
                .replace("control_sec", "[?occupancy=metrics.publishers]control_sec");
    }

    private static long getExpiration(Jwt jwt) {
        long now = System.currentTimeMillis() / 1000;
        return Math.max(0, jwt.getExpiration() - now - PUSH_SECONDS_BEFORE_EXPIRATION);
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
