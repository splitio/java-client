package io.split.client.largesegments;

import io.split.auth.AuthError;
import io.split.auth.Grant;
import io.split.auth.TokenSource;
import io.split.client.RequestDecorator;
import io.split.telemetry.storage.TelemetryRuntimeProducer;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okio.Buffer;
import org.apache.log4j.Level;
import org.apache.log4j.Logger;
import org.apache.log4j.SimpleLayout;
import org.apache.log4j.WriterAppender;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.HttpHeaders;
import org.apache.hc.core5.http.message.BasicClassicHttpResponse;
import org.junit.Assert;
import org.junit.Test;
import org.mockito.Mockito;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringWriter;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;

public class LargeSegmentHttpClientTest {

    @Test
    public void gzipBytesAreRawAndRequestHasOnlyBearerJwt() throws Exception {
        byte[] gzip = gzip("raw-content");
        try (MockWebServer server = new MockWebServer();
             CloseableHttpClient apache = rawApacheClient()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(200)
                    .setHeader("Content-Encoding", "gzip")
                    .setHeader("Content-Type", "application/gzip")
                    .setBody(new Buffer().write(gzip)));
            TokenSource tokens = Mockito.mock(TokenSource.class);
            Mockito.when(tokens.current()).thenReturn(new Grant("jwt-one", 2000, null));
            LargeSegmentHttpClient client = new LargeSegmentHttpClient(apache, tokens);

            try (LargeSegmentHttpResponse response = client.get(server.url("/content").uri())) {
                Assert.assertArrayEquals(gzip, bytes(response.body()));
            }
            RecordedRequest request = server.takeRequest();
            Assert.assertEquals("Bearer jwt-one", request.getHeader(HttpHeaders.AUTHORIZATION));
            Assert.assertNull(request.getHeader("SplitSDKAuthorization"));
            Assert.assertNull(request.getHeader("SplitSDKClientKey"));
            Assert.assertNull(request.getHeader("X-Custom-Decorator"));
            Assert.assertNull(request.getHeader(HttpHeaders.ACCEPT_ENCODING));
            server.shutdown();
        }
    }

    /** Verifies successful and failed requests update large-segment telemetry. */
    @Test
    public void httpOutcomesAreRecordedInTelemetry() throws Exception {
        try (MockWebServer server = new MockWebServer();
             CloseableHttpClient apache = rawApacheClient()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(200).setBody("ok"));
            server.enqueue(new MockResponse().setResponseCode(500));
            server.enqueue(new MockResponse().setResponseCode(304));
            server.enqueue(new MockResponse().setResponseCode(200).setBody("incomplete"));
            TokenSource tokens = Mockito.mock(TokenSource.class);
            Mockito.when(tokens.current()).thenReturn(new Grant("jwt-one", 2000, null));
            TelemetryRuntimeProducer telemetry = Mockito.mock(TelemetryRuntimeProducer.class);
            LargeSegmentHttpClient client = new LargeSegmentHttpClient(apache, tokens,
                    new RequestDecorator(null), telemetry);

            try (LargeSegmentHttpResponse response = client.get(server.url("/ok").uri())) {
                Assert.assertEquals(200, response.statusCode());
            }
            try {
                client.get(server.url("/error").uri());
                Assert.fail("expected HTTP failure");
            } catch (LargeSegmentHttpException expected) {
                Assert.assertEquals(500, expected.statusCode());
            }
            try {
                client.get(server.url("/not-modified").uri());
                Assert.fail("expected 304 response");
            } catch (LargeSegmentHttpException expected) {
                Assert.assertEquals(304, expected.statusCode());
            }
            try (LargeSegmentHttpResponse response = client.get(server.url("/incomplete").uri())) {
                Assert.assertEquals(200, response.statusCode());
            }

            Mockito.verify(telemetry, Mockito.never()).recordLargeSegmentSuccessfulSync(Mockito.anyLong());
            Mockito.verify(telemetry).recordLargeSegmentSyncError(500);
            Mockito.verify(telemetry, Mockito.times(4)).recordLargeSegmentSyncLatency(Mockito.anyLong());
            server.shutdown();
        }
    }

    /** Verifies telemetry producer failures are isolated from SDK behavior. */
    @Test
    public void telemetryFailuresAreContained() {
        TelemetryRuntimeProducer telemetry = Mockito.mock(TelemetryRuntimeProducer.class);
        Mockito.doThrow(new RuntimeException("telemetry")).when(telemetry)
                .recordLargeSegmentSuccessfulSync(Mockito.anyLong());
        Mockito.doThrow(new RuntimeException("telemetry")).when(telemetry)
                .recordLargeSegmentSyncError(Mockito.anyInt());
        Mockito.doThrow(new RuntimeException("telemetry")).when(telemetry)
                .recordLargeSegmentSyncLatency(Mockito.anyLong());
        Mockito.doThrow(new RuntimeException("telemetry")).when(telemetry).recordLargeSegmentUpdateFromSSE();

        LargeSegmentTelemetry.success(telemetry);
        LargeSegmentTelemetry.error(telemetry, 500);
        LargeSegmentTelemetry.latency(telemetry, 1);
        LargeSegmentTelemetry.updateFromSse(telemetry);
    }

    /** Verifies missing constructor dependencies produce a checked error instead of escaping null failures. */
    @Test
    public void nullDependenciesAreContained() throws Exception {
        LargeSegmentHttpClient client = new LargeSegmentHttpClient(null, null, null, null);
        try {
            client.get(URI.create("http://localhost/segment"));
            Assert.fail("expected missing-client failure");
        } catch (AuthError expected) {
            Assert.assertEquals("http_client_missing", expected.reason());
            Assert.assertFalse(expected.retryable());
        }
        client.close();
    }

    /** Verifies close failures record latency once without advancing last sync. */
    @Test
    public void closeFailureRecordsOnlyLatency() throws Exception {
        CloseableHttpResponse apacheResponse = CloseableHttpResponse.create(new BasicClassicHttpResponse(200),
                (ignored, mode) -> {
                    throw new IOException("close");
                });
        TelemetryRuntimeProducer telemetry = Mockito.mock(TelemetryRuntimeProducer.class);
        LargeSegmentHttpResponse response = new LargeSegmentHttpResponse(apacheResponse, telemetry,
                System.currentTimeMillis());

        try {
            response.close();
            Assert.fail("expected close failure");
        } catch (IOException expected) {
            Assert.assertEquals("close", expected.getMessage());
        }

        Mockito.verify(telemetry).recordLargeSegmentSyncLatency(Mockito.anyLong());
        Mockito.verify(telemetry, Mockito.never()).recordLargeSegmentSuccessfulSync(Mockito.anyLong());
    }

    /** Verifies millisecond response timings are converted to the producer's microsecond contract. */
    @Test
    public void latencyUsesMicroseconds() {
        TelemetryRuntimeProducer telemetry = Mockito.mock(TelemetryRuntimeProducer.class);

        LargeSegmentTelemetry.latency(telemetry, 1500);

        Mockito.verify(telemetry).recordLargeSegmentSyncLatency(1_500_000);
    }

    @Test
    public void debugLogOmitsQueryCredentialsAndHeaders() throws Exception {
        Logger logger = Logger.getLogger(LargeSegmentHttpClient.class);
        Level previousLevel = logger.getLevel();
        StringWriter output = new StringWriter();
        WriterAppender appender = new WriterAppender(new SimpleLayout(), output);
        logger.addAppender(appender);
        logger.setLevel(Level.DEBUG);
        try (MockWebServer server = new MockWebServer();
             CloseableHttpClient apache = rawApacheClient()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(200).setBody("ok"));
            TokenSource tokens = Mockito.mock(TokenSource.class);
            Mockito.when(tokens.current()).thenReturn(new Grant("jwt-one", 2000, null));
            LargeSegmentHttpClient client = new LargeSegmentHttpClient(apache, tokens);

            try (LargeSegmentHttpResponse response = client.get(server.url("/content?token=secret").uri())) {
                Assert.assertEquals(200, response.statusCode());
            }

            String log = output.toString();
            Assert.assertTrue(log.contains("GET http://"));
            Assert.assertTrue(log.contains("/content"));
            Assert.assertTrue(log.contains("200"));
            Assert.assertFalse(log.contains("secret"));
            Assert.assertFalse(log.contains("jwt-one"));
            Assert.assertFalse(log.contains("Authorization"));
            server.shutdown();
        } finally {
            logger.removeAppender(appender);
            logger.setLevel(previousLevel);
            appender.close();
        }
    }

    @Test
    public void customHeadersAreAppliedWithoutOverridingBearer() throws Exception {
        try (MockWebServer server = new MockWebServer();
             CloseableHttpClient apache = rawApacheClient()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(200).setBody("ok"));
            TokenSource tokens = Mockito.mock(TokenSource.class);
            Mockito.when(tokens.current()).thenReturn(new Grant("jwt-one", 2000, null));
            RequestDecorator decorator = new RequestDecorator(context -> {
                Map<String, List<String>> headers = new HashMap<>();
                headers.put("X-Custom-Decorator", Collections.singletonList("gateway"));
                headers.put(HttpHeaders.AUTHORIZATION, Collections.singletonList("Bearer wrong"));
                return headers;
            });
            LargeSegmentHttpClient client = new LargeSegmentHttpClient(apache, tokens, decorator);

            try (LargeSegmentHttpResponse response = client.get(server.url("/content").uri())) {
                Assert.assertEquals(200, response.statusCode());
            }
            RecordedRequest request = server.takeRequest();
            Assert.assertEquals("gateway", request.getHeader("X-Custom-Decorator"));
            Assert.assertEquals("Bearer jwt-one", request.getHeader(HttpHeaders.AUTHORIZATION));
            server.shutdown();
        }
    }

    @Test
    public void unauthenticatedRequestOmitsDecoratorCredentialsAndDoesNotUseTokenSource() throws Exception {
        try (MockWebServer server = new MockWebServer();
             CloseableHttpClient apache = rawApacheClient()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(200).setBody("ok"));
            TokenSource tokens = Mockito.mock(TokenSource.class);
            RequestDecorator decorator = new RequestDecorator(context -> {
                Map<String, List<String>> headers = new HashMap<>();
                headers.put("X-Custom-Decorator", Collections.singletonList("gateway"));
                headers.put("X-Api-Key", Collections.singletonList("secret"));
                headers.put(HttpHeaders.COOKIE, Collections.singletonList("session=secret"));
                headers.put(HttpHeaders.AUTHORIZATION, Collections.singletonList("Bearer wrong"));
                return headers;
            });
            LargeSegmentHttpClient client = new LargeSegmentHttpClient(apache, tokens, decorator);

            try (LargeSegmentHttpResponse response = client.get(server.url("/presigned").uri(), false)) {
                Assert.assertEquals(200, response.statusCode());
            }

            RecordedRequest request = server.takeRequest();
            Assert.assertNull(request.getHeader("X-Custom-Decorator"));
            Assert.assertNull(request.getHeader("X-Api-Key"));
            Assert.assertNull(request.getHeader(HttpHeaders.COOKIE));
            Assert.assertNull(request.getHeader(HttpHeaders.AUTHORIZATION));
            Mockito.verifyZeroInteractions(tokens);
            server.shutdown();
        }
    }

    @Test
    public void firstUnauthorizedConditionallyRefreshesAndRetriesOnce() throws Exception {
        try (MockWebServer server = new MockWebServer();
             CloseableHttpClient apache = rawApacheClient()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(401));
            server.enqueue(new MockResponse().setResponseCode(200).setBody("ok"));
            TokenSource tokens = Mockito.mock(TokenSource.class);
            Grant stale = new Grant("stale-jwt", 1000, null);
            Grant refreshed = new Grant("new-jwt", 2000, null);
            Mockito.when(tokens.current()).thenReturn(stale);
            Mockito.when(tokens.refresh(stale)).thenReturn(refreshed);
            LargeSegmentHttpClient client = new LargeSegmentHttpClient(apache, tokens);

            try (LargeSegmentHttpResponse response = client.get(server.url("/rfd").uri())) {
                Assert.assertEquals("ok", new String(bytes(response.body()), StandardCharsets.UTF_8));
            }
            Assert.assertEquals("Bearer stale-jwt", server.takeRequest().getHeader(HttpHeaders.AUTHORIZATION));
            Assert.assertEquals("Bearer new-jwt", server.takeRequest().getHeader(HttpHeaders.AUTHORIZATION));
            Assert.assertEquals(2, server.getRequestCount());
            Mockito.verify(tokens).refresh(stale);
            Mockito.verify(tokens).current();
            server.shutdown();
        }
    }

    @Test
    public void staleRefreshFailureDoesNotRetryRejectedGrant() throws Exception {
        try (MockWebServer server = new MockWebServer();
             CloseableHttpClient apache = rawApacheClient()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(401));
            TokenSource tokens = Mockito.mock(TokenSource.class);
            Grant stale = new Grant("stale-jwt", 1000, null);
            Mockito.when(tokens.current()).thenReturn(stale);
            Mockito.when(tokens.refresh(stale)).thenThrow(new AuthError("stale_token", true));
            LargeSegmentHttpClient client = new LargeSegmentHttpClient(apache, tokens);

            try {
                client.get(server.url("/rfd").uri());
                Assert.fail("expected AuthError");
            } catch (AuthError error) {
                Assert.assertEquals("stale_token", error.reason());
            }
            Assert.assertEquals(1, server.getRequestCount());
            Mockito.verify(tokens).refresh(stale);
            server.shutdown();
        }
    }

    @Test
    public void secondUnauthorizedFailsAndClosesBothResponses() throws Exception {
        CloseableHttpClient apache = Mockito.mock(CloseableHttpClient.class);
        AtomicInteger firstClosed = new AtomicInteger();
        AtomicInteger secondClosed = new AtomicInteger();
        CloseableHttpResponse first = response(401, firstClosed);
        CloseableHttpResponse second = response(401, secondClosed);
        Mockito.when(apache.execute(Mockito.anyObject())).thenReturn(first, second);
        TokenSource tokens = Mockito.mock(TokenSource.class);
        Grant stale = new Grant("stale-jwt", 1000, null);
        Mockito.when(tokens.current()).thenReturn(stale);
        Mockito.when(tokens.refresh(stale)).thenReturn(new Grant("new-jwt", 2000, null));
        LargeSegmentHttpClient client = new LargeSegmentHttpClient(apache, tokens);

        try {
            client.get(URI.create("https://example.test/rfd"));
            Assert.fail("expected LargeSegmentHttpException");
        } catch (LargeSegmentHttpException error) {
            Assert.assertEquals(401, error.statusCode());
        }
        Mockito.verify(tokens).refresh(stale);
        Assert.assertEquals(1, firstClosed.get());
        Assert.assertEquals(1, secondClosed.get());
    }

    @Test
    public void nonSuccessClosesResponseAndSuccessClosesWithCaller() throws Exception {
        CloseableHttpClient apache = Mockito.mock(CloseableHttpClient.class);
        AtomicInteger failureClosed = new AtomicInteger();
        AtomicInteger successClosed = new AtomicInteger();
        CloseableHttpResponse failure = response(500, failureClosed);
        CloseableHttpResponse success = response(200, successClosed);
        Mockito.when(apache.execute(Mockito.anyObject())).thenReturn(failure, success);
        TokenSource tokens = Mockito.mock(TokenSource.class);
        Mockito.when(tokens.current()).thenReturn(new Grant("jwt", 2000, null));
        LargeSegmentHttpClient client = new LargeSegmentHttpClient(apache, tokens);

        try {
            client.get(URI.create("https://example.test/failure"));
            Assert.fail("expected LargeSegmentHttpException");
        } catch (LargeSegmentHttpException error) {
            Assert.assertEquals(500, error.statusCode());
        }
        Assert.assertEquals(1, failureClosed.get());

        LargeSegmentHttpResponse response = client.get(URI.create("https://example.test/success"));
        Assert.assertEquals(0, successClosed.get());
        response.close();
        Assert.assertEquals(1, successClosed.get());
        client.close();
        Mockito.verify(apache).close();
    }

    @Test
    public void redirectsAreNotFollowed() throws Exception {
        try (MockWebServer server = new MockWebServer();
             CloseableHttpClient apache = rawApacheClient()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", server.url("/other")));
            TokenSource tokens = Mockito.mock(TokenSource.class);
            Mockito.when(tokens.current()).thenReturn(new Grant("jwt", 2000, null));
            LargeSegmentHttpClient client = new LargeSegmentHttpClient(apache, tokens);
            try {
                client.get(server.url("/original").uri());
                Assert.fail("expected LargeSegmentHttpException");
            } catch (LargeSegmentHttpException error) {
                Assert.assertEquals(302, error.statusCode());
            }
            Assert.assertEquals(1, server.getRequestCount());
            server.shutdown();
        }
    }

    private static CloseableHttpClient rawApacheClient() {
        return HttpClients.custom()
                .disableContentCompression()
                .disableAutomaticRetries()
                .disableRedirectHandling()
                .build();
    }

    private static CloseableHttpResponse response(int status, AtomicInteger closed) {
        return CloseableHttpResponse.create(new BasicClassicHttpResponse(status),
                (response, mode) -> closed.incrementAndGet());
    }

    private static byte[] gzip(String value) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(output)) {
            gzip.write(value.getBytes(StandardCharsets.UTF_8));
        }
        return output.toByteArray();
    }

    private static byte[] bytes(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[128];
        int read;
        while ((read = input.read(buffer)) != -1) {
            output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }
}
