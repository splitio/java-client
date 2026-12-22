package io.split.engine.evaluator;

import io.split.storages.LargeSegmentConsumerStorage;
import io.split.storages.RuleBasedSegmentCacheConsumer;
import io.split.storages.SegmentCacheConsumer;

import java.util.function.Consumer;

import static com.google.common.base.Preconditions.checkNotNull;

public class EvaluationContext {
    private final Evaluator _evaluator;
    private final SegmentCacheConsumer _segmentCacheConsumer;
    private final RuleBasedSegmentCacheConsumer _ruleBasedSegmentCacheConsumer;
    private final LargeSegmentConsumerStorage _largeSegmentStorage;
    private final Consumer<String> _largeSegmentCorruptionHandler;

    public EvaluationContext(Evaluator evaluator, SegmentCacheConsumer segmentCacheConsumer,
                             RuleBasedSegmentCacheConsumer ruleBasedSegmentCacheConsumer) {
        this(evaluator, segmentCacheConsumer, ruleBasedSegmentCacheConsumer, null);
    }

    public EvaluationContext(Evaluator evaluator, SegmentCacheConsumer segmentCacheConsumer,
                             RuleBasedSegmentCacheConsumer ruleBasedSegmentCacheConsumer,
                             LargeSegmentConsumerStorage largeSegmentStorage) {
        this(evaluator, segmentCacheConsumer, ruleBasedSegmentCacheConsumer, largeSegmentStorage, null);
    }

    /** Creates an evaluation context with an optional corrupt-segment recovery callback. */
    public EvaluationContext(Evaluator evaluator, SegmentCacheConsumer segmentCacheConsumer,
                             RuleBasedSegmentCacheConsumer ruleBasedSegmentCacheConsumer,
                             LargeSegmentConsumerStorage largeSegmentStorage,
                             Consumer<String> largeSegmentCorruptionHandler) {
        _evaluator = checkNotNull(evaluator);
        _segmentCacheConsumer = checkNotNull(segmentCacheConsumer);
        _ruleBasedSegmentCacheConsumer = checkNotNull(ruleBasedSegmentCacheConsumer);
        _largeSegmentStorage = largeSegmentStorage;
        _largeSegmentCorruptionHandler = largeSegmentCorruptionHandler;
    }

    public Evaluator getEvaluator() {
        return _evaluator;
    }

    public SegmentCacheConsumer getSegmentCache() {
        return _segmentCacheConsumer;
    }

    public RuleBasedSegmentCacheConsumer getRuleBasedSegmentCache() {
        return _ruleBasedSegmentCacheConsumer;
    }

    public LargeSegmentConsumerStorage getLargeSegmentStorage() {
        return _largeSegmentStorage;
    }

    /** Returns the callback used to request a full resync after corrupt evaluation, if configured. */
    public Consumer<String> getLargeSegmentCorruptionHandler() {
        return _largeSegmentCorruptionHandler;
    }
}
