package io.split.engine.evaluator;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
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
    private final Cache<String, Boolean> _largeSegmentWarnings = CacheBuilder.newBuilder().maximumSize(1000).build();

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

    /** Returns true only for the first segment-and-label warning in this evaluator scope. */
    public boolean markLargeSegmentWarning(String segment, String label) {
        return _largeSegmentWarnings.asMap().putIfAbsent(segment + '\0' + label, Boolean.TRUE) == null;
    }

    int largeSegmentWarningCount() {
        return (int) _largeSegmentWarnings.size();
    }

    /** Returns the callback used to request a full resync after corrupt evaluation, if configured. */
    public Consumer<String> getLargeSegmentCorruptionHandler() {
        return _largeSegmentCorruptionHandler;
    }
}
