package io.split.engine.evaluator;

import io.split.client.dtos.ConditionType;
import io.split.client.dtos.FallbackTreatment;
import io.split.client.dtos.FallbackTreatmentCalculator;
import io.split.client.dtos.FallbackTreatmentCalculatorImp;
import io.split.client.dtos.FallbackTreatmentsConfiguration;
import io.split.client.dtos.MatcherCombiner;
import io.split.client.dtos.Partition;
import io.split.engine.experiments.ParsedCondition;
import io.split.engine.experiments.ParsedRuleBasedSegment;
import io.split.engine.experiments.ParsedSplit;
import io.split.engine.matchers.AllKeysMatcher;
import io.split.engine.matchers.AttributeMatcher;
import io.split.engine.matchers.CombiningMatcher;
import io.split.engine.matchers.LargeSegmentMatcher;
import io.split.engine.matchers.PrerequisitesMatcher;
import io.split.engine.matchers.RuleBasedSegmentMatcher;
import io.split.grammar.Treatments;
import io.split.storages.LargeSegmentConsumerStorage;
import io.split.storages.RuleBasedSegmentCacheConsumer;
import io.split.storages.SegmentCacheConsumer;
import io.split.storages.SplitCacheConsumer;
import org.apache.log4j.Logger;
import org.apache.log4j.SimpleLayout;
import org.apache.log4j.WriterAppender;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.mockito.Mockito;

import java.io.StringWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

public class LargeSegmentEvaluatorTest {
    private static final String KEY = "key";
    private static final String FLAG = "flag";
    private static final long CHANGE_NUMBER = 123;

    private SplitCacheConsumer _splitCache;
    private SegmentCacheConsumer _segmentCache;
    private RuleBasedSegmentCacheConsumer _ruleBasedSegmentCache;
    private LargeSegmentConsumerStorage _largeSegmentStorage;
    private FallbackTreatmentCalculator _fallbackTreatmentCalculator;

    @Before
    public void before() {
        _splitCache = Mockito.mock(SplitCacheConsumer.class);
        _segmentCache = Mockito.mock(SegmentCacheConsumer.class);
        _ruleBasedSegmentCache = Mockito.mock(RuleBasedSegmentCacheConsumer.class);
        _largeSegmentStorage = Mockito.mock(LargeSegmentConsumerStorage.class);
        Mockito.when(_largeSegmentStorage.contains("vip", KEY)).thenReturn(
                new LargeSegmentConsumerStorage.LookupResult(LargeSegmentConsumerStorage.State.NOT_READY, 1, false));
        _fallbackTreatmentCalculator = Mockito.mock(FallbackTreatmentCalculator.class);
    }

    /** Verifies evaluator-scoped warning deduplication remains bounded. */
    @Test
    public void largeSegmentWarningCacheIsBounded() {
        EvaluationContext context = new EvaluationContext(Mockito.mock(Evaluator.class), _segmentCache,
                _ruleBasedSegmentCache, _largeSegmentStorage);
        for (int i = 0; i < 1001; i++) {
            Assert.assertTrue(context.markLargeSegmentWarning("capacity-" + i, "label"));
        }
        Assert.assertTrue(context.largeSegmentWarningCount() <= 1000);
    }

    @Test
    public void unavailableStatesReturnControlWithTheirLabelsAndChangeNumber() {
        assertUnavailable(LargeSegmentConsumerStorage.State.NOT_READY, Labels.LS_NOT_READY);
        assertUnavailable(LargeSegmentConsumerStorage.State.CORRUPT, Labels.LS_CORRUPT);
        assertUnavailable(LargeSegmentConsumerStorage.State.CAPACITY_EXCEEDED, Labels.LS_CAPACITY_EXCEEDED);
        Mockito.verifyZeroInteractions(_fallbackTreatmentCalculator);
    }

