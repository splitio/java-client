package io.split.client.largesegments;

import io.split.auth.Grant;
import io.split.auth.TokenSource;
import io.split.client.RequestDecorator;
import io.split.client.dtos.LargeSegmentDefinitionV2;
import io.split.telemetry.storage.TelemetryRuntimeProducer;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.SocketPolicy;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.junit.Assert;
import org.junit.Test;
import org.mockito.Mockito;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/** Tests RFD parsing, URL construction, retry metadata, and response outcomes. */
public class LargeSegmentRfdClientTest {
    private static final String EMPTY_DEFINITION = "{\"v\":\"2.0\",\"t\":\"LS_EMPTY\",\"cn\":42}";

    /** Verifies DTO parsing and exact path encoding with optional change numbers. */
    @Test
    public void successParsesDtoAndUriBuilderEncodesNameAndOptionalSince() throws Exception {
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(200).setBody(EMPTY_DEFINITION));
            server.enqueue(new MockResponse().setResponseCode(200).setBody(EMPTY_DEFINITION));
            LargeSegmentRfdClient client = client(server, apache);

            RfdResult.Success result = (RfdResult.Success) client.fetch("vip /%?# ü", 42L);
            Assert.assertEquals(42, result.definition().changeNumber);
            Assert.assertEquals(LargeSegmentDefinitionV2.TYPE_EMPTY, result.definition().type);
            Assert.assertEquals("/v2/largeSegmentDefinition/vip%20%2F%25%3F%23%20%C3%BC?since=42",
                    server.takeRequest().getPath());

