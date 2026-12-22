package io.split.client;

import io.split.SSEMockServer;
import io.split.SplitMockServer;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;
import org.awaitility.Awaitility;
import org.glassfish.grizzly.utils.Pair;
import org.glassfish.jersey.media.sse.OutboundEvent;
import org.junit.Assert;
import org.junit.Test;

import javax.ws.rs.sse.OutboundSseEvent;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** End-to-end large-segment push and polling recovery coverage. */
public class LargeSegmentPushIntegrationTest {
    private static final String FLAG = "large_flag";
    private static final String SEGMENT = "vip";

    /** Verifies snapshot, SSE delta, empty, and streaming-down polling synchronization. */
    @Test
    public void pushAndPollingSynchronizeLargeSegments() throws Exception {
        LargeSegmentDispatcher dispatcher = new LargeSegmentDispatcher();
        SplitMockServer splitServer = new SplitMockServer(dispatcher);
        SSEMockServer.SseEventQueue events = new SSEMockServer.SseEventQueue();
        SSEMockServer sseServer = new SSEMockServer(events, (token, version, channels) -> new Pair<>(null, true));
        SplitFactory factory = null;
        try {
            splitServer.start();
            sseServer.start();
            SplitClientConfig config = SplitClientConfig.builder()
                    .setBlockUntilReadyTimeout(10000)
                    .endpoint(splitServer.getUrl(), splitServer.getUrl())
                    .authServiceURL(splitServer.getUrl() + "/api/v3/auth")
                    .streamingServiceURL("http://localhost:" + sseServer.getPort())
                    .featuresRefreshRate(5)
                    .streamingEnabled(true)
                    .largeSegments(LargeSegmentsConfig.builder().engine(LargeSegmentsConfig.ENGINE_MEMORY).build())
                    .build();
            factory = SplitFactoryBuilder.build("fake-api-token", config);
            SplitClient client = factory.client();
            client.blockUntilReady();

            Awaitility.await().atMost(10, TimeUnit.SECONDS)
                    .until(() -> "on".equals(client.getTreatment("alice", FLAG)));
            Assert.assertEquals("off", client.getTreatment("bob", FLAG));

            events.push(update(2));
            Awaitility.await().atMost(10, TimeUnit.SECONDS)
                    .until(() -> "on".equals(client.getTreatment("bob", FLAG)));

            events.push(update(3));
            Awaitility.await().atMost(10, TimeUnit.SECONDS)
                    .until(() -> "off".equals(client.getTreatment("alice", FLAG)));

            events.push(SSEMockServer.CONNECTION_CLOSED_BY_REMOTE_HOST);
            Awaitility.await().atMost(15, TimeUnit.SECONDS)
                    .until(() -> "on".equals(client.getTreatment("carol", FLAG)));
            Assert.assertEquals(1, dispatcher.authRequests());
        } finally {
            if (factory != null) {
                factory.destroy();
            }
            splitServer.stop();
            sseServer.stop();
        }
    }

    private static OutboundSseEvent update(long changeNumber) {
        String data = "{\"type\":\"LS_DEFINITION_UPDATE_V2\",\"cn\":" + changeNumber
                + ",\"ls\":[{\"n\":\"vip\",\"cn\":" + changeNumber + ",\"i\":0}]}";
        String payload = "{\"id\":\"1\",\"channel\":\"org_env_ls\",\"data\":\""
                + data.replace("\\", "\\\\").replace("\"", "\\\"") + "\"}";
        return new OutboundEvent.Builder().name("message").data(payload).build();
    }

    private static final class LargeSegmentDispatcher extends Dispatcher {
        private final AtomicInteger _authRequests = new AtomicInteger();

