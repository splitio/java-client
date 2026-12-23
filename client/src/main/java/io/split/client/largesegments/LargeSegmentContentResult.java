package io.split.client.largesegments;

import java.io.InputStream;

/** Typed outcomes for verified large-segment content downloads. */
public interface LargeSegmentContentResult {
    /** Verified content exposed as a caller-owned decompressing stream. */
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

    /** The requested content does not exist. */
    final class NotFound implements LargeSegmentContentResult { }

    /** Access to the content was forbidden. */
    final class Forbidden implements LargeSegmentContentResult { }

    /** The download was cancelled before a verified result was produced. */
    final class Cancelled implements LargeSegmentContentResult { }

    /** The content exceeds the configured in-memory capacity. */
    final class CapacityExceeded implements LargeSegmentContentResult {
        private final long _size;
        private final long _limit;

        CapacityExceeded(long size, long limit) {
            _size = size;
            _limit = limit;
        }

        /** Returns the received or declared size that exceeded the limit. */
        public long size() {
            return _size;
        }

        /** Returns the configured content-byte limit. */
        public long limit() {
            return _limit;
        }
    }

    /** A transient download failure that may succeed on retry. */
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

    /** A non-retryable content or protocol failure. */
    final class Failure implements LargeSegmentContentResult {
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
}
