package io.split.engine.matchers;

import io.split.client.dtos.Prerequisites;
import io.split.client.utils.Json;
import io.split.engine.evaluator.EvaluationContext;
import io.split.engine.evaluator.Evaluator;
import io.split.engine.evaluator.EvaluatorImp;
import io.split.engine.evaluator.Labels;
import io.split.grammar.Treatments;
import io.split.storages.LargeSegmentConsumerStorage;
import io.split.storages.RuleBasedSegmentCacheConsumer;
import io.split.storages.SegmentCacheConsumer;
import org.apache.log4j.Logger;
import org.apache.log4j.SimpleLayout;
import org.apache.log4j.WriterAppender;
import org.junit.Assert;
import org.junit.Test;
import org.mockito.Mockito;

import java.io.StringWriter;
import java.util.Arrays;
import java.util.Collections;

public class LargeSegmentMatcherTest {
    private static final String SEGMENT = "vip";
    private static final String KEY = "key";

    @Test
    public void missingEngineThrowsStacklessExceptionWithLabel() {
        LargeSegmentMatcher matcher = new LargeSegmentMatcher(SEGMENT);

        assertUnavailable(matcher, null, Labels.LS_ENGINE_MISSING);
        assertUnavailable(matcher, context(null), Labels.LS_ENGINE_MISSING);
    }

    @Test
    public void unavailableWarningsAreDeduplicatedPerSegmentAndLabel() {
        String segment = "warn-segment";
        LargeSegmentMatcher matcher = new LargeSegmentMatcher(segment);
        LargeSegmentConsumerStorage storage = Mockito.mock(LargeSegmentConsumerStorage.class);
        Mockito.when(storage.contains(segment, KEY)).thenReturn(
                new LargeSegmentConsumerStorage.LookupResult(LargeSegmentConsumerStorage.State.NOT_READY, 1, false));
        Logger logger = Logger.getLogger(LargeSegmentMatcher.class);
        StringWriter output = new StringWriter();
        WriterAppender appender = new WriterAppender(new SimpleLayout(), output);
        logger.addAppender(appender);
        try {
            assertUnavailable(matcher, null, Labels.LS_ENGINE_MISSING, segment);
            assertUnavailable(matcher, null, Labels.LS_ENGINE_MISSING, segment);
            EvaluationContext context = context(storage);
            assertUnavailable(matcher, context, Labels.LS_NOT_READY, segment);
            assertUnavailable(matcher, context, Labels.LS_NOT_READY, segment);
        } finally {
            logger.removeAppender(appender);
            appender.close();
        }

        String log = output.toString();
        Assert.assertEquals(1, count(log, Labels.LS_ENGINE_MISSING));
        Assert.assertEquals(1, count(log, Labels.LS_NOT_READY));
        Assert.assertEquals(2, count(log, segment));
        Assert.assertFalse(log.contains(KEY));
        Assert.assertFalse(log.contains("LargeSegmentNotReadyException"));
    }

    @Test
    public void unavailableStatesThrowTheirLabels() {
        assertUnavailableWithState(LargeSegmentConsumerStorage.State.NOT_READY, Labels.LS_NOT_READY);
        assertUnavailableWithState(LargeSegmentConsumerStorage.State.CORRUPT, Labels.LS_CORRUPT);
        assertUnavailableWithState(LargeSegmentConsumerStorage.State.CAPACITY_EXCEEDED, Labels.LS_CAPACITY_EXCEEDED);
    }

    /** Verifies corrupt evaluation triggers the resync callback. */
    @Test
    public void corruptStateTriggersFullResyncCallback() {
        LargeSegmentConsumerStorage storage = Mockito.mock(LargeSegmentConsumerStorage.class);
        Mockito.when(storage.contains(SEGMENT, KEY)).thenReturn(
                new LargeSegmentConsumerStorage.LookupResult(LargeSegmentConsumerStorage.State.CORRUPT, 1, false));
        String[] triggered = new String[1];
        EvaluationContext context = new EvaluationContext(Mockito.mock(Evaluator.class),
                Mockito.mock(SegmentCacheConsumer.class), Mockito.mock(RuleBasedSegmentCacheConsumer.class),
                storage, name -> triggered[0] = name);

        assertUnavailable(new LargeSegmentMatcher(SEGMENT), context, Labels.LS_CORRUPT);
        Assert.assertEquals(SEGMENT, triggered[0]);
    }

