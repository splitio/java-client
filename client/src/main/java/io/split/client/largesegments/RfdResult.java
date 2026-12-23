package io.split.client.largesegments;

import io.split.client.dtos.LargeSegmentDefinitionV2;

/** Typed outcomes for large-segment definition requests. */
public interface RfdResult {
    /** A validated definition response. */
    final class Success implements RfdResult {
        private final LargeSegmentDefinitionV2 _definition;

        Success(LargeSegmentDefinitionV2 definition) {
            _definition = definition;
        }

        /** Returns the validated definition. */
        public LargeSegmentDefinitionV2 definition() {
            return _definition;
        }
    }

    /** The definition has not changed since the supplied change number. */
    final class NotModified implements RfdResult { }

    /** Access to the definition was forbidden. */
    final class Forbidden implements RfdResult { }

    /** The requested definition does not exist. */
    final class NotFound implements RfdResult { }

    /** Retry metadata retained for source and binary compatibility with the original RFD result API. */
    final class RetryAfter extends io.split.client.largesegments.RetryAfter {
        RetryAfter(String value, Long delaySeconds) {
            super(value, delaySeconds);
        }
    }

    /** A transient failure that may succeed on a later request. */
    final class RetryableError implements RfdResult {
        private final String _reason;
        private final Integer _statusCode;
        private final RetryAfter _retryAfter;
        private final Throwable _cause;

        RetryableError(String reason, Integer statusCode, RetryAfter retryAfter, Throwable cause) {
            _reason = reason;
            _statusCode = statusCode;
            _retryAfter = retryAfter;
            _cause = cause;
        }

        /** Returns the stable failure reason. */
        public String reason() {
            return _reason;
        }

        /** Returns the HTTP status when one was received. */
        public Integer statusCode() {
            return _statusCode;
        }

        /** Returns the parsed Retry-After metadata when present. */
        public RetryAfter retryAfter() {
            return _retryAfter;
        }

        /** Returns the underlying cause when available. */
        public Throwable cause() {
            return _cause;
        }
    }

    /** A non-retryable request failure. */
    final class Failure implements RfdResult {
        private final String _reason;
        private final Integer _statusCode;
        private final Throwable _cause;

        Failure(String reason, Integer statusCode, Throwable cause) {
            _reason = reason;
            _statusCode = statusCode;
            _cause = cause;
        }

        /** Returns the stable failure reason. */
        public String reason() {
            return _reason;
        }

        /** Returns the HTTP status when one was received. */
        public Integer statusCode() {
            return _statusCode;
        }

        /** Returns the underlying cause when available. */
        public Throwable cause() {
            return _cause;
        }
    }

    /** The response body was not a valid large-segment definition. */
    final class InvalidDefinition implements RfdResult {
        private final String _reason;
        private final Throwable _cause;

        InvalidDefinition(String reason, Throwable cause) {
            _reason = reason;
            _cause = cause;
        }

        /** Returns the definition validation reason. */
        public String reason() {
            return _reason;
        }

        /** Returns the parsing or validation cause when available. */
        public Throwable cause() {
            return _cause;
        }
    }
}
