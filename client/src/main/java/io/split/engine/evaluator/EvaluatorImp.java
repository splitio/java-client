package io.split.engine.evaluator;

import io.split.engine.matchers.LargeSegmentNotReadyException;
import io.split.client.dtos.ConditionType;
import io.split.client.dtos.FallbackTreatment;
import io.split.client.dtos.FallbackTreatmentCalculator;
import io.split.client.exceptions.ChangeNumberExceptionWrapper;
import io.split.engine.experiments.ParsedCondition;
import io.split.engine.experiments.ParsedSplit;
import io.split.engine.splitter.Splitter;
import io.split.grammar.Treatments;
import io.split.storages.LargeSegmentConsumerStorage;
import io.split.storages.RuleBasedSegmentCacheConsumer;
import io.split.storages.SegmentCacheConsumer;
import io.split.storages.SplitCacheConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static com.google.common.base.Preconditions.checkNotNull;

public class EvaluatorImp implements Evaluator {
    private static final Logger _log = LoggerFactory.getLogger(EvaluatorImp.class);

    private final SegmentCacheConsumer _segmentCacheConsumer;
    private final EvaluationContext _evaluationContext;
    private final SplitCacheConsumer _splitCacheConsumer;
    private final FallbackTreatmentCalculator _fallbackTreatmentCalculator;
    private final String _evaluatorException = "Evaluator Exception";

    public EvaluatorImp(SplitCacheConsumer splitCacheConsumer, SegmentCacheConsumer segmentCache,
                        RuleBasedSegmentCacheConsumer ruleBasedSegmentCacheConsumer,
                        FallbackTreatmentCalculator fallbackTreatmentCalculator) {
        this(splitCacheConsumer, segmentCache, ruleBasedSegmentCacheConsumer, fallbackTreatmentCalculator, null);
    }

    public EvaluatorImp(SplitCacheConsumer splitCacheConsumer, SegmentCacheConsumer segmentCache,
                        RuleBasedSegmentCacheConsumer ruleBasedSegmentCacheConsumer,
                        FallbackTreatmentCalculator fallbackTreatmentCalculator,
                        LargeSegmentConsumerStorage largeSegmentStorage) {
        this(splitCacheConsumer, segmentCache, ruleBasedSegmentCacheConsumer, fallbackTreatmentCalculator,
                largeSegmentStorage, null);
    }

    /** Creates an evaluator with large-segment storage and corrupt-segment recovery support. */
    public EvaluatorImp(SplitCacheConsumer splitCacheConsumer, SegmentCacheConsumer segmentCache,
                        RuleBasedSegmentCacheConsumer ruleBasedSegmentCacheConsumer,
                        FallbackTreatmentCalculator fallbackTreatmentCalculator,
                        LargeSegmentConsumerStorage largeSegmentStorage,
                        Consumer<String> largeSegmentCorruptionHandler) {
        _splitCacheConsumer = checkNotNull(splitCacheConsumer);
        _segmentCacheConsumer = checkNotNull(segmentCache);
        _evaluationContext = new EvaluationContext(this, _segmentCacheConsumer, ruleBasedSegmentCacheConsumer,
                largeSegmentStorage, largeSegmentCorruptionHandler);
        _fallbackTreatmentCalculator = fallbackTreatmentCalculator;
    }

    @Override
    public TreatmentLabelAndChangeNumber evaluateFeature(String matchingKey, String bucketingKey, String featureFlag, Map<String,
            Object> attributes) {
        ParsedSplit parsedSplit = _splitCacheConsumer.get(featureFlag);
        return evaluateParsedSplit(matchingKey, bucketingKey, attributes, parsedSplit, featureFlag);
    }

    @Override
    public Map<String, TreatmentLabelAndChangeNumber> evaluateFeatures(String matchingKey, String bucketingKey, List<String> featureFlags,
                                                                       Map<String, Object> attributes) {
        Map<String, TreatmentLabelAndChangeNumber> results = new HashMap<>();
        Map<String, ParsedSplit> parsedSplits = _splitCacheConsumer.fetchMany(featureFlags);
        if (parsedSplits == null) {
            return results;
        }
        featureFlags.forEach(s -> results.put(s, evaluateParsedSplit(matchingKey, bucketingKey, attributes, parsedSplits.get(s), s)));
        return results;
    }

