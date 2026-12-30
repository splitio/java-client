package io.split.storages;

public interface LargeSegmentConsumerStorage {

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

    /** Returns whether the configured storage engine is unavailable rather than merely not ready. */
    default boolean isEngineMissing() {
        return false;
    }

    /** Returns whether large segments are disabled and have no initial load to await. */
    default boolean isDisabled() {
        return isEngineMissing();
    }

    /** Returns the aggregate number of held large segments for telemetry. */
    default long getSegmentCount() {
        return 0;
    }

    /** Returns the aggregate number of keys across held large segments for telemetry. */
    default long getKeyCount() {
        return 0;
    }

    LookupResult contains(String name, String key);
}
