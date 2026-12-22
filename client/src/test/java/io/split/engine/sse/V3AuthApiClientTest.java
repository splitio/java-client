package io.split.engine.sse;

import com.google.gson.JsonObject;
import io.split.auth.AuthError;
import io.split.auth.Grant;
import io.split.auth.TokenSource;
import io.split.client.RequestDecorator;
import io.split.client.utils.Json;
import io.split.client.utils.SDKMetadata;
import io.split.service.SplitHttpClientImpl;
import io.split.engine.sse.dtos.AuthenticationResponse;
import org.junit.Assert;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.junit.Test;
import org.mockito.Mockito;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/** Tests for {@link V3AuthApiClient}. */
public class V3AuthApiClientTest {
    /** Verifies V3 token channels and expiry are exposed to streaming. */
    @Test
    public void exposesTokenChannelsAndExpiration() throws Exception {
        TokenSource.Fetcher fetcher = Mockito.mock(TokenSource.Fetcher.class);
        JsonObject body = Json.fromJson("{\"config\":{\"streaming\":{\"enabled\":true}}}", JsonObject.class);
        Mockito.when(fetcher.fetch()).thenReturn(new TokenSource.TokenResponse(jwt(), body));
        AuthenticationResponse response = new V3AuthApiClient(fetcher).Authenticate();
        Assert.assertTrue(response.isPushEnabled());
        Assert.assertTrue(response.getChannels().contains("org_env_ls"));
        Assert.assertTrue(response.getChannels().contains("[?occupancy=metrics.publishers]control_pri"));
        Assert.assertEquals(2000, response.getExpiration());
        Assert.assertFalse(response.isRetry());
    }

    /** Verifies streaming configuration can disable push without discarding polling. */
    @Test
    public void streamingDisabledKeepsPushDisabled() throws Exception {
        TokenSource.Fetcher fetcher = Mockito.mock(TokenSource.Fetcher.class);
        JsonObject body = Json.fromJson("{\"config\":{\"streaming\":{\"enabled\":false}}}", JsonObject.class);
        Mockito.when(fetcher.fetch()).thenReturn(new TokenSource.TokenResponse(jwt(), body));
        AuthenticationResponse response = new V3AuthApiClient(fetcher).Authenticate();
        Assert.assertFalse(response.isPushEnabled());
        Assert.assertFalse(response.isRetry());
    }

    /** Verifies auth failures preserve retryability. */
    @Test
    public void authFailurePreservesRetryability() throws Exception {
        TokenSource.Fetcher fetcher = Mockito.mock(TokenSource.Fetcher.class);
        Mockito.when(fetcher.fetch()).thenThrow(new AuthError("http_503", true));
        AuthenticationResponse response = new V3AuthApiClient(fetcher).Authenticate();
        Assert.assertFalse(response.isPushEnabled());
        Assert.assertTrue(response.isRetry());
    }

    /** Verifies malformed token content is retryable instead of permanently disabling streaming. */
    @Test
    public void malformedTokenIsRetryable() throws Exception {
        TokenSource.Fetcher fetcher = Mockito.mock(TokenSource.Fetcher.class);
        Mockito.when(fetcher.fetch()).thenReturn(new TokenSource.TokenResponse("not-a-jwt", null));
        AuthenticationResponse response = new V3AuthApiClient(fetcher).Authenticate();
        Assert.assertFalse(response.isPushEnabled());
        Assert.assertTrue(response.isRetry());
    }

    /** Verifies an empty token is rejected before JWT decoding and retried. */
    @Test
    public void emptyTokenIsRetryable() throws Exception {
        TokenSource.Fetcher fetcher = Mockito.mock(TokenSource.Fetcher.class);
        Mockito.when(fetcher.fetch()).thenReturn(new TokenSource.TokenResponse("", null));
        AuthenticationResponse response = new V3AuthApiClient(fetcher).Authenticate();
        Assert.assertFalse(response.isPushEnabled());
        Assert.assertTrue(response.isRetry());
    }

