package io.split.engine.sse;

import com.google.gson.JsonObject;
import io.split.auth.AuthError;
import io.split.auth.TokenSource;
import io.split.client.utils.Json;
import io.split.engine.sse.dtos.AuthenticationResponse;
import org.junit.Assert;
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

    private static String jwt() {
        String payload = "{\"x-ably-capability\":\"{\\\"org_env_ls\\\":[\\\"subscribe\\\"],"
                + "\\\"control_pri\\\":[\\\"subscribe\\\"]}\",\"exp\":3600,\"iat\":1000}";
        return Base64.getEncoder().encodeToString("header".getBytes(StandardCharsets.UTF_8)) + "."
                + Base64.getEncoder().encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + ".signature";
    }
}
