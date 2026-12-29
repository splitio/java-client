package io.split.auth;

import com.google.gson.JsonObject;
import io.split.client.RequestDecorator;
import io.split.client.SplitClientConfig;
import io.split.client.utils.SDKMetadata;
import io.split.service.SplitHttpClientImpl;
import io.split.telemetry.domain.enums.HTTPLatenciesEnum;
import io.split.telemetry.domain.enums.LastSynchronizationRecordsEnum;
import io.split.telemetry.storage.TelemetryRuntimeProducer;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.junit.Assert;
import org.junit.Test;
import org.mockito.Mockito;

import java.lang.reflect.Field;

public class V3AuthTokenFetcherTest {

    /** Verifies that a custom V3 endpoint keeps its query and adds large-segment capabilities. */
    @Test
    public void customEndpointIsUsedVerbatimWithLargeSegmentCapabilities() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(200).setBody(
                    "{\"token\":\"jwt-value\",\"config\":{\"streaming\":{\"enabled\":false}}}"));
            String endpoint = server.url("/custom/v3/auth?existing=yes").toString();
            try (SplitHttpClientImpl httpClient = SplitHttpClientImpl.create(
                    HttpClients.custom().disableAutomaticRetries().build(),
                    new RequestDecorator(null), "sdk-key", new SDKMetadata("java-test", "ip", "machine"))) {
                TelemetryRuntimeProducer telemetry = Mockito.mock(TelemetryRuntimeProducer.class);
                TokenSource.TokenResponse response = new V3AuthTokenFetcher(httpClient, endpoint, telemetry).fetch();

                Assert.assertEquals("jwt-value", response.jwt());
                Assert.assertTrue(response.response() instanceof JsonObject);
                Assert.assertFalse(((JsonObject) response.response()).getAsJsonObject("config")
                        .getAsJsonObject("streaming").get("enabled").getAsBoolean());
                RecordedRequest request = server.takeRequest();
                Assert.assertEquals("/custom/v3/auth?existing=yes&capabilities=flags-ss%2Clarge-segments", request.getPath());
                Assert.assertFalse(request.getPath().contains("s=1.3"));
                Mockito.verify(telemetry).recordSuccessfulSync(
                        Mockito.eq(LastSynchronizationRecordsEnum.TOKEN), Mockito.anyLong());
                Mockito.verify(telemetry).recordSyncLatency(Mockito.eq(HTTPLatenciesEnum.TOKEN), Mockito.anyLong());
                Assert.assertEquals("Bearer sdk-key", request.getHeader("Authorization"));
            } finally {
                server.shutdown();
            }
        }
    }

    /** Verifies legacy v2 auth paths become v3 while proxy-specific endpoints remain unchanged. */
    @Test
    public void legacyV2EndpointsMapToV3AndCustomEndpointsStayVerbatim() throws Exception {
        try (SplitHttpClientImpl httpClient = SplitHttpClientImpl.create(
                HttpClients.custom().disableAutomaticRetries().build(),
                new RequestDecorator(null), "sdk-key", new SDKMetadata("java-test", "ip", "machine"))) {
            V3AuthTokenFetcher defaults = new V3AuthTokenFetcher(httpClient, SplitClientConfig.AUTH_ENDPOINT);
            V3AuthTokenFetcher customV2 = new V3AuthTokenFetcher(httpClient, "https://auth.split-stage.io/api/v2/auth");
            V3AuthTokenFetcher custom = new V3AuthTokenFetcher(httpClient, "https://proxy.example/custom-auth");
            Assert.assertEquals(V3AuthTokenFetcher.DEFAULT_V3_AUTH_ENDPOINT, endpoint(defaults));
            Assert.assertEquals("https://auth.split-stage.io/api/v3/auth", endpoint(customV2));
            Assert.assertEquals("https://proxy.example/custom-auth", endpoint(custom));
        }
    }

    /** Verifies a v2 path is upgraded to v3 without losing its existing query parameters. */
    @Test
    public void v2EndpointIsUpgradedToV3WithExistingQuery() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(200).setBody("{\"token\":\"jwt-value\"}"));
            String endpoint = server.url("/api/v2/auth?existing=yes").toString();
            try (SplitHttpClientImpl httpClient = SplitHttpClientImpl.create(
                    HttpClients.custom().disableAutomaticRetries().build(),
                    new RequestDecorator(null), "sdk-key", new SDKMetadata("java-test", "ip", "machine"))) {
                new V3AuthTokenFetcher(httpClient, endpoint).fetch();

                RecordedRequest request = server.takeRequest();
                Assert.assertEquals("/api/v3/auth?existing=yes&capabilities=flags-ss%2Clarge-segments", request.getPath());
            } finally {
                server.shutdown();
            }
        }
    }

    @Test
    public void authErrorsExposeReasonAndRetryability() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            try (SplitHttpClientImpl httpClient = SplitHttpClientImpl.create(
                    HttpClients.custom().disableAutomaticRetries().build(),
                    new RequestDecorator(null), "sdk-key", new SDKMetadata("java-test", "ip", "machine"))) {
                TelemetryRuntimeProducer telemetry = Mockito.mock(TelemetryRuntimeProducer.class);
                V3AuthTokenFetcher fetcher = new V3AuthTokenFetcher(httpClient, server.url("/auth").toString(), telemetry);
                server.enqueue(new MockResponse().setResponseCode(401));
                assertAuthError(fetcher, "http_401", false);
                server.enqueue(new MockResponse().setResponseCode(429));
                assertAuthError(fetcher, "http_429", true);
                server.enqueue(new MockResponse().setResponseCode(503));
                assertAuthError(fetcher, "http_503", true);
                server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
                assertAuthError(fetcher, "invalid_response", true);
                Mockito.verify(telemetry, Mockito.times(1)).recordAuthRejections();
                Mockito.verify(telemetry, Mockito.never()).recordSuccessfulSync(
                        Mockito.eq(LastSynchronizationRecordsEnum.TOKEN), Mockito.anyLong());
                Mockito.verify(telemetry, Mockito.never()).recordSyncLatency(
                        Mockito.eq(HTTPLatenciesEnum.TOKEN), Mockito.anyLong());
            } finally {
                server.shutdown();
            }
        }
    }

    private static void assertAuthError(TokenSource.Fetcher fetcher, String reason, boolean retryable) {
        try {
            fetcher.fetch();
            Assert.fail("expected AuthError");
        } catch (AuthError error) {
            Assert.assertEquals(reason, error.reason());
            Assert.assertEquals(retryable, error.retryable());
        }
    }

    private static String endpoint(V3AuthTokenFetcher fetcher) throws Exception {
        Field field = V3AuthTokenFetcher.class.getDeclaredField("_endpoint");
        field.setAccessible(true);
        return field.get(fetcher).toString();
    }
}
