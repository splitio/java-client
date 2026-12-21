package io.split.client.largesegments;

import java.io.InputStream;

public interface LargeSegmentContentResult {
    final class Success implements LargeSegmentContentResult {
        private final InputStream _decompressingStream;

        Success(InputStream decompressingStream) {
            _decompressingStream = decompressingStream;
        }

        /** The caller owns and must close this stream. */
        public InputStream decompressingStream() {
            return _decompressingStream;
        }
    }

    final class NotFound implements LargeSegmentContentResult { }

    final class Forbidden implements LargeSegmentContentResult { }

    final class Cancelled implements LargeSegmentContentResult { }

    final class RetryableError implements LargeSegmentContentResult {
        private final String _reason;
        private final Integer _statusCode;
        private final RfdResult.RetryAfter _retryAfter;
        private final Throwable _cause;

        RetryableError(String reason, Integer statusCode, RfdResult.RetryAfter retryAfter, Throwable cause) {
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

        public RfdResult.RetryAfter retryAfter() {
            return _retryAfter;
        }

        public Throwable cause() {
            return _cause;
        }
    }

    final class Failure implements LargeSegmentContentResult {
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
}
