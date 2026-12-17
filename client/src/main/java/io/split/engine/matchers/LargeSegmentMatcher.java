package io.split.engine.matchers;

import io.split.engine.evaluator.EvaluationContext;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static com.google.common.base.Preconditions.checkNotNull;

/**
 * Matcher for IN_LARGE_SEGMENT conditions.
 * <p>
 * Until the large segment storage and evaluator work lands, no membership data exists, so every key is treated as
 * not a member. That is signalled with one WARN per segment name (never per evaluation, never with the key), instead
 * of an exception that the evaluator would log with a stack trace on every call and resolve through the customer's
 * configured fallback treatments. Same behavior as the jvm-commons default in EvaluationContext#isInLargeSegment.
 */
public class LargeSegmentMatcher implements Matcher {
    private static final Logger _log = LoggerFactory.getLogger(LargeSegmentMatcher.class);
    private static final Set<String> WARNED = ConcurrentHashMap.newKeySet();

    private final String _largeSegmentName;

    public LargeSegmentMatcher(String largeSegmentName) {
        _largeSegmentName = checkNotNull(largeSegmentName);
    }

    @Override
    public boolean match(Object matchValue, String bucketingKey, Map<String, Object> attributes, EvaluationContext evaluationContext) {
        if (WARNED.add(_largeSegmentName)) {
            _log.warn("Large segment '{}' is used by a feature flag but large segment evaluation is not available yet: "
                    + "every key is treated as not a member.", _largeSegmentName);
        }
        return false;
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