    /** Verifies handler failures preserve the corrupt label. */
    @Test
    public void corruptHandlerFailureStillReturnsCorruptLabel() {
        LargeSegmentConsumerStorage storage = Mockito.mock(LargeSegmentConsumerStorage.class);
        Mockito.when(storage.contains(SEGMENT, KEY)).thenReturn(
                new LargeSegmentConsumerStorage.LookupResult(LargeSegmentConsumerStorage.State.CORRUPT, 1, false));
        EvaluationContext context = new EvaluationContext(Mockito.mock(Evaluator.class),
                Mockito.mock(SegmentCacheConsumer.class), Mockito.mock(RuleBasedSegmentCacheConsumer.class),
                storage, name -> {
                    throw new RuntimeException("handler failure");
                });

        assertUnavailable(new LargeSegmentMatcher(SEGMENT), context, Labels.LS_CORRUPT);
    }

    /** Verifies handler Errors preserve the corrupt label. */
    @Test
    public void corruptHandlerErrorStillReturnsCorruptLabel() {
        LargeSegmentConsumerStorage storage = Mockito.mock(LargeSegmentConsumerStorage.class);
        Mockito.when(storage.contains(SEGMENT, KEY)).thenReturn(
                new LargeSegmentConsumerStorage.LookupResult(LargeSegmentConsumerStorage.State.CORRUPT, 1, false));
        EvaluationContext context = new EvaluationContext(Mockito.mock(Evaluator.class),
                Mockito.mock(SegmentCacheConsumer.class), Mockito.mock(RuleBasedSegmentCacheConsumer.class),
                storage, name -> {
                    throw new Error("handler error");
                });

        assertUnavailable(new LargeSegmentMatcher(SEGMENT), context, Labels.LS_CORRUPT);
    }

    /** Verifies corruption-handler warnings are deduplicated. */
    @Test
    public void corruptHandlerFailureWarningIsDeduplicated() {
        String segment = "flood-segment";
        LargeSegmentConsumerStorage storage = Mockito.mock(LargeSegmentConsumerStorage.class);
        Mockito.when(storage.contains(segment, KEY)).thenReturn(
                new LargeSegmentConsumerStorage.LookupResult(LargeSegmentConsumerStorage.State.CORRUPT, 1, false));
        EvaluationContext context = new EvaluationContext(Mockito.mock(Evaluator.class),
                Mockito.mock(SegmentCacheConsumer.class), Mockito.mock(RuleBasedSegmentCacheConsumer.class),
                storage, name -> {
                    throw new RuntimeException("handler failure");
                });
        Logger logger = Logger.getLogger(LargeSegmentMatcher.class);
        StringWriter output = new StringWriter();
        WriterAppender appender = new WriterAppender(new SimpleLayout(), output);
        logger.addAppender(appender);
        try {
            assertUnavailable(new LargeSegmentMatcher(segment), context, Labels.LS_CORRUPT, segment);
            assertUnavailable(new LargeSegmentMatcher(segment), context, Labels.LS_CORRUPT, segment);
        } finally {
            logger.removeAppender(appender);
            appender.close();
        }
        Assert.assertEquals(1, count(output.toString(), "corruption handler failed"));
    }

    @Test
    public void unavailableStateTakesPrecedenceOverInvalidKey() {
        LargeSegmentConsumerStorage storage = Mockito.mock(LargeSegmentConsumerStorage.class);
        Mockito.when(storage.contains(SEGMENT, null)).thenReturn(
                new LargeSegmentConsumerStorage.LookupResult(LargeSegmentConsumerStorage.State.CAPACITY_EXCEEDED, 1, false));
        try {
            new LargeSegmentMatcher(SEGMENT).match(null, null, null, context(storage));
            Assert.fail("expected LargeSegmentNotReadyException");
        } catch (LargeSegmentNotReadyException expected) {
            Assert.assertEquals(Labels.LS_CAPACITY_EXCEEDED, expected.getLabel());
        }
    }

    @Test
    public void emptyAndValidStatesReturnMembership() {
        LargeSegmentMatcher matcher = new LargeSegmentMatcher(SEGMENT);
        LargeSegmentConsumerStorage storage = Mockito.mock(LargeSegmentConsumerStorage.class);
        EvaluationContext evaluationContext = context(storage);

        Mockito.when(storage.contains(SEGMENT, KEY)).thenReturn(
                new LargeSegmentConsumerStorage.LookupResult(LargeSegmentConsumerStorage.State.EMPTY, 1, true));
        Assert.assertFalse(matcher.match(KEY, null, null, evaluationContext));

        Mockito.when(storage.contains(SEGMENT, KEY)).thenReturn(
                new LargeSegmentConsumerStorage.LookupResult(LargeSegmentConsumerStorage.State.VALID, 2, true));
        Assert.assertTrue(matcher.match(KEY, null, null, evaluationContext));

        Mockito.when(storage.contains(SEGMENT, KEY)).thenReturn(
                new LargeSegmentConsumerStorage.LookupResult(LargeSegmentConsumerStorage.State.VALID, 3, false));
        Assert.assertFalse(matcher.match(KEY, null, null, evaluationContext));
    }

