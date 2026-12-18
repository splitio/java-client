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
import org.junit.Assert;
import org.junit.Test;
import org.mockito.Mockito;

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
    public void unavailableStatesThrowTheirLabels() {
        assertUnavailableWithState(LargeSegmentConsumerStorage.State.NOT_READY, Labels.LS_NOT_READY);
        assertUnavailableWithState(LargeSegmentConsumerStorage.State.CORRUPT, Labels.LS_NOT_READY);
        assertUnavailableWithState(LargeSegmentConsumerStorage.State.CAPACITY_EXCEEDED, Labels.LS_CAPACITY_EXCEEDED);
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
        try {
            matcher.match(KEY, null, null, evaluationContext);
            Assert.fail("expected LargeSegmentNotReadyException");
        } catch (LargeSegmentNotReadyException expected) {
            Assert.assertEquals(SEGMENT, expected.getLargeSegmentName());
            Assert.assertEquals(label, expected.getLabel());
            Assert.assertEquals(0, expected.getStackTrace().length);
        }
    }

    private static EvaluationContext context(LargeSegmentConsumerStorage storage) {
        return new EvaluationContext(Mockito.mock(Evaluator.class), Mockito.mock(SegmentCacheConsumer.class),
                Mockito.mock(RuleBasedSegmentCacheConsumer.class), storage);
    }
}
