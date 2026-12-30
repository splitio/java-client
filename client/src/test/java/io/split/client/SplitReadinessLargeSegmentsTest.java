package io.split.client;

import io.split.auth.Grant;
import io.split.auth.TokenSource;
import io.split.client.dtos.FallbackTreatmentCalculator;
import io.split.client.events.NoopEventsStorageImp;
import io.split.client.impressions.ImpressionsManager;
import io.split.client.interceptors.FlagSetsFilter;
import io.split.client.largesegments.LargeSegmentContentClient;
import io.split.client.largesegments.LargeSegmentHttpClient;
import io.split.client.largesegments.LargeSegmentRfdClient;
import io.split.client.largesegments.LargeSegmentSynchronizer;
import io.split.client.lifecycle.SdkEventsNotifier;
import io.split.engine.SDKReadinessGates;
import io.split.engine.evaluator.Evaluator;
import io.split.storages.SplitCacheConsumer;
import io.split.storages.memory.InMemoryLargeSegmentStorage;
import io.split.telemetry.storage.TelemetryStorage;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.junit.Assert;
import org.junit.Test;
import org.mockito.Mockito;

import java.net.URI;
import java.util.Collections;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeoutException;

/** Tests large-segment readiness through the public client and manager APIs. */
public class SplitReadinessLargeSegmentsTest {

    /** Verifies the client no-argument form waits and reports a distinct large-segments timeout. */
    @Test
    public void clientDefaultWaitHasDistinctLargeSegmentsTimeout() throws Exception {
        try (ReadinessFixture fixture = new ReadinessFixture()) {
            SplitClient client = client(readyGates(), 30, fixture.synchronizer);
            try {
                client.blockUntilReady();
                Assert.fail("Expected large-segment readiness to time out");
            } catch (LargeSegmentsTimeoutException e) {
                Assert.assertTrue(e instanceof TimeoutException);
                Assert.assertTrue(e.getMessage().contains("Large segments"));
            }
        }
    }

    /** Verifies the client can wait for flags only without waiting for large segments. */
    @Test
    public void clientCanOptOutOfLargeSegmentsWait() throws Exception {
        try (ReadinessFixture fixture = new ReadinessFixture()) {
            client(readyGates(), 30, fixture.synchronizer).blockUntilReady(false);
        }
    }

    /** Verifies no referenced large segments makes the default client wait complete immediately. */
    @Test
    public void clientWithNoReferencesIsReadyImmediately() throws Exception {
        try (ReadinessFixture fixture = new ReadinessFixture()) {
            fixture.synchronizer.onDefinitionsChanged(Collections.emptySet());
            client(readyGates(), 30, fixture.synchronizer).blockUntilReady();
        }
    }

    /** Verifies flags and large segments consume one timeout budget rather than two. */
    @Test
    public void clientUsesOneSharedTimeoutBudget() throws Exception {
        SDKReadinessGates gates = Mockito.mock(SDKReadinessGates.class);
        Mockito.when(gates.waitUntilInternalReady(500)).thenAnswer(invocation -> {
            Thread.sleep(300);
            return true;
        });
        try (ReadinessFixture fixture = new ReadinessFixture()) {
            long start = System.nanoTime();
            try {
                client(gates, 500, fixture.synchronizer).blockUntilReady();
                Assert.fail("Expected large-segment readiness to time out");
            } catch (LargeSegmentsTimeoutException expected) {
                long elapsedMs = (System.nanoTime() - start) / 1_000_000;
                Assert.assertTrue("The large-segment wait received a second full timeout: " + elapsedMs,
                        elapsedMs < 700);
            }
        }
    }

