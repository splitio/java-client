package io.split.engine.matchers;

/**
 * Signals that a large segment has no data to evaluate against. The evaluator turns it into control with the
 * {@code ls_not_ready} label (never a silent false). It carries no stack trace on purpose: it is an expected,
 * repeatable state, not a failure, and it must not flood the logs on every evaluation.
 */
public class LargeSegmentNotReadyException extends RuntimeException {
    private final String _largeSegmentName;

    public LargeSegmentNotReadyException(String largeSegmentName) {
        super("Large segment not ready: " + largeSegmentName, null, false, false);
        _largeSegmentName = largeSegmentName;
    }

    public String getLargeSegmentName() {
        return _largeSegmentName;
    }
}
