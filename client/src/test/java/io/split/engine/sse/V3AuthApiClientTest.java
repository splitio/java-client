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
import io.split.telemetry.storage.TelemetryRuntimeProducer;
import org.apache.log4j.Logger;
import org.apache.log4j.SimpleLayout;
import org.apache.log4j.WriterAppender;
import org.junit.Assert;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.junit.Test;
import org.mockito.Mockito;

import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Tests for {@link V3AuthApiClient}. */
public class V3AuthApiClientTest {
    /** Verifies V3 token channels and expiry are exposed to streaming. */
    @Test
    public void exposesTokenChannelsAndExpiration() throws Exception {
        TokenSource.Fetcher fetcher = Mockito.mock(TokenSource.Fetcher.class);
        JsonObject body = Json.fromJson("{\"config\":{\"streaming\":{\"enabled\":true}}}", JsonObject.class);
        long now = System.currentTimeMillis() / 1000;
        Mockito.when(fetcher.fetch()).thenReturn(new TokenSource.TokenResponse(jwt(now + 3600, now), body));
        TelemetryRuntimeProducer telemetry = Mockito.mock(TelemetryRuntimeProducer.class);
        AuthenticationResponse response = new V3AuthApiClient(fetcher, telemetry).Authenticate();
        Mockito.verify(telemetry, Mockito.times(1)).recordTokenRefreshes();
        Assert.assertTrue(response.isPushEnabled());
        Assert.assertTrue(response.getChannels().contains("org_env_ls"));
        Assert.assertTrue(response.getChannels().contains("[?occupancy=metrics.publishers]control_pri"));
        Assert.assertEquals(3000, response.getExpiration());
        Assert.assertFalse(response.isRetry());
    }

    /** Verifies a reused grant schedules refresh from remaining expiry, not its original lifetime. */
    @Test
    public void agedGrantUsesRemainingExpiry() throws Exception {
        long now = System.currentTimeMillis() / 1000;
        TokenSource.Fetcher fetcher = Mockito.mock(TokenSource.Fetcher.class);
        Mockito.when(fetcher.fetch()).thenReturn(
                new TokenSource.TokenResponse(jwt(now + 1000, now - 10000), null),
                new TokenSource.TokenResponse(jwt(now + 100, now - 10000), null));
        V3AuthApiClient client = new V3AuthApiClient(fetcher);
        long remaining = client.Authenticate().getExpiration();
        Assert.assertTrue(remaining >= 300 && remaining <= 500);
        Assert.assertEquals(0, client.Authenticate().getExpiration());
    }

    /** Verifies valid JWTs using URL-only Base64 alphabet characters are accepted. */
    @Test
    public void urlSafeTokensAreAccepted() throws Exception {
        TokenSource.Fetcher fetcher = Mockito.mock(TokenSource.Fetcher.class);
        Mockito.when(fetcher.fetch()).thenReturn(new TokenSource.TokenResponse(urlSafeJwt(), null));
        AuthenticationResponse response = new V3AuthApiClient(fetcher).Authenticate();
        Assert.assertTrue(response.isPushEnabled());
        Assert.assertTrue(response.getChannels().contains("org_env_ls"));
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
        StringWriter output = new StringWriter();
        Logger logger = Logger.getLogger(V3AuthApiClient.class);
        WriterAppender appender = new WriterAppender(new SimpleLayout(), output);
        logger.addAppender(appender);
        try {
            TokenSource.Fetcher fetcher = Mockito.mock(TokenSource.Fetcher.class);
            Mockito.when(fetcher.fetch()).thenThrow(new AuthError("http_429", true));
            AuthenticationResponse response = new V3AuthApiClient(fetcher).Authenticate();
            Assert.assertFalse(response.isPushEnabled());
            Assert.assertTrue(response.isRetry());
            Assert.assertTrue(output.toString()
                    .contains("V3 streaming auth failed: reason=http_429, retryable=true"));
        } finally {
            logger.removeAppender(appender);
            appender.close();
        }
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
        TelemetryRuntimeProducer telemetry = Mockito.mock(TelemetryRuntimeProducer.class);
        V3AuthApiClient client = new V3AuthApiClient(tokenSource, telemetry);
        Assert.assertTrue(client.Authenticate().isPushEnabled());
        Assert.assertTrue(client.Authenticate().isPushEnabled());
        Mockito.verify(telemetry, Mockito.never()).recordTokenRefreshes();
        Mockito.verify(tokenSource, Mockito.times(1)).current();
        Mockito.verify(tokenSource, Mockito.times(1)).refresh(initial);
    }

    /** Verifies concurrent streaming starts use one ordered grant sequence. */
    @Test
    public void concurrentFactoryAuthenticationUsesSingleGrantSequence() throws Exception {
        TokenSource tokenSource = Mockito.mock(TokenSource.class);
        Grant initial = new Grant(jwt(), 3600, null);
        Mockito.when(tokenSource.current()).thenReturn(initial);
        Mockito.when(tokenSource.refresh(Mockito.any(Grant.class)))
                .thenAnswer(invocation -> new Grant(jwt(), 3600, null));
        V3AuthApiClient client = new V3AuthApiClient(tokenSource);
        int calls = 8;
        ExecutorService executor = Executors.newFixedThreadPool(calls);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> results = new ArrayList<>();
        try {
            for (int index = 0; index < calls; index++) {
                results.add(executor.submit(() -> {
                    start.await();
                    return client.Authenticate().isPushEnabled();
                }));
            }
            start.countDown();
            for (Future<Boolean> result : results) {
                Assert.assertTrue(result.get(5, TimeUnit.SECONDS));
            }
        } finally {
            executor.shutdownNow();
        }
        Mockito.verify(tokenSource, Mockito.times(1)).current();
        Mockito.verify(tokenSource, Mockito.times(calls - 1)).refresh(Mockito.any(Grant.class));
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

    private static String urlSafeJwt() {
        for (int suffix = 0; suffix < 1000; suffix++) {
            String payload = "{\"x-ably-capability\":\"{\\\"org_env_ls\\\":[\\\"subscribe\\\"],"
                    + "\\\"control_pri\\\":[\\\"subscribe\\\"]}\",\"exp\":3600,\"iat\":1000,\"pad\":\""
                    + suffix + "\uFFFD\"}";
            String encoded = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
            if (encoded.contains("-") || encoded.contains("_")) {
                return Base64.getUrlEncoder().withoutPadding().encodeToString("header".getBytes(StandardCharsets.UTF_8))
                        + "." + encoded + ".signature";
            }
        }
        throw new AssertionError("Could not generate a Base64URL-only payload");
    }

    private static String jwt() {
        return jwt(3600, 1000);
    }

    private static String jwt(long expiration, long issueAt) {
        String payload = "{\"x-ably-capability\":\"{\\\"org_env_ls\\\":[\\\"subscribe\\\"],"
                + "\\\"control_pri\\\":[\\\"subscribe\\\"]}\",\"exp\":" + expiration + ",\"iat\":" + issueAt + "}";
        return Base64.getEncoder().encodeToString("header".getBytes(StandardCharsets.UTF_8)) + "."
                + Base64.getEncoder().encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + ".signature";
    }
}