    @Test
    public void missingEngineBypassesFallbackAndDoesNotLogAnError() {
        FallbackTreatmentCalculatorImp fallback = new FallbackTreatmentCalculatorImp(
                new FallbackTreatmentsConfiguration(new FallbackTreatment(Treatments.ON)));
        Evaluator evaluator = new EvaluatorImp(_splitCache, _segmentCache, _ruleBasedSegmentCache, fallback);
        Mockito.when(_splitCache.get(FLAG)).thenReturn(split(false, CombiningMatcher.of(new LargeSegmentMatcher("vip"))));
        StringWriter output = new StringWriter();
        WriterAppender appender = new WriterAppender(new SimpleLayout(), output);
        Logger logger = Logger.getLogger(EvaluatorImp.class);
        logger.addAppender(appender);
        EvaluatorImp.TreatmentLabelAndChangeNumber result;
        try {
            result = evaluator.evaluateFeature(KEY, null, FLAG, null);
        } finally {
            logger.removeAppender(appender);
            appender.close();
        }

        Assert.assertEquals(Treatments.CONTROL, result.treatment);
        Assert.assertEquals(Labels.LS_ENGINE_MISSING, result.label);
        Assert.assertEquals(Long.valueOf(CHANGE_NUMBER), result.changeNumber);
        Assert.assertFalse(output.toString().contains("Evaluator Exception"));
    }

    @Test
    public void firstLargeSegmentConditionSkipsLaterConditions() {
        CombiningMatcher later = Mockito.mock(CombiningMatcher.class);
        Mockito.when(_splitCache.get(FLAG)).thenReturn(split(false, CombiningMatcher.of(new LargeSegmentMatcher("vip")), later));
        Evaluator evaluator = evaluator(_largeSegmentStorage);

        EvaluatorImp.TreatmentLabelAndChangeNumber result = evaluator.evaluateFeature(KEY, null, FLAG, null);

        Assert.assertEquals(Treatments.CONTROL, result.treatment);
        Assert.assertEquals(Labels.LS_NOT_READY, result.label);
        Mockito.verifyZeroInteractions(later);
    }

    @Test
    public void negatedLargeSegmentReturnsControl() {
        CombiningMatcher negated = new CombiningMatcher(MatcherCombiner.AND, Collections.singletonList(
                new AttributeMatcher(null, new LargeSegmentMatcher("vip"), true)));
        Mockito.when(_splitCache.get(FLAG)).thenReturn(split(false, negated));

        EvaluatorImp.TreatmentLabelAndChangeNumber result = evaluator(_largeSegmentStorage)
                .evaluateFeature(KEY, null, FLAG, null);

        Assert.assertEquals(Treatments.CONTROL, result.treatment);
        Assert.assertEquals(Labels.LS_NOT_READY, result.label);
    }

    @Test
    public void andGroupReturnsControl() {
        CombiningMatcher and = new CombiningMatcher(MatcherCombiner.AND, Arrays.asList(
                AttributeMatcher.vanilla(new LargeSegmentMatcher("vip")), AttributeMatcher.vanilla(new AllKeysMatcher())));
        Mockito.when(_splitCache.get(FLAG)).thenReturn(split(false, and));

        EvaluatorImp.TreatmentLabelAndChangeNumber result = evaluator(_largeSegmentStorage)
                .evaluateFeature(KEY, null, FLAG, null);

        Assert.assertEquals(Treatments.CONTROL, result.treatment);
        Assert.assertEquals(Labels.LS_NOT_READY, result.label);
    }

    @Test
    public void ruleBasedSegmentReturnsControl() {
        ParsedCondition largeSegmentCondition = condition(CombiningMatcher.of(new LargeSegmentMatcher("vip")));
        ParsedRuleBasedSegment ruleBasedSegment = new ParsedRuleBasedSegment("rules",
                Collections.singletonList(largeSegmentCondition), "user", CHANGE_NUMBER,
                Collections.emptyList(), Collections.emptyList());
        Mockito.when(_ruleBasedSegmentCache.get("rules")).thenReturn(ruleBasedSegment);
        Mockito.when(_splitCache.get(FLAG)).thenReturn(split(false,
                CombiningMatcher.of(new RuleBasedSegmentMatcher("rules"))));

        EvaluatorImp.TreatmentLabelAndChangeNumber result = evaluator(_largeSegmentStorage)
                .evaluateFeature(KEY, null, FLAG, null);

        Assert.assertEquals(Treatments.CONTROL, result.treatment);
        Assert.assertEquals(Labels.LS_NOT_READY, result.label);
        Assert.assertEquals(Long.valueOf(CHANGE_NUMBER), result.changeNumber);
    }

