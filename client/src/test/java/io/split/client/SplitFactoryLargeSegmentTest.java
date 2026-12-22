package io.split.client;

import io.split.client.dtos.ProxyConfiguration;
import io.split.engine.evaluator.EvaluationContext;
import io.split.engine.evaluator.EvaluatorImp;
import io.split.engine.evaluator.Labels;
import io.split.engine.matchers.LargeSegmentMatcher;
import io.split.engine.matchers.LargeSegmentNotReadyException;
import io.split.service.CustomHttpModule;
import io.split.service.SplitHttpClient;
import io.split.storages.enums.OperationMode;
import io.split.storages.memory.InMemoryLargeSegmentStorage;
import org.apache.log4j.Logger;
import org.apache.log4j.SimpleLayout;
import org.apache.log4j.WriterAppender;
import org.junit.Assert;
import org.junit.Test;
import org.mockito.Mockito;
import pluggable.CustomStorageWrapper;

import java.io.FileInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.net.URL;

public class SplitFactoryLargeSegmentTest {
    private static final String API_KEY = "large-segments-test";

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

    private static void assertNoStorage(SplitFactoryImpl factory) throws Exception {
        try {
            EvaluationContext evaluationContext = evaluationContext(factory);
            Assert.assertNull(evaluationContext.getLargeSegmentStorage());
            Assert.assertNull(field(factory, "_largeSegmentTokenSource"));
            Assert.assertNull(field(factory, "_largeSegmentHttpClient"));
            Assert.assertNull(field(factory, "_largeSegmentRfdClient"));
            Assert.assertNull(field(factory, "_largeSegmentSynchronizer"));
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
