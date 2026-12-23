package io.split.client;

import io.split.client.dtos.ProxyConfiguration;
import io.split.engine.evaluator.EvaluationContext;
import io.split.engine.evaluator.EvaluatorImp;
import io.split.engine.evaluator.Labels;
import io.split.engine.matchers.LargeSegmentMatcher;
import io.split.engine.matchers.LargeSegmentNotReadyException;
import io.split.service.CustomHttpModule;
import io.split.service.SplitHttpClient;
import io.split.storages.RuleBasedSegmentCacheConsumer;
import io.split.storages.SplitCacheProducer;
import io.split.storages.enums.OperationMode;
import io.split.storages.memory.InMemoryLargeSegmentStorage;
import org.apache.log4j.Logger;
import org.apache.log4j.SimpleLayout;
import org.apache.log4j.WriterAppender;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.Mockito;
import pluggable.CustomStorageWrapper;

import java.io.FileInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

public class SplitFactoryLargeSegmentTest {
    private static final String API_KEY = "large-segments-test";

    /** Temporary storage roots used by the factory lifecycle tests. */
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    /** Verifies lazy storage acquisition and lock release on factory destruction. */
    @Test
    public void storagePathLockIsReleasedOnDestroy() throws Exception {
        Path root = folder.getRoot().toPath().resolve("factory-storage");
        SplitClientConfig config = SplitClientConfig.builder()
                .streamingEnabled(false)
                .largeSegments(LargeSegmentsConfig.builder().storagePath(root.toString()).build())
                .build();
        SplitFactoryImpl factory = new SplitFactoryImpl(API_KEY, config);
        try {
            LocalLargeSegmentStorageRoot owned = factory.largeSegmentStorageRoot();
            Assert.assertNotNull(owned);
            Assert.assertTrue(owned.isEnabled());
            Assert.assertFalse(LocalLargeSegmentStorageRoot.open(root).isEnabled());
        } finally {
            factory.destroy();
        }
        LocalLargeSegmentStorageRoot reopened = LocalLargeSegmentStorageRoot.open(root);
        Assert.assertTrue(reopened.isEnabled());
        reopened.close();
    }