    @Override
    public Map<String, EvaluatorImp.TreatmentLabelAndChangeNumber> evaluateFeaturesByFlagSets(String key, String bucketingKey,
                                                                                              List<String> flagSets, Map<String, Object> attributes) {
        List<String> flagSetsWithNames = getFeatureFlagNamesByFlagSets(flagSets);
        try {
            return evaluateFeatures(key, bucketingKey, flagSetsWithNames, attributes);
        } catch (Exception e) {
            _log.error(_evaluatorException, e);
            return createMapControl(flagSetsWithNames, io.split.engine.evaluator.Labels.EXCEPTION);
        }
    }

    private Map<String, EvaluatorImp.TreatmentLabelAndChangeNumber> createMapControl(List<String> featureFlags, String label) {
        Map<String, TreatmentLabelAndChangeNumber> result = new HashMap<>();
        featureFlags.forEach(s -> result.put(s, checkFallbackTreatment(s, label)));
        return result;
    }

    private EvaluatorImp.TreatmentLabelAndChangeNumber checkFallbackTreatment(String featureName, String label) {
        FallbackTreatment fallbackTreatment = _fallbackTreatmentCalculator.resolve(featureName, label);
        return new EvaluatorImp.TreatmentLabelAndChangeNumber(fallbackTreatment.getTreatment(),
                fallbackTreatment.getLabel(),
                null,
                getFallbackConfig(fallbackTreatment),
                false);
    }

    private List<String> getFeatureFlagNamesByFlagSets(List<String> flagSets) {
        HashSet<String> ffNamesToReturn = new HashSet<>();
        Map<String, HashSet<String>> namesByFlagSets = _splitCacheConsumer.getNamesByFlagSets(flagSets);
        for (String set: flagSets) {
            HashSet<String> flags = namesByFlagSets.get(set);
            if (flags == null || flags.isEmpty()) {
                _log.warn(String.format("You passed %s Flag Set that does not contain cached feature flag names, please double check " +
                        "what Flag Sets are in use in the Split user interface.", set));
                continue;
            }
            ffNamesToReturn.addAll(flags);
        }
        return new ArrayList<>(ffNamesToReturn);
    }

    /**
     * @param matchingKey  MUST NOT be null
     * @param bucketingKey
     * @param parsedSplit  MUST NOT be null
     * @param attributes   MUST NOT be null
     * @return
     * @throws ChangeNumberExceptionWrapper
     */
    private TreatmentLabelAndChangeNumber getTreatment(String matchingKey, String bucketingKey, ParsedSplit parsedSplit, Map<String,
            Object> attributes) throws ChangeNumberExceptionWrapper {
        try {
            String config = getConfig(parsedSplit, parsedSplit.defaultTreatment());
            if (parsedSplit.killed()) {
                return new TreatmentLabelAndChangeNumber(
                        parsedSplit.defaultTreatment(),
                        Labels.KILLED,
                        parsedSplit.changeNumber(),
                        config,
                        parsedSplit.impressionsDisabled());
            }

            String bk = getBucketingKey(bucketingKey, matchingKey);

            if (!parsedSplit.prerequisitesMatcher().match(matchingKey, bk, attributes, _evaluationContext)) {
                return new TreatmentLabelAndChangeNumber(
                        parsedSplit.defaultTreatment(),
                        Labels.PREREQUISITES_NOT_MET,
                        parsedSplit.changeNumber(),
                        config,
                        parsedSplit.impressionsDisabled());
            }

            /*
             * There are three parts to a single Feature flag: 1) Whitelists 2) Traffic Allocation
             * 3) Rollout. The flag inRollout is there to understand when we move into the Rollout
             * section. This is because we need to make sure that the Traffic Allocation
             * computation happens after the whitelist but before the rollout.
             */
            boolean inRollout = false;

            for (ParsedCondition parsedCondition : parsedSplit.parsedConditions()) {

                if (checkRollout(inRollout, parsedCondition)) {

                    if (parsedSplit.trafficAllocation() < 100) {
                        // if the traffic allocation is 100%, no need to do anything special.
                        int bucket = Splitter.getBucket(bk, parsedSplit.trafficAllocationSeed(), parsedSplit.algo());

                        if (bucket > parsedSplit.trafficAllocation()) {
                            // out of split
                            config = getConfig(parsedSplit, parsedSplit.defaultTreatment());
                            return new TreatmentLabelAndChangeNumber(parsedSplit.defaultTreatment(), Labels.NOT_IN_SPLIT,
                                    parsedSplit.changeNumber(), config, parsedSplit.impressionsDisabled());
                        }

                    }
                    inRollout = true;
                }

                if (parsedCondition.matcher().match(matchingKey, bucketingKey, attributes, _evaluationContext)) {
                    String treatment = Splitter.getTreatment(bk, parsedSplit.seed(), parsedCondition.partitions(), parsedSplit.algo());
                    config = getConfig(parsedSplit, treatment);
                    return new TreatmentLabelAndChangeNumber(
                            treatment,
                            parsedCondition.label(),
                            parsedSplit.changeNumber(),
                            config,
                            parsedSplit.impressionsDisabled());
                }
            }

            config = getConfig(parsedSplit, parsedSplit.defaultTreatment());

            return new TreatmentLabelAndChangeNumber(
                    parsedSplit.defaultTreatment(),
                    Labels.DEFAULT_RULE,
                    parsedSplit.changeNumber(),
                    config,
                    parsedSplit.impressionsDisabled());
        } catch (LargeSegmentNotReadyException e) {
            throw e;
        } catch (Exception e) {
            throw new ChangeNumberExceptionWrapper(e, parsedSplit.changeNumber());
        }
    }

