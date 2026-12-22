package io.split.storages;

import java.io.InputStream;
import java.util.List;
import java.util.Set;

public interface LargeSegmentProducerStorage {
    String SNAPSHOT_INVALID = "snapshot_invalid";
    String DELTA_INVALID = "delta_invalid";
    String STREAM_ERROR = "stream_error";

    /** Opaque storage identity captured before a build and validated at commit. */
    interface CommitToken {
    }

    interface ApplyResult {
    }

    final class Committed implements ApplyResult {
        private final long _changeNumber;
        private final int _keys;

        public Committed(long changeNumber, int keys) {
            _changeNumber = changeNumber;
            _keys = keys;
        }

        public long changeNumber() {
            return _changeNumber;
        }

        public int keys() {
            return _keys;
        }
    }

    final class Invalid implements ApplyResult {
        private final String _reason;

        public Invalid(String reason) {
            _reason = reason;
        }

        public String reason() {
            return _reason;
        }
    }

    final class CapacityExceeded implements ApplyResult {
    }

    final class StaleCommit implements ApplyResult {
    }

    final class Error implements ApplyResult {
        private final String _reason;
        private final Throwable _cause;

        public Error(String reason, Throwable cause) {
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

    final class DeltaHop {
        private final long _sc;
        private final long _tc;
        private final InputStream _stream;

        public DeltaHop(long sc, long tc, InputStream stream) {
            _sc = sc;
            _tc = tc;
            _stream = stream;
        }

        public long sc() {
            return _sc;
        }

        public long tc() {
            return _tc;
        }

        public InputStream stream() {
            return _stream;
        }
    }

    long changeNumber(String name);

    Set<String> segmentNames();

    List<Integer> acceptedFormats();

    boolean canAdmit(String name, long k);

    /** Captures a conditional token, or returns null when a legacy implementation does not support tokens. */
    default CommitToken commitToken(String name) {
        return null;
    }

    /** Checks capacity with a token, delegating to legacy semantics by default. */
    default boolean canAdmit(CommitToken token, String name, long k) {
        return canAdmit(name, k);
    }

    ApplyResult applySnapshot(String name, long expectedStartCn, long targetCn, long k, InputStream decompressingStream);

    /** Applies a snapshot with a token, delegating to legacy semantics by default. */
    default ApplyResult applySnapshot(CommitToken token, String name, long expectedStartCn, long targetCn, long k,
                                      InputStream decompressingStream) {
        return applySnapshot(name, expectedStartCn, targetCn, k, decompressingStream);
    }

    /** The implementation closes every hop stream before returning, on success and failure. */
    ApplyResult applyDeltaChain(String name, long expectedStartCn, long targetCn, List<DeltaHop> orderedHops);

    /** Applies a delta chain with a token, delegating to legacy semantics by default. */
    default ApplyResult applyDeltaChain(CommitToken token, String name, long expectedStartCn, long targetCn,
                                        List<DeltaHop> orderedHops) {
        return applyDeltaChain(name, expectedStartCn, targetCn, orderedHops);
    }

    ApplyResult setEmpty(String name, long expectedStartCn, long cn);

    /** Sets the empty state with a token, delegating to legacy semantics by default. */
    default ApplyResult setEmpty(CommitToken token, String name, long expectedStartCn, long cn) {
        return setEmpty(name, expectedStartCn, cn);
    }

    void remove(String name);

    void markCorrupt(String name);
}
