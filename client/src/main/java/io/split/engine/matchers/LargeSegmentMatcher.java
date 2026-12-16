package io.split.engine.matchers;

import io.split.engine.evaluator.EvaluationContext;

import java.util.Map;

import static com.google.common.base.Preconditions.checkNotNull;

/**
 * Matcher for IN_LARGE_SEGMENT conditions.
 * <p>
 * For now it only carries the segment name, so flags that use it parse and the SDK can find
 * which large segments are referenced. The lookup against the large segment storage and the
 * control labels are added with the storage and evaluator work.
 */
public class LargeSegmentMatcher implements Matcher {
    private final String _largeSegmentName;

    public LargeSegmentMatcher(String largeSegmentName) {
        _largeSegmentName = checkNotNull(largeSegmentName);
    }

    @Override
    public boolean match(Object matchValue, String bucketingKey, Map<String, Object> attributes, EvaluationContext evaluationContext) {
        // Never answer false without data: a silent false would assign the wrong treatment.
        throw new UnsupportedOperationException("Large segment evaluation is not available yet: " + _largeSegmentName);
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