    @Test
    public void negationAndAndGroupsPropagateUnavailableState() {
        LargeSegmentMatcher matcher = new LargeSegmentMatcher(SEGMENT);
        AttributeMatcher.NegatableMatcher negated = new AttributeMatcher.NegatableMatcher(matcher, true);
        assertUnavailable(negated, null, Labels.LS_ENGINE_MISSING);

        CombiningMatcher and = new CombiningMatcher(io.split.client.dtos.MatcherCombiner.AND,
                Arrays.asList(new AttributeMatcher(null, matcher, false), AttributeMatcher.vanilla(new AllKeysMatcher())));
        try {
            and.match(KEY, null, null, null);
            Assert.fail("expected LargeSegmentNotReadyException");
        } catch (LargeSegmentNotReadyException expected) {
            Assert.assertEquals(Labels.LS_ENGINE_MISSING, expected.getLabel());
        }
    }

    @Test
    public void dependencyAndPrerequisitesKeepTreatmentOnlyBehaviorUntilQ10() {
        Evaluator evaluator = Mockito.mock(Evaluator.class);
        EvaluationContext evaluationContext = new EvaluationContext(evaluator, Mockito.mock(SegmentCacheConsumer.class),
                Mockito.mock(RuleBasedSegmentCacheConsumer.class));
        Mockito.when(evaluator.evaluateFeature(KEY, null, "dependent", null)).thenReturn(
                new EvaluatorImp.TreatmentLabelAndChangeNumber(Treatments.CONTROL, Labels.LS_NOT_READY, 123L));

        Assert.assertTrue(new DependencyMatcher("dependent", Collections.singletonList(Treatments.CONTROL))
                .match(KEY, null, null, evaluationContext));
        Assert.assertFalse(new DependencyMatcher("dependent", Collections.singletonList(Treatments.ON))
                .match(KEY, null, null, evaluationContext));

        Prerequisites controlPrerequisite = Json.fromJson("{\"n\":\"dependent\",\"ts\":[\"control\"]}", Prerequisites.class);
        Assert.assertTrue(new PrerequisitesMatcher(Collections.singletonList(controlPrerequisite))
                .match(KEY, null, null, evaluationContext));
        Prerequisites onPrerequisite = Json.fromJson("{\"n\":\"dependent\",\"ts\":[\"on\"]}", Prerequisites.class);
        Assert.assertFalse(new PrerequisitesMatcher(Collections.singletonList(onPrerequisite))
                .match(KEY, null, null, evaluationContext));
    }

    private static void assertUnavailableWithState(LargeSegmentConsumerStorage.State state, String label) {
        LargeSegmentConsumerStorage storage = Mockito.mock(LargeSegmentConsumerStorage.class);
        Mockito.when(storage.contains(SEGMENT, KEY)).thenReturn(new LargeSegmentConsumerStorage.LookupResult(state, 1, false));
        assertUnavailable(new LargeSegmentMatcher(SEGMENT), context(storage), label);
    }

    private static void assertUnavailable(Matcher matcher, EvaluationContext evaluationContext, String label) {
        assertUnavailable(matcher, evaluationContext, label, SEGMENT);
    }

    private static void assertUnavailable(Matcher matcher, EvaluationContext evaluationContext, String label, String segment) {
        try {
            matcher.match(KEY, null, null, evaluationContext);
            Assert.fail("expected LargeSegmentNotReadyException");
        } catch (LargeSegmentNotReadyException expected) {
            Assert.assertEquals(segment, expected.getLargeSegmentName());
            Assert.assertEquals(label, expected.getLabel());
            Assert.assertEquals(0, expected.getStackTrace().length);
        }
    }

    private static int count(String value, String token) {
        int count = 0;
        int offset = 0;
        while ((offset = value.indexOf(token, offset)) >= 0) {
            count++;
            offset += token.length();
        }
        return count;
    }

    private static EvaluationContext context(LargeSegmentConsumerStorage storage) {
        return new EvaluationContext(Mockito.mock(Evaluator.class), Mockito.mock(SegmentCacheConsumer.class),
                Mockito.mock(RuleBasedSegmentCacheConsumer.class), storage);
    }
}
