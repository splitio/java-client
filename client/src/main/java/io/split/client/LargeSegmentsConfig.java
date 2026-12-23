package io.split.client;

import java.nio.file.Paths;

/**
 * Configuration of large segments. Build it with {@link #builder()} and pass it to
 * {@link SplitClientConfig.Builder#largeSegments(LargeSegmentsConfig)}.
 */
public final class LargeSegmentsConfig {

    public static final String ENGINE_MEMORY = "memory";
    public static final long DEFAULT_MEMORY_MAX_KEYS = 5_000_000L;
    public static final int DEFAULT_MAX_CONCURRENT_SYNCS = 2;
    public static final int DEFAULT_MAX_CONCURRENT_FETCHES = 5;

    private final boolean _enabled;
    private final String _engine;
    private final String _storagePath;
    private final long _memoryMaxKeys;
    private final int _maxConcurrentSyncs;
    private final int _maxConcurrentFetches;

    private LargeSegmentsConfig(boolean enabled, String engine, String storagePath, long memoryMaxKeys,
                                int maxConcurrentSyncs, int maxConcurrentFetches) {
        _enabled = enabled;
        _engine = engine;
        _storagePath = storagePath;
        _memoryMaxKeys = memoryMaxKeys;
        _maxConcurrentSyncs = maxConcurrentSyncs;
        _maxConcurrentFetches = maxConcurrentFetches;
    }

    public boolean enabled() {
        return _enabled;
    }

    /**
     * @return the selected engine, or null when none was selected.
     */
    public String engine() {
        return _engine;
    }

    /** Returns the local storage root path, or null when disk storage was not configured. */
    public String storagePath() {
        return _storagePath;
    }

    public long memoryMaxKeys() {
        return _memoryMaxKeys;
    }

    public int maxConcurrentSyncs() {
        return _maxConcurrentSyncs;
    }

    public int maxConcurrentFetches() {
        return _maxConcurrentFetches;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private boolean _enabled = true;
        private String _engine = null;
        private String _storagePath = null;
        private long _memoryMaxKeys = DEFAULT_MEMORY_MAX_KEYS;
        private int _maxConcurrentSyncs = DEFAULT_MAX_CONCURRENT_SYNCS;
        private int _maxConcurrentFetches = DEFAULT_MAX_CONCURRENT_FETCHES;

        /**
         * Enables or disables large segments support. Default is true.
         * Large segments are only evaluated once an engine is selected with {@link #engine(String)}.
         */
        public Builder enabled(boolean enabled) {
            _enabled = enabled;
            return this;
        }

        /**
         * Selects the storage engine. Unset by default: the SDK never picks an engine automatically.
         * The only accepted value is "memory"; any other value makes {@link #build()} fail.
         */
        public Builder engine(String engine) {
            _engine = engine;
            return this;
        }

        /**
         * Sets and validates the local storage root used by disk-backed large-segment engines. Unset by default.
         * Empty paths are rejected so the working directory cannot be selected accidentally.
         */
        public Builder storagePath(String storagePath) {
            if (storagePath != null) {
                if (storagePath.trim().isEmpty()) {
                    throw new IllegalArgumentException("storagePath must not be empty");
                }
                Paths.get(storagePath);
            }
            _storagePath = storagePath;
            return this;
        }

        /**
         * Maximum number of keys, across all large segments, held by the in-memory engine. Default is 5,000,000.
         */
        public Builder memoryMaxKeys(long memoryMaxKeys) {
            _memoryMaxKeys = memoryMaxKeys;
            return this;
        }

        /**
         * Maximum number of large segment syncs (verify, download, build) running at once. Default is 2.
         */
        public Builder maxConcurrentSyncs(int maxConcurrentSyncs) {
            _maxConcurrentSyncs = maxConcurrentSyncs;
            return this;
        }

        /**
         * Maximum number of large segment definition fetches running at once. Default is 5.
         */
        public Builder maxConcurrentFetches(int maxConcurrentFetches) {
            _maxConcurrentFetches = maxConcurrentFetches;
            return this;
        }

        public LargeSegmentsConfig build() {
            if (_engine != null && !ENGINE_MEMORY.equals(_engine)) {
                throw new IllegalArgumentException("largeSegments engine must be unset or \"" + ENGINE_MEMORY + "\": " + _engine);
            }
            return new LargeSegmentsConfig(_enabled, _engine, _storagePath, _memoryMaxKeys,
                    _maxConcurrentSyncs, _maxConcurrentFetches);
        }
    }
}
