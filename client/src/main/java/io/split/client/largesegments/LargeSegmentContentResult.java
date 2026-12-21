package io.split.client.largesegments;

import java.io.InputStream;

public interface LargeSegmentContentResult {
    final class Success implements LargeSegmentContentResult {
        private final InputStream _decompressingStream;
        private final int _chunkCount;

        Success(InputStream decompressingStream, int chunkCount) {
            _decompressingStream = decompressingStream;
            _chunkCount = chunkCount;
        }

        int chunkCount() {
            return _chunkCount;
        }

        /** The caller owns and must close this stream. */
        public InputStream decompressingStream() {
            return _decompressingStream;
        }
    }

    final class NotFound implements LargeSegmentContentResult { }

    final class Forbidden implements LargeSegmentContentResult { }

    final class Cancelled implements LargeSegmentContentResult { }

    final class CapacityExceeded implements LargeSegmentContentResult {
        private final long _size;
        private final long _limit;

        CapacityExceeded(long size, long limit) {
            _size = size;
            _limit = limit;
        }

        public long size() {
            return _size;
        }

        public long limit() {
            return _limit;
        }
    }

    final class RetryableError implements LargeSegmentContentResult {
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