    private boolean checkRollout(boolean inRollout, ParsedCondition parsedCondition) {
        return (!inRollout && parsedCondition.conditionType() == ConditionType.ROLLOUT);
    }

    private String getBucketingKey(String bucketingKey, String matchingKey) {
        return (bucketingKey == null) ? matchingKey : bucketingKey;
    }

    private String getConfig(ParsedSplit parsedSplit, String returnedTreatment) {
        return parsedSplit.configurations() != null ? parsedSplit.configurations().get(returnedTreatment) : null;
    }

    private String getFallbackConfig(FallbackTreatment fallbackTreatment) {
        if (fallbackTreatment.getConfig() != null) {
            return fallbackTreatment.getConfig();
        }

        return null;
    }

    private TreatmentLabelAndChangeNumber evaluateParsedSplit(String matchingKey, String bucketingKey, Map<String, Object> attributes,
                                                              ParsedSplit parsedSplit, String featureName) {
        try {
            if (parsedSplit == null) {
                FallbackTreatment fallbackTreatment = _fallbackTreatmentCalculator.resolve(featureName, Labels.DEFINITION_NOT_FOUND);
                return new TreatmentLabelAndChangeNumber(fallbackTreatment.getTreatment(),
                        fallbackTreatment.getLabel(),
                        null,
                        getFallbackConfig(fallbackTreatment),
                        false);
            }
            return getTreatment(matchingKey, bucketingKey, parsedSplit, attributes);
        } catch (LargeSegmentNotReadyException e) {
            return new TreatmentLabelAndChangeNumber(Treatments.CONTROL, e.getLabel(), parsedSplit.changeNumber(), null,
                    parsedSplit.impressionsDisabled());
        } catch (ChangeNumberExceptionWrapper e) {
            _log.error(_evaluatorException, e.wrappedException());
            FallbackTreatment fallbackTreatment = _fallbackTreatmentCalculator.resolve(featureName, Labels.EXCEPTION);
            return new TreatmentLabelAndChangeNumber(fallbackTreatment.getTreatment(), fallbackTreatment.getLabel(), e.changeNumber());
        } catch (Exception e) {
            _log.error(_evaluatorException, e);
            FallbackTreatment fallbackTreatment = _fallbackTreatmentCalculator.resolve(featureName, Labels.EXCEPTION);
            return new TreatmentLabelAndChangeNumber(fallbackTreatment.getTreatment(), fallbackTreatment.getLabel());
        }
    }

    public static final class TreatmentLabelAndChangeNumber {
        public final String treatment;
        public final String label;
        public final Long changeNumber;
        public final String configurations;
        public final boolean track;

        public TreatmentLabelAndChangeNumber(String treatment, String label) {
            this(treatment, label, null, null, true);
        }

        public TreatmentLabelAndChangeNumber(String treatment, String label, Long changeNumber) {
            this(treatment, label, changeNumber, null, true);
        }

        public TreatmentLabelAndChangeNumber(String treatment, String label, Long changeNumber, String configurations, boolean track) {
            this.treatment = treatment;
            this.label = label;
            this.changeNumber = changeNumber;
            this.configurations = configurations;
            this.track = track;
        }
    }
}