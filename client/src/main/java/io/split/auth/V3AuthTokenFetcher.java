package io.split.auth;

import com.google.gson.JsonObject;
import io.split.client.SplitClientConfig;
import io.split.client.dtos.SplitHttpResponse;
import io.split.client.utils.Json;
import io.split.engine.common.FetchOptions;
import io.split.service.SplitHttpClient;
import io.split.telemetry.domain.enums.HTTPLatenciesEnum;
import io.split.telemetry.domain.enums.LastSynchronizationRecordsEnum;
import io.split.telemetry.storage.TelemetryRuntimeProducer;
import org.apache.hc.core5.http.HttpStatus;
import org.apache.hc.core5.net.URIBuilder;

import java.net.URI;
import java.util.Objects;

/** Internal v3 auth fetcher. Not for public use or extension. */
public final class V3AuthTokenFetcher implements TokenSource.Fetcher {
    public static final String DEFAULT_V3_AUTH_ENDPOINT = "https://auth.split.io/api/v3/auth";

    private final SplitHttpClient _httpClient;
    private final URI _endpoint;
    private final TelemetryRuntimeProducer _telemetry;

    public V3AuthTokenFetcher(SplitHttpClient httpClient, String configuredAuthServiceUrl) {
        this(httpClient, configuredAuthServiceUrl, null);
    }

    public V3AuthTokenFetcher(SplitHttpClient httpClient, String configuredAuthServiceUrl,
                              TelemetryRuntimeProducer telemetry) {
        _httpClient = Objects.requireNonNull(httpClient, "httpClient");
        String endpoint = Objects.requireNonNull(configuredAuthServiceUrl, "configuredAuthServiceUrl");
        if (SplitClientConfig.AUTH_ENDPOINT.equals(endpoint)) {
            endpoint = DEFAULT_V3_AUTH_ENDPOINT;
        } else if (endpoint.endsWith("/api/v2/auth")) {
            endpoint = endpoint.substring(0, endpoint.length() - "/api/v2/auth".length()) + "/api/v3/auth";
        }
        _endpoint = URI.create(endpoint);
        _telemetry = telemetry;
    }

    @Override
    public TokenSource.TokenResponse fetch() throws AuthError {
        long initTime = System.currentTimeMillis();
        final SplitHttpResponse response;
        try {
            URI target = new URIBuilder(_endpoint).addParameter("capabilities", "sdk").build();
            response = _httpClient.get(target, new FetchOptions.Builder().cacheControlHeaders(false).build(), null);
        } catch (Exception e) {
            throw new AuthError("network", true, e);
        }

        int status = response.statusCode();
        if (status != HttpStatus.SC_OK) {
            if (status == HttpStatus.SC_UNAUTHORIZED && _telemetry != null) {
                _telemetry.recordAuthRejections();
            }
            boolean retryable = status == HttpStatus.SC_TOO_MANY_REQUESTS
                    || status >= HttpStatus.SC_INTERNAL_SERVER_ERROR;
            throw new AuthError("http_" + status, retryable);
        }

        try {
            JsonObject body = Json.fromJson(response.body(), JsonObject.class);
            String token = body.get("token").getAsString();
            if (token.isEmpty()) {
                throw new IllegalArgumentException("token must not be empty");
            }
            if (_telemetry != null) {
                long now = System.currentTimeMillis();
                _telemetry.recordSuccessfulSync(LastSynchronizationRecordsEnum.TOKEN, now);
                _telemetry.recordSyncLatency(HTTPLatenciesEnum.TOKEN, now - initTime);
            }
            return new TokenSource.TokenResponse(token, body);
        } catch (Exception e) {
            throw new AuthError("invalid_response", false, e);
        }
    }
}
