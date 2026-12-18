package io.split.client;

import io.split.engine.evaluator.EvaluationContext;
import io.split.engine.evaluator.EvaluatorImp;
import io.split.engine.evaluator.Labels;
import io.split.engine.matchers.LargeSegmentMatcher;
import io.split.engine.matchers.LargeSegmentNotReadyException;
import io.split.storages.enums.OperationMode;
import io.split.storages.memory.InMemoryLargeSegmentStorage;
import org.junit.Assert;
import org.junit.Test;
import org.mockito.Mockito;
import pluggable.CustomStorageWrapper;

import java.lang.reflect.Field;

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

    private static EvaluationContext evaluationContext(SplitFactoryImpl factory) throws Exception {
        Field evaluatorField = SplitFactoryImpl.class.getDeclaredField("_evaluator");
        evaluatorField.setAccessible(true);
        EvaluatorImp evaluator = (EvaluatorImp) evaluatorField.get(factory);
        Field contextField = EvaluatorImp.class.getDeclaredField("_evaluationContext");
        contextField.setAccessible(true);
        return (EvaluationContext) contextField.get(evaluator);
    }
}