        @Override
        public MockResponse dispatch(RecordedRequest request) {
            String path = request.getPath();
            if ("/api/v3/auth".equals(request.getRequestUrl().encodedPath())) {
                _authRequests.incrementAndGet();
                return new MockResponse().setBody("{\"token\":\"" + jwt() + "\",\"config\":{\"streaming\":{\"enabled\":true}}}");
            }
            if ("/api/splitChanges".equals(request.getRequestUrl().encodedPath())) {
                return new MockResponse().setBody("-1".equals(request.getRequestUrl().queryParameter("since"))
                        ? flagDefinition() : "{\"ff\":{\"d\":[],\"s\":1,\"t\":1},\"rbs\":{\"d\":[],\"s\":1,\"t\":1}}");
            }
            if (path.startsWith("/v2/largeSegmentDefinition/vip")) {
                String since = request.getRequestUrl().queryParameter("since");
                if (since == null) {
                    return new MockResponse().setBody(newDefinition(request, 1, "/content/v1", null));
                }
                if ("1".equals(since)) {
                    return new MockResponse().setBody(newDefinition(request, 2, "/content/v2", "/delta/v2"));
                }
                if ("2".equals(since)) {
                    return new MockResponse().setBody("{\"v\":2,\"t\":\"LS_EMPTY\",\"cn\":3}");
                }
                if ("3".equals(since)) {
                    return new MockResponse().setBody(newDefinition(request, 4, "/content/v4", null));
                }
                return new MockResponse().setResponseCode(304);
            }
            if ("/content/v1".equals(path)) {
                return new MockResponse().setBody("alice\n");
            }
            if ("/delta/v2".equals(path)) {
                return new MockResponse().setBody("+bob\n");
            }
            if ("/content/v2".equals(path)) {
                return new MockResponse().setBody("alice\nbob\n");
            }
            if ("/content/v4".equals(path)) {
                return new MockResponse().setBody("carol\n");
            }
            return new MockResponse().setResponseCode(200).setBody("{}");
        }

        private int authRequests() {
            return _authRequests.get();
        }

        private static String newDefinition(RecordedRequest request, long changeNumber,
                                            String snapshotPath, String deltaPath) {
            String snapshotUrl = request.getRequestUrl().resolve(snapshotPath).toString();
            String delta = deltaPath == null ? "" : ",\"dl\":[{\"u\":\""
                    + request.getRequestUrl().resolve(deltaPath).toString()
                    + "\",\"f\":0,\"c\":0,\"k\":1,\"sc\":" + (changeNumber - 1) + ",\"tc\":" + changeNumber + "}]";
            return "{\"v\":2,\"t\":\"LS_NEW_DEFINITION\",\"cn\":" + changeNumber
                    + ",\"sn\":{\"u\":\"" + snapshotUrl + "\",\"f\":0,\"c\":0,\"k\":1}" + delta + "}";
        }

        private static String flagDefinition() {
            return "{\"ff\":{\"d\":[{\"trafficTypeName\":\"user\",\"name\":\"large_flag\",\"status\":\"ACTIVE\","
                    + "\"trafficAllocation\":100,\"trafficAllocationSeed\":1,\"seed\":1,"
                    + "\"killed\":false,\"defaultTreatment\":\"off\",\"changeNumber\":1,\"algo\":2,\"configurations\":{},"
                    + "\"conditions\":[{\"conditionType\":\"ROLLOUT\",\"matcherGroup\":{\"combiner\":\"AND\","
                    + "\"matchers\":[{\"keySelector\":{\"trafficType\":\"user\",\"attribute\":null},"
                    + "\"matcherType\":\"IN_LARGE_SEGMENT\",\"negate\":false,"
                    + "\"userDefinedLargeSegmentMatcherData\":{\"largeSegmentName\":\"vip\"}}]},"
                    + "\"partitions\":[{\"treatment\":\"on\",\"size\":100}],\"label\":\"large segment\"}]}],"
                    + "\"s\":-1,\"t\":1},\"rbs\":{\"d\":[],\"s\":-1,\"t\":-1}}";
        }

        private static String jwt() {
            long now = System.currentTimeMillis() / 1000;
            String payload = "{\"x-ably-capability\":\"{\\\"org_env_ls\\\":[\\\"subscribe\\\"],"
                    + "\\\"control_pri\\\":[\\\"subscribe\\\"]}\",\"exp\":" + (now + 3600) + ",\"iat\":" + now + "}";
            return Base64.getEncoder().encodeToString("header".getBytes(StandardCharsets.UTF_8)) + "."
                    + Base64.getEncoder().encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + ".signature";
        }
    }
}