    /** Verifies the manager exposes the same default wait and distinct timeout. */
    @Test
    public void managerDefaultWaitHasDistinctLargeSegmentsTimeout() throws Exception {
        TelemetryStorage telemetry = Mockito.mock(TelemetryStorage.class);
        SdkEventsNotifier notifier = Mockito.mock(SdkEventsNotifier.class);
        try (ReadinessFixture fixture = new ReadinessFixture()) {
            SplitManager manager = manager(readyGates(), 30, fixture.synchronizer, telemetry, notifier);
            try {
                manager.blockUntilReady();
                Assert.fail("Expected large-segment readiness to time out");
            } catch (LargeSegmentsTimeoutException expected) {
                Assert.assertTrue(expected.getMessage().contains("Large segments"));
            }
            Mockito.verify(telemetry).recordBURTimeout();
        }
    }

    /** Verifies the manager can wait for flags only and returns immediately with no references. */
    @Test
    public void managerSupportsOptOutAndEmptyReferences() throws Exception {
        TelemetryStorage telemetry = Mockito.mock(TelemetryStorage.class);
        SdkEventsNotifier notifier = Mockito.mock(SdkEventsNotifier.class);
        try (ReadinessFixture fixture = new ReadinessFixture()) {
            SplitManager manager = manager(readyGates(), 30, fixture.synchronizer, telemetry, notifier);
            manager.blockUntilReady(false);
            fixture.synchronizer.onDefinitionsChanged(Collections.emptySet());
            manager.blockUntilReady();
        }
    }

    /** Verifies localhost inherits the interface overload without a class-specific implementation. */
    @Test
    public void localhostManagerInheritsReadinessOverload() throws Exception {
        SplitManager manager = LocalhostSplitManager.of(Collections.emptyMap());
        manager.blockUntilReady(false);
        manager.blockUntilReady();
    }

    private static SDKReadinessGates readyGates() {
        SDKReadinessGates gates = new SDKReadinessGates();
        gates.sdkInternalReady();
        return gates;
    }

    private static SplitClient client(SDKReadinessGates gates, int timeoutMs,
                                      LargeSegmentSynchronizer synchronizer) {
        SplitClientConfig config = SplitClientConfig.builder().setBlockUntilReadyTimeout(timeoutMs).build();
        TelemetryStorage telemetry = Mockito.mock(TelemetryStorage.class);
        return new SplitClientImpl(Mockito.mock(SplitFactory.class), Mockito.mock(SplitCacheConsumer.class),
                Mockito.mock(ImpressionsManager.class), NoopEventsStorageImp.create(), config, gates,
                Mockito.mock(Evaluator.class), telemetry, telemetry, Mockito.mock(FlagSetsFilter.class),
                Mockito.mock(FallbackTreatmentCalculator.class), null, synchronizer);
    }

    private static SplitManager manager(SDKReadinessGates gates, int timeoutMs,
                                        LargeSegmentSynchronizer synchronizer, TelemetryStorage telemetry,
                                        SdkEventsNotifier notifier) {
        SplitClientConfig config = SplitClientConfig.builder().setBlockUntilReadyTimeout(timeoutMs).build();
        return new SplitManagerImpl(Mockito.mock(SplitCacheConsumer.class), config, gates, telemetry, notifier,
                synchronizer);
    }

    private static final class ReadinessFixture implements AutoCloseable {
        private final LargeSegmentSynchronizer synchronizer;

        private ReadinessFixture() throws Exception {
            TokenSource tokens = Mockito.mock(TokenSource.class);
            Mockito.when(tokens.current()).thenReturn(new Grant("jwt", Long.MAX_VALUE, null));
            LargeSegmentHttpClient http = new LargeSegmentHttpClient(HttpClients.custom()
                    .disableAutomaticRetries().disableRedirectHandling().build(), tokens);
            synchronizer = new LargeSegmentSynchronizer(new InMemoryLargeSegmentStorage(1),
                    new LargeSegmentRfdClient(URI.create("http://127.0.0.1"), http),
                    new LargeSegmentContentClient(http), http, 1, 1, 10000, Executors.defaultThreadFactory());
        }

        @Override
        public void close() {
            synchronizer.shutdown();
        }
    }
}
