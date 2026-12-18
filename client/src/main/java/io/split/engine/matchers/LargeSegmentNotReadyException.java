package io.split.engine.matchers;

import io.split.engine.evaluator.Labels;

/**
 * Signals that a large segment cannot be evaluated. The evaluator turns it into control with the carried label
 * (never a silent false). It carries no stack trace on purpose: it is an expected, repeatable state, not a failure,
 * and it must not flood the logs on every evaluation.
 */
public class LargeSegmentNotReadyException extends RuntimeException {
    private final String _largeSegmentName;
    private final String _label;

    public LargeSegmentNotReadyException(String largeSegmentName) {
        this(largeSegmentName, Labels.LS_NOT_READY);
    }

    public LargeSegmentNotReadyException(String largeSegmentName, String label) {
        super(label + ": " + largeSegmentName, null, false, false);
        _largeSegmentName = largeSegmentName;
        _label = label;
    }

    public String getLargeSegmentName() {
        return _largeSegmentName;
    }

    public String getLabel() {
        return _label;
    }
}
