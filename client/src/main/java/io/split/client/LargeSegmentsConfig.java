package io.split.client;

import java.nio.file.Paths;

/**
 * Configuration of large segments. Build it with {@link #builder()} and pass it to
 * {@link SplitClientConfig.Builder#largeSegments(LargeSegmentsConfig)}.
 */
public final class LargeSegmentsConfig {

    public static final String ENGINE_MEMORY = "memory";
    public static final String ENGINE_SQLITE = "sqlite";
    public static final String VERIFICATION_QUICK = "quick";
    public static final String VERIFICATION_FULL = "full";
    public static final long DEFAULT_MEMORY_MAX_KEYS = 5_000_000L;
    public static final int DEFAULT_MAX_CONCURRENT_SYNCS = 2;
    public static final int DEFAULT_MAX_CONCURRENT_FETCHES = 5;
    public static final String DEFAULT_VERIFICATION = VERIFICATION_QUICK;
    public static final int DEFAULT_FULL_CHECK_INTERVAL = 10;
    public static final boolean DEFAULT_PREFER_SQLITE_ARTIFACT = true;

    private final boolean _enabled;
    private final String _engine;
    private final String _storagePath;
    private final long _memoryMaxKeys;
    private final int _maxConcurrentSyncs;
    private final int _maxConcurrentFetches;
    private final String _verification;
    private final int _fullCheckInterval;
    private final boolean _preferSqliteArtifact;

    private LargeSegmentsConfig(boolean enabled, String engine, String storagePath, long memoryMaxKeys,
                                int maxConcurrentSyncs, int maxConcurrentFetches, String verification,
                                int fullCheckInterval, boolean preferSqliteArtifact) {
        _enabled = enabled;
        _engine = engine;
        _storagePath = storagePath;
        _memoryMaxKeys = memoryMaxKeys;
        _maxConcurrentSyncs = maxConcurrentSyncs;
        _maxConcurrentFetches = maxConcurrentFetches;
        _verification = verification;
        _fullCheckInterval = fullCheckInterval;
        _preferSqliteArtifact = preferSqliteArtifact;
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

    /** Returns the SQLite verification mode: quick or full. */
    public String verification() {
        return _verification;
    }

    /** Returns the number of SQLite builds between full integrity checks. */
    public int fullCheckInterval() {
        return _fullCheckInterval;
    }

    /** Returns whether SQLite snapshot artifacts are preferred over text snapshots. */
    public boolean preferSqliteArtifact() {
        return _preferSqliteArtifact;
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
        private String _verification = DEFAULT_VERIFICATION;
        private int _fullCheckInterval = DEFAULT_FULL_CHECK_INTERVAL;
        private boolean _preferSqliteArtifact = DEFAULT_PREFER_SQLITE_ARTIFACT;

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
         * The accepted values are "memory" and "sqlite"; any other value makes {@link #build()} fail.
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

        /** Sets SQLite verification to quick or full. Default is quick. */
        public Builder verification(String verification) {
            _verification = verification;
            return this;
        }

        /** Sets the number of SQLite builds between full integrity checks. Default is 10. */
        public Builder fullCheckInterval(int fullCheckInterval) {
            _fullCheckInterval = fullCheckInterval;
            return this;
        }

        /** Sets whether SQLite snapshot artifacts are preferred over text snapshots. Default is true. */
        public Builder preferSqliteArtifact(boolean preferSqliteArtifact) {
            _preferSqliteArtifact = preferSqliteArtifact;
            return this;
        }

        public LargeSegmentsConfig build() {
            if (_engine != null && !ENGINE_MEMORY.equals(_engine) && !ENGINE_SQLITE.equals(_engine)) {
                throw new IllegalArgumentException("largeSegments engine must be unset, \"" + ENGINE_MEMORY
                        + "\" or \"" + ENGINE_SQLITE + "\": " + _engine);
            }
            if (ENGINE_SQLITE.equals(_engine) && _storagePath == null) {
                throw new IllegalArgumentException("largeSegments storagePath is required for the sqlite engine");
            }
            if (!VERIFICATION_QUICK.equals(_verification) && !VERIFICATION_FULL.equals(_verification)) {
                throw new IllegalArgumentException("largeSegments verification must be quick or full: " + _verification);
            }
            if (_fullCheckInterval <= 0) {
                throw new IllegalArgumentException("largeSegments fullCheckInterval must be positive");
            }
            return new LargeSegmentsConfig(_enabled, _engine, _storagePath, _memoryMaxKeys,
                    _maxConcurrentSyncs, _maxConcurrentFetches, _verification, _fullCheckInterval,
                    _preferSqliteArtifact);
        }
    }
}