    @Test
    public void emptyFallsThroughAndValidMembershipSelectsCondition() {
        Mockito.when(_largeSegmentStorage.contains("vip", KEY)).thenReturn(
                new LargeSegmentConsumerStorage.LookupResult(LargeSegmentConsumerStorage.State.EMPTY, 1, false));
        Mockito.when(_splitCache.get(FLAG)).thenReturn(split(false, CombiningMatcher.of(new LargeSegmentMatcher("vip"))));
        Evaluator evaluator = evaluator(_largeSegmentStorage);

        EvaluatorImp.TreatmentLabelAndChangeNumber result = evaluator.evaluateFeature(KEY, null, FLAG, null);
        Assert.assertEquals(Treatments.OFF, result.treatment);
        Assert.assertEquals(Labels.DEFAULT_RULE, result.label);

        Mockito.when(_largeSegmentStorage.contains("vip", KEY)).thenReturn(
                new LargeSegmentConsumerStorage.LookupResult(LargeSegmentConsumerStorage.State.VALID, 2, true));
        result = evaluator.evaluateFeature(KEY, null, FLAG, null);
        Assert.assertEquals(Treatments.ON, result.treatment);
        Assert.assertEquals("large segment rule", result.label);
    }

    @Test
    public void largeSegmentResultUsesImpressionsDisabledForTracking() {
        Evaluator evaluator = evaluator(_largeSegmentStorage);
        Mockito.when(_splitCache.get(FLAG)).thenReturn(split(false, CombiningMatcher.of(new LargeSegmentMatcher("vip"))));
        Assert.assertFalse(evaluator.evaluateFeature(KEY, null, FLAG, null).track);

        Mockito.when(_splitCache.get(FLAG)).thenReturn(split(true, CombiningMatcher.of(new LargeSegmentMatcher("vip"))));
        Assert.assertTrue(evaluator.evaluateFeature(KEY, null, FLAG, null).track);
    }

    private void assertUnavailable(LargeSegmentConsumerStorage.State state, String expectedLabel) {
        Mockito.when(_largeSegmentStorage.contains("vip", KEY)).thenReturn(
                new LargeSegmentConsumerStorage.LookupResult(state, 1, false));
        Mockito.when(_splitCache.get(FLAG)).thenReturn(split(false, CombiningMatcher.of(new LargeSegmentMatcher("vip"))));

        EvaluatorImp.TreatmentLabelAndChangeNumber result = evaluator(_largeSegmentStorage)
                .evaluateFeature(KEY, null, FLAG, null);

        Assert.assertEquals(Treatments.CONTROL, result.treatment);
        Assert.assertEquals(expectedLabel, result.label);
        Assert.assertEquals(Long.valueOf(CHANGE_NUMBER), result.changeNumber);
    }

    private Evaluator evaluator(LargeSegmentConsumerStorage storage) {
        return new EvaluatorImp(_splitCache, _segmentCache, _ruleBasedSegmentCache, _fallbackTreatmentCalculator, storage);
    }

    private static ParsedSplit split(boolean impressionsDisabled, CombiningMatcher... matchers) {
        List<ParsedCondition> conditions = new ArrayList<>();
        for (CombiningMatcher matcher : matchers) {
            conditions.add(condition(matcher));
        }
        return ParsedSplit.createParsedSplitForTests(FLAG, 0, false, Treatments.OFF, conditions, "user", CHANGE_NUMBER,
                2, new HashSet<>(), impressionsDisabled, new PrerequisitesMatcher(null));
    }

    private static ParsedCondition condition(CombiningMatcher matcher) {
        Partition partition = new Partition();
        partition.treatment = Treatments.ON;
        partition.size = 100;
        return new ParsedCondition(ConditionType.ROLLOUT, matcher, Collections.singletonList(partition),
                "large segment rule");
    }
}
