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
import java.net.URISyntaxException;
import java.util.Objects;

/** Internal v3 auth fetcher. Not for public use or extension. */
public final class V3AuthTokenFetcher implements TokenSource.Fetcher {
    public static final String DEFAULT_V3_AUTH_ENDPOINT = "https://auth.split.io/api/v3/auth";
    /** Capabilities required for server-side flag and large-segment channels. */
    public static final String CAPABILITIES = "flags-ss,large-segments";
    private static final String V2_AUTH_PATH = "/api/v2/auth";
    private static final String V3_AUTH_PATH = "/api/v3/auth";

    private final SplitHttpClient _httpClient;
    private final URI _endpoint;
    private final TelemetryRuntimeProducer _telemetry;

    public V3AuthTokenFetcher(SplitHttpClient httpClient, String configuredAuthServiceUrl) {
        this(httpClient, configuredAuthServiceUrl, null);
    }

    public V3AuthTokenFetcher(SplitHttpClient httpClient, String configuredAuthServiceUrl,
                              TelemetryRuntimeProducer telemetry) {
        _httpClient = Objects.requireNonNull(httpClient, "httpClient");
        _endpoint = v3Endpoint(configuredAuthServiceUrl);
        _telemetry = telemetry;
    }

    private static URI v3Endpoint(String configuredAuthServiceUrl) {
        if (SplitClientConfig.AUTH_ENDPOINT.equals(configuredAuthServiceUrl)) {
            return URI.create(DEFAULT_V3_AUTH_ENDPOINT);
        }
        URI endpoint = URI.create(Objects.requireNonNull(configuredAuthServiceUrl, "configuredAuthServiceUrl"));
        String path = endpoint.getPath();
        if (path == null || !path.endsWith(V2_AUTH_PATH)) {
            return endpoint;
        }
        try {
            return new URIBuilder(endpoint)
                    .setPath(path.substring(0, path.length() - V2_AUTH_PATH.length()) + V3_AUTH_PATH)
                    .build();
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("Invalid v3 auth endpoint", e);
        }
    }

    @Override
    public TokenSource.TokenResponse fetch() throws AuthError {
        long initTime = System.currentTimeMillis();
        final SplitHttpResponse response;
        try {
            URI target = new URIBuilder(_endpoint).addParameter("capabilities", CAPABILITIES).build();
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
            throw new AuthError("invalid_response", true, e);
        }
    }
}