    /** Verifies a missing response body defaults to streaming enabled. */
    @Test
    public void missingBodyAllowsStreaming() throws Exception {
        TokenSource.Fetcher fetcher = Mockito.mock(TokenSource.Fetcher.class);
        Mockito.when(fetcher.fetch()).thenReturn(new TokenSource.TokenResponse(jwt(), null));
        Assert.assertTrue(new V3AuthApiClient(fetcher).Authenticate().isPushEnabled());
    }

    /** Verifies missing streaming config defaults to streaming enabled. */
    @Test
    public void missingStreamingConfigAllowsStreaming() throws Exception {
        TokenSource.Fetcher fetcher = Mockito.mock(TokenSource.Fetcher.class);
        JsonObject body = Json.fromJson("{\"config\":{}}", JsonObject.class);
        Mockito.when(fetcher.fetch()).thenReturn(new TokenSource.TokenResponse(jwt(), body));
        Assert.assertTrue(new V3AuthApiClient(fetcher).Authenticate().isPushEnabled());
    }

    /** Verifies streaming reuses the factory token source and forces later grants to refresh. */
    @Test
    public void factoryTokenSourceIsSharedAndRefreshed() throws Exception {
        TokenSource tokenSource = Mockito.mock(TokenSource.class);
        Grant initial = new Grant(jwt(), 3600, null);
        Grant refreshed = new Grant(jwt(), 3600, null);
        Mockito.when(tokenSource.current()).thenReturn(initial);
        Mockito.when(tokenSource.refresh(initial)).thenReturn(refreshed);
        V3AuthApiClient client = new V3AuthApiClient(tokenSource);
        Assert.assertTrue(client.Authenticate().isPushEnabled());
        Assert.assertTrue(client.Authenticate().isPushEnabled());
        Mockito.verify(tokenSource, Mockito.times(1)).current();
        Mockito.verify(tokenSource, Mockito.times(1)).refresh(initial);
    }

    /** Verifies malformed tokens from the shared source remain retryable. */
    @Test
    public void malformedFactoryTokenIsRetryable() throws Exception {
        TokenSource tokenSource = Mockito.mock(TokenSource.class);
        Mockito.when(tokenSource.current()).thenThrow(new AuthError("invalid_token", false));
        Assert.assertTrue(new V3AuthApiClient(tokenSource).Authenticate().isRetry());
    }

    /** Verifies a missing fetcher remains retryable instead of throwing. */
    @Test
    public void nullFetcherIsRetryable() {
        AuthenticationResponse response = new V3AuthApiClient((TokenSource.Fetcher) null).Authenticate();
        Assert.assertFalse(response.isPushEnabled());
        Assert.assertTrue(response.isRetry());
    }

    /** Verifies an invalid HTTP 200 payload retries through the real fetcher and adapter. */
    @Test
    public void invalidHttp200ResponseRetriesThroughRealFetcher() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
            try (SplitHttpClientImpl httpClient = SplitHttpClientImpl.create(
                    HttpClients.custom().disableAutomaticRetries().build(), new RequestDecorator(null),
                    "sdk-key", new SDKMetadata("java-test", "ip", "machine"))) {
                V3AuthApiClient client = new V3AuthApiClient(
                        new io.split.auth.V3AuthTokenFetcher(httpClient, server.url("/auth").toString()));
                AuthenticationResponse response = client.Authenticate();
                Assert.assertFalse(response.isPushEnabled());
                Assert.assertTrue(response.isRetry());
            } finally {
                server.shutdown();
            }
        }
    }

    private static String jwt() {
        String payload = "{\"x-ably-capability\":\"{\\\"org_env_ls\\\":[\\\"subscribe\\\"],"
                + "\\\"control_pri\\\":[\\\"subscribe\\\"]}\",\"exp\":3600,\"iat\":1000}";
        return Base64.getEncoder().encodeToString("header".getBytes(StandardCharsets.UTF_8)) + "."
                + Base64.getEncoder().encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + ".signature";
    }
}
