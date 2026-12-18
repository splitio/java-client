package io.split.engine.matchers;

import io.split.engine.evaluator.EvaluationContext;
import io.split.engine.evaluator.Labels;
import io.split.storages.LargeSegmentConsumerStorage;

import java.util.Map;

import static com.google.common.base.Preconditions.checkNotNull;

/**
 * Matcher for IN_LARGE_SEGMENT conditions. Unavailable storage and segment states that cannot be evaluated throw
 * {@link LargeSegmentNotReadyException} instead of silently answering false.
 */
public class LargeSegmentMatcher implements Matcher {
    private final String _largeSegmentName;

    public LargeSegmentMatcher(String largeSegmentName) {
        _largeSegmentName = checkNotNull(largeSegmentName);
    }

    @Override
    public boolean match(Object matchValue, String bucketingKey, Map<String, Object> attributes, EvaluationContext evaluationContext) {
        if (evaluationContext == null || evaluationContext.getLargeSegmentStorage() == null) {
            throw new LargeSegmentNotReadyException(_largeSegmentName, Labels.LS_ENGINE_MISSING);
        }
        String key = matchValue instanceof String ? (String) matchValue : null;
        LargeSegmentConsumerStorage.LookupResult result = evaluationContext.getLargeSegmentStorage()
                .contains(_largeSegmentName, key);
        switch (result.state()) {
            case CAPACITY_EXCEEDED:
                throw new LargeSegmentNotReadyException(_largeSegmentName, Labels.LS_CAPACITY_EXCEEDED);
            case NOT_READY:
            case CORRUPT:
                throw new LargeSegmentNotReadyException(_largeSegmentName, Labels.LS_NOT_READY);
            case EMPTY:
                return false;
            case VALID:
                return result.isMember();
            default:
                throw new LargeSegmentNotReadyException(_largeSegmentName, Labels.LS_NOT_READY);
        }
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