    /** Verifies a foreign storage path is disabled without modifying its content. */
    @Test
    public void foreignStoragePathIsDisabled() throws Exception {
        Path root = folder.getRoot().toPath().resolve("factory-foreign");
        Files.createDirectories(root);
        Files.write(root.resolve("unrelated.txt"), "keep".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        SplitClientConfig config = SplitClientConfig.builder()
                .streamingEnabled(false)
                .largeSegments(LargeSegmentsConfig.builder().storagePath(root.toString()).build())
                .build();
        SplitFactoryImpl factory = new SplitFactoryImpl(API_KEY, config);
        try {
            LocalLargeSegmentStorageRoot storage = factory.largeSegmentStorageRoot();
            Assert.assertNotNull(storage);
            Assert.assertFalse(storage.isEnabled());
            Assert.assertEquals("keep", new String(Files.readAllBytes(root.resolve("unrelated.txt")),
                    java.nio.charset.StandardCharsets.UTF_8));
        } finally {
            factory.destroy();
        }
    }

    /** Verifies destroying a factory before lazy acquisition leaves the path untouched. */
    @Test
    public void destroyBeforeStorageAcquisitionPreventsIo() throws Exception {
        Path root = folder.getRoot().toPath().resolve("destroy-before-acquire");
        SplitClientConfig config = SplitClientConfig.builder()
                .streamingEnabled(false)
                .largeSegments(LargeSegmentsConfig.builder().storagePath(root.toString()).build())
                .build();
        SplitFactoryImpl factory = new SplitFactoryImpl(API_KEY, config);
        factory.destroy();
        Assert.assertNull(factory.largeSegmentStorageRoot());
        Assert.assertFalse(Files.exists(root));
    }

    /** Verifies an invalid path is rejected as a configuration error. */
    @Test
    public void invalidStoragePathFailsConfig() {
        for (String path : new String[]{"\0", "", " "}) {
            try {
                LargeSegmentsConfig.builder().storagePath(path).build();
                Assert.fail("Expected an invalid storage path to fail configuration");
            } catch (IllegalArgumentException expected) {
                Assert.assertNotNull(expected.getMessage());
            }
        }
    }

    /** Verifies SQLite storage defers root creation until first use and releases it on destroy. */
    @Test
    public void sqliteEngineCreatesStorage() throws Exception {
        Path root = folder.getRoot().toPath().resolve("sqlite-factory");
        SplitClientConfig config = SplitClientConfig.builder()
                .streamingEnabled(false)
                .largeSegments(LargeSegmentsConfig.builder()
                        .engine(LargeSegmentsConfig.ENGINE_SQLITE)
                        .storagePath(root.toString())
                        .build())
                .build();
        Assert.assertNull(SqliteEngineAvailability.unavailableLabel());
        SplitFactoryImpl factory = new SplitFactoryImpl(API_KEY, config);
        try {
            Assert.assertNull(field(factory, "_largeSegmentStorageRoot"));
            Assert.assertTrue(evaluationContext(factory).getLargeSegmentStorage() instanceof SqliteLargeSegmentStorage);
            Assert.assertNotNull(field(factory, "_largeSegmentTokenSource"));
            Assert.assertNotNull(field(factory, "_largeSegmentHttpClient"));
            Assert.assertNotNull(field(factory, "_largeSegmentRfdClient"));
            Assert.assertNotNull(field(factory, "_largeSegmentSynchronizer"));
            Assert.assertTrue(factory.largeSegmentStorageRoot().isEnabled());
            Assert.assertNotNull(field(factory, "_largeSegmentStorageRoot"));
        } finally {
            factory.destroy();
        }
        LocalLargeSegmentStorageRoot reopened = LocalLargeSegmentStorageRoot.open(root);
        Assert.assertTrue(reopened.isEnabled());
        reopened.close();
    }

    /** Verifies lazy discovery of a foreign SQLite root preserves its contents. */
    @Test
    public void sqliteDisabledRootIsLazyAndPreservesContent() throws Exception {
        Path root = folder.getRoot().toPath().resolve("sqlite-foreign");
        Files.createDirectories(root);
        Files.write(root.resolve("unrelated.txt"), "keep".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        SplitClientConfig config = SplitClientConfig.builder()
                .streamingEnabled(false)
                .largeSegments(LargeSegmentsConfig.builder()
                        .engine(LargeSegmentsConfig.ENGINE_SQLITE)
                        .storagePath(root.toString())
                        .build())
                .build();
        SplitFactoryImpl factory = new SplitFactoryImpl(API_KEY, config);
        try {
            Assert.assertNull(field(factory, "_largeSegmentStorageRoot"));
            Assert.assertTrue(evaluationContext(factory).getLargeSegmentStorage() instanceof SqliteLargeSegmentStorage);
            Assert.assertNotNull(field(factory, "_largeSegmentTokenSource"));
            Assert.assertNotNull(field(factory, "_largeSegmentHttpClient"));
            Assert.assertNotNull(field(factory, "_largeSegmentRfdClient"));
            Assert.assertNotNull(field(factory, "_largeSegmentSynchronizer"));
            LocalLargeSegmentStorageRoot storageRoot = factory.largeSegmentStorageRoot();
            Assert.assertNotNull(storageRoot);
            Assert.assertFalse(storageRoot.isEnabled());
            EvaluationContext evaluationContext = evaluationContext(factory);
            try {
                new LargeSegmentMatcher("vip").match("key", null, null, evaluationContext);
                Assert.fail("expected LargeSegmentNotReadyException");
            } catch (LargeSegmentNotReadyException expected) {
                Assert.assertEquals(Labels.LS_ENGINE_MISSING, expected.getLabel());
            }
        } finally {
            factory.destroy();
        }
        Assert.assertTrue(Files.exists(root.resolve("unrelated.txt")));
    }

    @Test
    public void memoryEngineCreatesStorage() throws Exception {
        SplitClientConfig config = SplitClientConfig.builder()
                .largeSegments(LargeSegmentsConfig.builder().engine(LargeSegmentsConfig.ENGINE_MEMORY).build())
                .build();
        SplitFactoryImpl factory = new SplitFactoryImpl(API_KEY, config);
        try {
            Assert.assertTrue(evaluationContext(factory).getLargeSegmentStorage() instanceof InMemoryLargeSegmentStorage);
            Assert.assertNotNull(field(factory, "_largeSegmentTokenSource"));
            Assert.assertNotNull(field(factory, "_largeSegmentHttpClient"));
            Assert.assertNotNull(field(factory, "_largeSegmentRfdClient"));
            Assert.assertNotNull(field(factory, "_largeSegmentSynchronizer"));
        } finally {
            factory.destroy();
        }
    }

    @Test
    public void memoryEngineSharesMtlsContextWithMainClient() throws Exception {
        Logger logger = Logger.getLogger(SplitFactoryImpl.class);
        StringWriter output = new StringWriter();
        WriterAppender appender = new WriterAppender(new SimpleLayout(), output);
        logger.addAppender(appender);
        SplitFactoryImpl factory = null;
        try {
            SplitClientConfig config = SplitClientConfig.builder()
                    .largeSegments(LargeSegmentsConfig.builder().engine(LargeSegmentsConfig.ENGINE_MEMORY).build())
                    .proxyConfiguration(ProxyConfiguration.builder()
                            .url(new URL("http://proxy-name:6060"))
                            .mtls(new FileInputStream("src/test/resources/keyStore.p12"), "split")
                            .build())
                    .build();
            factory = new SplitFactoryImpl(API_KEY, config);
            Assert.assertNotNull(field(factory, "_splitHttpClient"));
            Assert.assertNotNull(field(factory, "_largeSegmentHttpClient"));
            Assert.assertFalse(output.toString().contains("Ignoring p12 mTLS config"));
        } finally {
            if (factory != null) {
                factory.destroy();
            }
            logger.removeAppender(appender);
            appender.close();
        }
    }

    @Test
    public void alternativeHttpModuleStillBuildsMtlsContextForSse() throws Exception {
        CountingInputStream keyStore = new CountingInputStream(
                new FileInputStream("src/test/resources/keyStore.p12"));
        CustomHttpModule module = Mockito.mock(CustomHttpModule.class);
        Mockito.when(module.createClient(Mockito.anyString(), Mockito.any(), Mockito.any()))
                .thenReturn(Mockito.mock(SplitHttpClient.class));
        SplitClientConfig config = SplitClientConfig.builder()
                .streamingEnabled(false)
                .alternativeHTTPModule(module)
                .proxyConfiguration(ProxyConfiguration.builder()
                        .url(new URL("http://proxy-name:6060"))
                        .mtls(keyStore, "split")
                        .build())
                .build();
        SplitFactoryImpl factory = new SplitFactoryImpl(API_KEY, config);
        try {
            Assert.assertTrue(keyStore._bytesRead > 0);
        } finally {
            factory.destroy();
        }
    }

    @Test
    public void disabledAndUnsetEnginesDoNotCreateStorage() throws Exception {
        SplitClientConfig disabled = SplitClientConfig.builder()
                .largeSegments(LargeSegmentsConfig.builder().enabled(false).engine(LargeSegmentsConfig.ENGINE_MEMORY).build())
                .build();
        assertNoStorage(new SplitFactoryImpl(API_KEY, disabled));
        assertNoStorage(new SplitFactoryImpl(API_KEY, SplitClientConfig.builder().build()));
    }

    @Test
    public void consumerUsesEngineMissingEvenWithMemoryConfigured() throws Exception {
        CustomStorageWrapper customStorageWrapper = Mockito.mock(CustomStorageWrapper.class);
        SplitClientConfig config = SplitClientConfig.builder()
                .operationMode(OperationMode.CONSUMER)
                .customStorageWrapper(customStorageWrapper)
                .largeSegments(LargeSegmentsConfig.builder().engine(LargeSegmentsConfig.ENGINE_MEMORY).build())
                .build();
        assertNoStorage(new SplitFactoryImpl(API_KEY, config, customStorageWrapper));
    }

    @Test
    public void localhostUsesEngineMissingEvenWithMemoryConfigured() throws Exception {
        SplitClientConfig config = SplitClientConfig.builder()
                .splitFile("src/test/resources/split.yaml")
                .largeSegments(LargeSegmentsConfig.builder().engine(LargeSegmentsConfig.ENGINE_MEMORY).build())
                .build();
        assertNoStorage((SplitFactoryImpl) SplitFactoryBuilder.build("localhost", config));
    }

    /** Covers staleDefinitionCallbacksCannotOvertakeNewerReconciliation. */
    @Test
    public void staleDefinitionCallbacksCannotOvertakeNewerReconciliation() throws Exception {
        SplitCacheProducer splitCache = Mockito.mock(SplitCacheProducer.class);
        RuleBasedSegmentCacheConsumer ruleBasedSegmentCache = Mockito.mock(RuleBasedSegmentCacheConsumer.class);
        AtomicInteger collections = new AtomicInteger();
        AtomicInteger callbacks = new AtomicInteger();
        CountDownLatch olderCollected = new CountDownLatch(1);
        CountDownLatch releaseOlder = new CountDownLatch(1);
        CountDownLatch newerStarted = new CountDownLatch(1);
        List<Set<String>> reconciliations = new CopyOnWriteArrayList<>();
        Mockito.when(splitCache.getLargeSegments()).thenAnswer(invocation ->
                collections.incrementAndGet() == 1 ? Collections.emptySet() : Collections.singleton("new-segment"));
        Mockito.when(ruleBasedSegmentCache.getLargeSegments()).thenReturn(Collections.emptySet());
        Consumer<Set<String>> consumer = references -> {
            int callback = callbacks.incrementAndGet();
            reconciliations.add(new HashSet<>(references));
            if (callback == 1) {
                olderCollected.countDown();
                try {
                    if (!releaseOlder.await(2, TimeUnit.SECONDS)) {
                        throw new AssertionError("timed out waiting to release older callback");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            }
        };
        SplitFactoryImpl.LargeSegmentDefinitionReconciler reconciler =
                new SplitFactoryImpl.LargeSegmentDefinitionReconciler(consumer, splitCache, ruleBasedSegmentCache);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> older = executor.submit(reconciler);
            Assert.assertTrue(olderCollected.await(1, TimeUnit.SECONDS));
            Future<?> newer = executor.submit(() -> {
                newerStarted.countDown();
                reconciler.run();
            });
            Assert.assertTrue(newerStarted.await(1, TimeUnit.SECONDS));
            Thread.sleep(100);
            Assert.assertEquals(1, collections.get());
            Assert.assertEquals(1, callbacks.get());
            releaseOlder.countDown();
            older.get(1, TimeUnit.SECONDS);
            newer.get(1, TimeUnit.SECONDS);
            Assert.assertEquals(2, collections.get());
            Assert.assertEquals(2, callbacks.get());
            Assert.assertTrue(reconciliations.get(0).isEmpty());
            Assert.assertEquals(Collections.singleton("new-segment"), reconciliations.get(1));
        } finally {
            releaseOlder.countDown();
            executor.shutdownNow();
        }
    }

    private static void assertNoStorage(SplitFactoryImpl factory) throws Exception {
        try {
            EvaluationContext evaluationContext = evaluationContext(factory);
            Assert.assertNull(evaluationContext.getLargeSegmentStorage());
            Assert.assertNull(field(factory, "_largeSegmentTokenSource"));
            Assert.assertNull(field(factory, "_largeSegmentHttpClient"));
            Assert.assertNull(field(factory, "_largeSegmentRfdClient"));
            Assert.assertNull(field(factory, "_largeSegmentSynchronizer"));
            Assert.assertNull(field(factory, "_largeSegmentStorageRoot"));
            try {
                new LargeSegmentMatcher("vip").match("key", null, null, evaluationContext);
                Assert.fail("expected LargeSegmentNotReadyException");
            } catch (LargeSegmentNotReadyException expected) {
                Assert.assertEquals(Labels.LS_ENGINE_MISSING, expected.getLabel());
            }
        } finally {
            factory.destroy();
        }
    }

    private static final class CountingInputStream extends FilterInputStream {
        private long _bytesRead;

        private CountingInputStream(InputStream input) {
            super(input);
        }

        @Override
        public int read() throws IOException {
            int value = super.read();
            if (value >= 0) {
                _bytesRead++;
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int count = super.read(buffer, offset, length);
            if (count > 0) {
                _bytesRead += count;
            }
            return count;
        }
    }

    private static Object field(SplitFactoryImpl factory, String name) throws Exception {
        Field field = SplitFactoryImpl.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(factory);
    }

    private static EvaluationContext evaluationContext(SplitFactoryImpl factory) throws Exception {
        Field evaluatorField = SplitFactoryImpl.class.getDeclaredField("_evaluator");
        evaluatorField.setAccessible(true);
        EvaluatorImp evaluator = (EvaluatorImp) evaluatorField.get(factory);
        Field contextField = EvaluatorImp.class.getDeclaredField("_evaluationContext");
        contextField.setAccessible(true);
        return (EvaluationContext) contextField.get(evaluator);
    }
}
