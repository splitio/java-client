package io.split.storages;

import java.io.InputStream;
import java.util.List;
import java.util.Set;

public interface LargeSegmentStorage {
    String SNAPSHOT_INVALID = "snapshot_invalid";
    String DELTA_INVALID = "delta_invalid";
    String STREAM_ERROR = "stream_error";

    enum State {
        NOT_READY,
        VALID,
        EMPTY,
        CAPACITY_EXCEEDED,
        CORRUPT
    }

    final class LookupResult {
        private final State _state;
        private final long _changeNumber;
        private final boolean _member;

        public LookupResult(State state, long changeNumber, boolean member) {
            _state = state;
            _changeNumber = changeNumber;
            _member = member;
        }

        public State state() {
            return _state;
        }

        public long changeNumber() {
            return _changeNumber;
        }

        public boolean isMember() {
            return _member;
        }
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

        public Error(String reason) {
            _reason = reason;
        }

        public String reason() {
            return _reason;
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

    LookupResult lookup(String name, String key);

    Set<String> segmentNames();

    List<Integer> acceptedFormats();

    boolean canAdmit(String name, long k);

    ApplyResult applySnapshot(String name, long expectedStartCn, long targetCn, long k, InputStream decompressingStream);

    ApplyResult applyDelta(String name, long expectedStartCn, long targetCn, List<DeltaHop> orderedHops);

    ApplyResult setEmpty(String name, long expectedStartCn, long cn);

    long changeNumber(String name);

    void remove(String name);

    void markCorrupt(String name);
}