            Assert.assertTrue(client.fetch("plain") instanceof RfdResult.Success);
            Assert.assertEquals("/v2/largeSegmentDefinition/plain", server.takeRequest().getPath());
            server.shutdown();
        }
    }

    /** Verifies RFD telemetry records response latency without treating validation as a storage commit. */
    @Test
    public void rfdTelemetryRecordsLatencyWithoutLastSync() throws Exception {
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(200).setBody(EMPTY_DEFINITION));
            server.enqueue(new MockResponse().setResponseCode(200).setBody(
                    "{\"v\":\"2.0\",\"t\":\"bad\",\"cn\":42}"));
            server.enqueue(new MockResponse().setResponseCode(304));
            TelemetryRuntimeProducer telemetry = Mockito.mock(TelemetryRuntimeProducer.class);
            LargeSegmentHttpClient httpClient = new LargeSegmentHttpClient(apache, tokens(),
                    new RequestDecorator(null), telemetry);
            LargeSegmentRfdClient client = new LargeSegmentRfdClient(server.url("/").uri(), httpClient);

            Assert.assertTrue(client.fetch("segment") instanceof RfdResult.Success);
            Assert.assertTrue(client.fetch("segment") instanceof RfdResult.InvalidDefinition);
            Assert.assertTrue(client.fetch("segment", 42L) instanceof RfdResult.NotModified);

            Mockito.verify(telemetry, Mockito.never()).recordLargeSegmentSuccessfulSync(Mockito.anyLong());
            Mockito.verify(telemetry, Mockito.times(3)).recordLargeSegmentSyncLatency(Mockito.anyLong());
            Mockito.verify(telemetry, Mockito.never()).recordLargeSegmentSyncError(Mockito.anyInt());
            server.shutdown();
        }
    }

    /** Verifies a second unauthorized response is terminal after one token refresh. */
    @Test
    public void secondUnauthorizedIsTerminalFailure() throws Exception {
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(401));
            server.enqueue(new MockResponse().setResponseCode(401));
            TokenSource tokens = Mockito.mock(TokenSource.class);
            Grant stale = new Grant("stale", 1000, null);
            Mockito.when(tokens.current()).thenReturn(stale);
            Mockito.when(tokens.refresh(stale)).thenReturn(new Grant("new", 2000, null));
            LargeSegmentRfdClient client = new LargeSegmentRfdClient(server.url("/").uri(),
                    new LargeSegmentHttpClient(apache, tokens));

            RfdResult.Failure result = (RfdResult.Failure) client.fetch("segment");
            Assert.assertEquals(401, result.statusCode().intValue());
            Assert.assertEquals("http_401", result.reason());
            Assert.assertEquals(2, server.getRequestCount());
            Mockito.verify(tokens, Mockito.times(1)).refresh(stale);
            server.shutdown();
        }
    }

    /** Verifies missing HTTP dependencies become non-retryable consumer failures. */
    @Test
    public void missingDependenciesAreNonRetryableFailures() {
        LargeSegmentRfdClient missingClient = new LargeSegmentRfdClient(URI.create("http://localhost"),
                new LargeSegmentHttpClient(null, null));
        RfdResult.Failure clientFailure = (RfdResult.Failure) missingClient.fetch("segment");
        Assert.assertEquals("http_client_missing", clientFailure.reason());

        LargeSegmentRfdClient missingTokens = new LargeSegmentRfdClient(URI.create("http://localhost"),
                new LargeSegmentHttpClient(Mockito.mock(CloseableHttpClient.class), null));
        RfdResult.Failure tokenFailure = (RfdResult.Failure) missingTokens.fetch("segment");
        Assert.assertEquals("token_source_missing", tokenFailure.reason());
    }

    /** Verifies HTTP statuses map to their typed RFD outcomes. */
    @Test
    public void statusesMapToTypedOutcomes() throws Exception {
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            LargeSegmentRfdClient client = client(server, apache);

            server.enqueue(new MockResponse().setResponseCode(304));
            Assert.assertTrue(client.fetch("segment") instanceof RfdResult.NotModified);
            server.enqueue(new MockResponse().setResponseCode(403));
            Assert.assertTrue(client.fetch("segment") instanceof RfdResult.Forbidden);
            server.enqueue(new MockResponse().setResponseCode(404));
            Assert.assertTrue(client.fetch("segment") instanceof RfdResult.NotFound);

            server.enqueue(new MockResponse().setResponseCode(429).setHeader("Retry-After", "17"));
            RfdResult.RetryableError throttled = (RfdResult.RetryableError) client.fetch("segment");
            Assert.assertEquals(429, throttled.statusCode().intValue());
            Assert.assertEquals(17, throttled.retryAfter().delaySeconds().longValue());
            Assert.assertEquals("17", throttled.retryAfter().value());
            RfdResult.RetryAfter compatibleRetryAfter = throttled.retryAfter();
            RetryAfter sharedRetryAfter = compatibleRetryAfter;
            Assert.assertEquals("17", sharedRetryAfter.value());

            server.enqueue(new MockResponse().setResponseCode(503));
            Assert.assertTrue(client.fetch("segment") instanceof RfdResult.RetryableError);
            server.enqueue(new MockResponse().setResponseCode(502));
            RfdResult.RetryableError badGateway = (RfdResult.RetryableError) client.fetch("segment");
            Assert.assertEquals(502, badGateway.statusCode().intValue());

            server.enqueue(new MockResponse().setResponseCode(400));
            RfdResult.Failure badRequest = (RfdResult.Failure) client.fetch("segment");
            Assert.assertEquals(400, badRequest.statusCode().intValue());
            server.enqueue(new MockResponse().setResponseCode(204));
            Assert.assertTrue(client.fetch("segment") instanceof RfdResult.Failure);
            server.shutdown();
        }
    }

    /** Verifies HTTP-date Retry-After values are metadata and never cause sleeping. */
    @Test
    public void httpDateRetryAfterIsMetadataAndDoesNotSleep() throws Exception {
        Instant now = Instant.parse("2026-12-18T00:00:00Z");
        String retryAt = DateTimeFormatter.RFC_1123_DATE_TIME.format(now.plusSeconds(15).atZone(ZoneOffset.UTC));
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(503).setHeader("Retry-After", retryAt));
            LargeSegmentHttpClient httpClient = new LargeSegmentHttpClient(apache, tokens());
            LargeSegmentRfdClient client = new LargeSegmentRfdClient(server.url("/").uri(), httpClient,
                    Clock.fixed(now, ZoneOffset.UTC));

            long started = System.nanoTime();
            RfdResult.RetryableError result = (RfdResult.RetryableError) client.fetch("segment");
            Assert.assertEquals(15, result.retryAfter().delaySeconds().longValue());
            Assert.assertEquals(retryAt, result.retryAfter().value());
            Assert.assertTrue((System.nanoTime() - started) < 5_000_000_000L);

            server.enqueue(new MockResponse().setResponseCode(503).setHeader("Retry-After",
                    DateTimeFormatter.RFC_1123_DATE_TIME.format(now.minusSeconds(1).atZone(ZoneOffset.UTC))));
            RfdResult.RetryableError past = (RfdResult.RetryableError) client.fetch("segment");
            Assert.assertEquals(0, past.retryAfter().delaySeconds().longValue());
            server.enqueue(new MockResponse().setResponseCode(503).setHeader("Retry-After", "invalid"));
            RfdResult.RetryableError invalid = (RfdResult.RetryableError) client.fetch("segment");
            Assert.assertNull(invalid.retryAfter().delaySeconds());
            Assert.assertEquals("invalid", invalid.retryAfter().value());
            server.shutdown();
        }
    }

    /** Verifies malformed and invalid DTOs remain distinct from network failures. */
    @Test
    public void malformedDtoAndValidationErrorsAreDistinctFromNetwork() throws Exception {
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            LargeSegmentRfdClient client = client(server, apache);

            server.enqueue(new MockResponse().setResponseCode(200).setBody("not-json"));
            RfdResult.InvalidDefinition malformed = (RfdResult.InvalidDefinition) client.fetch("segment");
            Assert.assertEquals(LargeSegmentDefinitionV2.DTO_MALFORMED, malformed.reason());
            Assert.assertNotNull(malformed.cause());

            server.enqueue(new MockResponse().setResponseCode(200).setBody(
                    "{\"v\":\"3.0\",\"t\":\"LS_EMPTY\",\"cn\":42}"));
            Assert.assertEquals(LargeSegmentDefinitionV2.DTO_VERSION,
                    ((RfdResult.InvalidDefinition) client.fetch("segment")).reason());
            server.enqueue(new MockResponse().setResponseCode(200).setBody(
                    "{\"v\":\"2.0\",\"t\":\"UNKNOWN\",\"cn\":42}"));
            Assert.assertEquals(LargeSegmentDefinitionV2.DTO_TYPE,
                    ((RfdResult.InvalidDefinition) client.fetch("segment")).reason());
            server.enqueue(new MockResponse().setResponseCode(200).setBody(
                    "{\"v\":\"2.0\",\"t\":\"LS_NEW_DEFINITION\",\"cn\":42}"));
            Assert.assertEquals(LargeSegmentDefinitionV2.DTO_MALFORMED,
                    ((RfdResult.InvalidDefinition) client.fetch("segment")).reason());
            server.enqueue(new MockResponse().setResponseCode(200).setBody(EMPTY_DEFINITION + "{}"));
            Assert.assertEquals(LargeSegmentDefinitionV2.DTO_MALFORMED,
                    ((RfdResult.InvalidDefinition) client.fetch("segment")).reason());
            server.shutdown();
        }
    }

    /** Verifies a connection failure during the response body is retryable. */
    @Test
    public void midBodyConnectionFailureIsRetryable() throws Exception {
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(200).setBody(EMPTY_DEFINITION)
                    .setHeader("Content-Length", EMPTY_DEFINITION.length() + 10)
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY));
            LargeSegmentRfdClient client = client(server, apache);

            RfdResult.RetryableError result = (RfdResult.RetryableError) client.fetch("segment");
            Assert.assertEquals("network", result.reason());
            Assert.assertNotNull(result.cause());
            server.shutdown();
        }
    }

    /** Verifies a connection failure before the response is retryable. */
    @Test
    public void connectionFailureIsRetryable() throws Exception {
        MockWebServer server = new MockWebServer();
        server.start();
        String endpoint = server.url("/").toString();
        server.shutdown();
        try (CloseableHttpClient apache = apache()) {
            LargeSegmentRfdClient client = new LargeSegmentRfdClient(java.net.URI.create(endpoint),
                    new LargeSegmentHttpClient(apache, tokens()));
            RfdResult.RetryableError result = (RfdResult.RetryableError) client.fetch("segment");
            Assert.assertEquals("network", result.reason());
            Assert.assertNotNull(result.cause());
        }
    }

    /** Verifies optional file-size presence survives RFD deserialization. */
    @Test
    public void fileSizePresenceIsPreserved() throws Exception {
        String template = "{\"v\":\"2.0\",\"t\":\"LS_NEW_DEFINITION\",\"cn\":42,"
                + "\"sn\":{\"u\":\"https://example.test/content\",\"f\":1,\"c\":0%s}}";
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(200).setBody(String.format(template, "")));
            server.enqueue(new MockResponse().setResponseCode(200).setBody(String.format(template, ",\"s\":0")));
            LargeSegmentRfdClient client = client(server, apache);

            LargeSegmentDefinitionV2.File absent = ((RfdResult.Success) client.fetch("segment")).definition().snapshot;
            Assert.assertTrue(absent instanceof LargeSegmentContentFile);
            Assert.assertFalse(((LargeSegmentContentFile) absent).sizePresent());
            LargeSegmentDefinitionV2.File zero = ((RfdResult.Success) client.fetch("segment")).definition().snapshot;
            Assert.assertTrue(zero instanceof LargeSegmentContentFile);
            Assert.assertTrue(((LargeSegmentContentFile) zero).sizePresent());
            Assert.assertEquals(0, zero.size);
            server.shutdown();
        }
    }

    private static LargeSegmentRfdClient client(MockWebServer server, CloseableHttpClient apache) {
        return new LargeSegmentRfdClient(server.url("/").uri(), new LargeSegmentHttpClient(apache, tokens()));
    }

    private static TokenSource tokens() {
        TokenSource tokens = Mockito.mock(TokenSource.class);
        try {
            Mockito.when(tokens.current()).thenReturn(new Grant("jwt", 2000, null));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return tokens;
    }

    private static CloseableHttpClient apache() {
        return HttpClients.custom().disableContentCompression().disableAutomaticRetries().disableRedirectHandling().build();
    }
}
