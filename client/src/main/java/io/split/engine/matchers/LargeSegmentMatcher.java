package io.split.engine.matchers;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import io.split.engine.evaluator.EvaluationContext;
import io.split.engine.evaluator.Labels;
import io.split.storages.LargeSegmentConsumerStorage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

import static com.google.common.base.Preconditions.checkNotNull;

/**
 * Matcher for IN_LARGE_SEGMENT conditions. Unavailable storage and segment states that cannot be evaluated throw
 * {@link LargeSegmentNotReadyException} instead of silently answering false.
 */
public class LargeSegmentMatcher implements Matcher {
    private static final Logger _log = LoggerFactory.getLogger(LargeSegmentMatcher.class);
    private final Cache<String, Boolean> _fallbackWarnings = CacheBuilder.newBuilder().maximumSize(1000).build();

    private final String _largeSegmentName;

    public LargeSegmentMatcher(String largeSegmentName) {
        _largeSegmentName = checkNotNull(largeSegmentName);
    }

    @Override
    public boolean match(Object matchValue, String bucketingKey, Map<String, Object> attributes, EvaluationContext evaluationContext) {
        if (evaluationContext == null || evaluationContext.getLargeSegmentStorage() == null) {
            warnOnce(evaluationContext, Labels.LS_ENGINE_MISSING);
            throw new LargeSegmentNotReadyException(_largeSegmentName, Labels.LS_ENGINE_MISSING);
        }
        String key = matchValue instanceof String ? (String) matchValue : null;
        LargeSegmentConsumerStorage.LookupResult result = evaluationContext.getLargeSegmentStorage()
                .contains(_largeSegmentName, key);
        switch (result.state()) {
            case CAPACITY_EXCEEDED:
                throw new LargeSegmentNotReadyException(_largeSegmentName, Labels.LS_CAPACITY_EXCEEDED);
            case NOT_READY:
                if (evaluationContext.getLargeSegmentStorage().isEngineMissing()) {
                    warnOnce(evaluationContext, Labels.LS_ENGINE_MISSING);
                    throw new LargeSegmentNotReadyException(_largeSegmentName, Labels.LS_ENGINE_MISSING);
                }
                warnOnce(evaluationContext, Labels.LS_NOT_READY);
                throw new LargeSegmentNotReadyException(_largeSegmentName, Labels.LS_NOT_READY);
            case CORRUPT:
                if (evaluationContext.getLargeSegmentCorruptionHandler() != null) {
                    try {
                        evaluationContext.getLargeSegmentCorruptionHandler().accept(_largeSegmentName);
                    } catch (RuntimeException e) {
                        warnHandlerFailureOnce(evaluationContext, e);
                    }
                }
                warnOnce(evaluationContext, Labels.LS_CORRUPT);
                throw new LargeSegmentNotReadyException(_largeSegmentName, Labels.LS_CORRUPT);
            case EMPTY:
                return false;
            case VALID:
                return result.isMember();
            default:
                warnOnce(evaluationContext, Labels.LS_NOT_READY);
                throw new LargeSegmentNotReadyException(_largeSegmentName, Labels.LS_NOT_READY);
        }
    }

    private void warnHandlerFailureOnce(EvaluationContext evaluationContext, RuntimeException error) {
        if (shouldWarn(evaluationContext, "corruption_handler_failed")) {
            _log.warn("Large segment '{}' corruption handler failed; evaluation will return {}.",
                    _largeSegmentName, Labels.LS_CORRUPT, error);
        }
    }

    private void warnOnce(EvaluationContext evaluationContext, String label) {
        if (shouldWarn(evaluationContext, label)) {
            _log.warn("Large segment '{}' evaluation is unavailable with label {}.", _largeSegmentName, label);
        }
    }

    private boolean shouldWarn(EvaluationContext evaluationContext, String label) {
        return evaluationContext == null
                ? _fallbackWarnings.asMap().putIfAbsent(_largeSegmentName + '\0' + label, Boolean.TRUE) == null
                : evaluationContext.markLargeSegmentWarning(_largeSegmentName, label);
    }

    public String getLargeSegmentName() {
        return _largeSegmentName;
    }

    @Override
    public int hashCode() {
        return 31 * 17 + _largeSegmentName.hashCode();
    }

    @Override
    public boolean equals(Object obj) {
        if (obj == null) return false;
        if (this == obj) return true;
        if (!(obj instanceof LargeSegmentMatcher)) return false;
        return _largeSegmentName.equals(((LargeSegmentMatcher) obj)._largeSegmentName);
    }

    @Override
    public String toString() {
        return "in large segment " + _largeSegmentName;
    }
}
