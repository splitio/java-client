package io.split.client.largesegments;

import io.split.client.dtos.LargeSegmentDefinitionV2;

public interface RfdResult {
    final class Success implements RfdResult {
        private final LargeSegmentDefinitionV2 _definition;

        Success(LargeSegmentDefinitionV2 definition) {
            _definition = definition;
        }

        public LargeSegmentDefinitionV2 definition() {
            return _definition;
        }
    }

    final class NotModified implements RfdResult { }

    final class Forbidden implements RfdResult { }

    final class NotFound implements RfdResult { }

    final class RetryAfter {
        private final String _value;
        private final Long _delaySeconds;

        RetryAfter(String value, Long delaySeconds) {
            _value = value;
            _delaySeconds = delaySeconds;
        }

        public String value() {
            return _value;
        }

        /** Delay represented by the header, or null when the header is absent or invalid. No sleeping is performed. */
        public Long delaySeconds() {
            return _delaySeconds;
        }
    }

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

        public String reason() {
            return _reason;
        }

        public Integer statusCode() {
            return _statusCode;
        }

        public RetryAfter retryAfter() {
            return _retryAfter;
        }

        public Throwable cause() {
            return _cause;
        }
    }

    final class Failure implements RfdResult {
        private final String _reason;
        private final Integer _statusCode;
        private final Throwable _cause;

        Failure(String reason, Integer statusCode, Throwable cause) {
            _reason = reason;
            _statusCode = statusCode;
            _cause = cause;
        }

        public String reason() {
            return _reason;
        }

        public Integer statusCode() {
            return _statusCode;
        }

        public Throwable cause() {
            return _cause;
        }
    }

    final class InvalidDefinition implements RfdResult {
        private final String _reason;
        private final Throwable _cause;

        InvalidDefinition(String reason, Throwable cause) {
            _reason = reason;
            _cause = cause;
        }

        public String reason() {
            return _reason;
        }

        public Throwable cause() {
            return _cause;
        }
    }
}
