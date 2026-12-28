package io.split.client;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Paths;

/**
 * Configuration of large segments. Build it with {@link #builder()} and pass it to
 * {@link SplitClientConfig.Builder#largeSegments(LargeSegmentsConfig)}.
 */
public final class LargeSegmentsConfig {
    private static final Logger LOG = LoggerFactory.getLogger(LargeSegmentsConfig.class);

    /** In-memory engine identifier. */
    public static final String ENGINE_MEMORY = "memory";
    /** SQLite engine identifier. */
    public static final String ENGINE_SQLITE = "sqlite";
    /** Default maximum number of keys held by the in-memory engine. */
    public static final long DEFAULT_MEMORY_MAX_KEYS = 5_000_000L;
    /** Default maximum number of concurrent definition synchronizations. */
    public static final int DEFAULT_MAX_CONCURRENT_SYNCS = 2;
    /** Default maximum number of concurrent content fetches. */
    public static final int DEFAULT_MAX_CONCURRENT_FETCHES = 5;
    /** Default SQLite verification mode. */
    public static final Verification DEFAULT_VERIFICATION = Verification.QUICK;
    /** Default number of SQLite builds between full integrity checks. */
    public static final int DEFAULT_FULL_CHECK_INTERVAL = 10;
    /** Default freshness interval in milliseconds for background verification (one hour). */
    public static final long DEFAULT_FULL_CHECK_INTERVAL_MILLIS = 3_600_000L;
    /** Default minimum free disk space reserved after a download and build (64 MiB). */
    public static final long DEFAULT_MIN_FREE_DISK_BYTES = 64L * 1024 * 1024;
    /** Default preference for SQLite snapshot artifacts. */
    public static final boolean DEFAULT_PREFER_SQLITE_ARTIFACT = true;

    /** SQLite artifact verification mode. */
    public enum Verification {
        /** Validate the SQLite header and metadata without running an integrity check. */
        QUICK,
        /** Run SQLite {@code quick_check} for every adopted or built database. */
        FULL
    }

    private final boolean _enabled;
    private final String _engine;
    private final String _storagePath;
    private final long _memoryMaxKeys;
    private final int _maxConcurrentSyncs;
    private final int _maxConcurrentFetches;
    private final Verification _verification;
    private final int _fullCheckInterval;
    private final long _fullCheckIntervalMillis;
    private final boolean _preferSqliteArtifact;
    private final long _minFreeDiskBytes;

    private LargeSegmentsConfig(boolean enabled, String engine, String storagePath, long memoryMaxKeys,
                                int maxConcurrentSyncs, int maxConcurrentFetches, Verification verification,
                                int fullCheckInterval, long fullCheckIntervalMillis, boolean preferSqliteArtifact,
                                long minFreeDiskBytes) {
        _enabled = enabled;
        _engine = engine;
        _storagePath = storagePath;
        _memoryMaxKeys = memoryMaxKeys;
        _maxConcurrentSyncs = maxConcurrentSyncs;
        _maxConcurrentFetches = maxConcurrentFetches;
        _verification = verification;
        _fullCheckInterval = fullCheckInterval;
        _fullCheckIntervalMillis = fullCheckIntervalMillis;
        _preferSqliteArtifact = preferSqliteArtifact;
        _minFreeDiskBytes = minFreeDiskBytes;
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

    /** Returns the SQLite verification mode. */
    public Verification verification() {
        return _verification;
    }

    /** Returns the number of SQLite builds between full integrity checks. */
    public int fullCheckInterval() {
        return _fullCheckInterval;
    }

    /** Returns the freshness interval in milliseconds for background verification. */
    public long fullCheckIntervalMillis() {
        return _fullCheckIntervalMillis;
    }

    /** Returns whether SQLite snapshot artifacts are preferred over text snapshots. */
    public boolean preferSqliteArtifact() {
        return _preferSqliteArtifact;
    }

    /** Returns the minimum free disk space reserved after a download and build. */
    public long minFreeDiskBytes() {
        return _minFreeDiskBytes;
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
        private Verification _verification = DEFAULT_VERIFICATION;
        private int _fullCheckInterval = DEFAULT_FULL_CHECK_INTERVAL;
        private long _fullCheckIntervalMillis = DEFAULT_FULL_CHECK_INTERVAL_MILLIS;
        private boolean _fullCheckIntervalWarningIssued;
        private boolean _fullCheckIntervalMillisWarningIssued;
        private boolean _preferSqliteArtifact = DEFAULT_PREFER_SQLITE_ARTIFACT;
        private long _minFreeDiskBytes = DEFAULT_MIN_FREE_DISK_BYTES;
        private boolean _minFreeDiskBytesWarningIssued;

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

        /** Sets SQLite verification. Default is {@link Verification#QUICK}. */
        public Builder verification(Verification verification) {
            _verification = verification;
            return this;
        }

        /** Sets the builds between full checks. Non-positive values use the default with a warning. */
        public Builder fullCheckInterval(int fullCheckInterval) {
            _fullCheckInterval = fullCheckInterval;
            return this;
        }

        /** Sets milliseconds between background freshness checks. Non-positive values use the default. */
        public Builder fullCheckIntervalMillis(long fullCheckIntervalMillis) {
            _fullCheckIntervalMillis = fullCheckIntervalMillis;
            return this;
        }

        /** Sets whether SQLite snapshot artifacts are preferred over text snapshots. Default is true. */
        public Builder preferSqliteArtifact(boolean preferSqliteArtifact) {
            _preferSqliteArtifact = preferSqliteArtifact;
            return this;
        }

        /** Sets the minimum free disk space to preserve. Negative values use the default with a warning. */
        public Builder minFreeDiskBytes(long minFreeDiskBytes) {
            _minFreeDiskBytes = minFreeDiskBytes;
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
            if (_verification == null) {
                throw new IllegalArgumentException("largeSegments verification must be QUICK or FULL");
            }
            if (_fullCheckInterval <= 0) {
                if (!_fullCheckIntervalWarningIssued) {
                    LOG.warn("largeSegments fullCheckInterval must be positive; using default {}",
                            DEFAULT_FULL_CHECK_INTERVAL);
                    _fullCheckIntervalWarningIssued = true;
                }
                _fullCheckInterval = DEFAULT_FULL_CHECK_INTERVAL;
            }
            if (_fullCheckIntervalMillis <= 0) {
                if (!_fullCheckIntervalMillisWarningIssued) {
                    LOG.warn("largeSegments fullCheckIntervalMillis must be positive; using default {}",
                            DEFAULT_FULL_CHECK_INTERVAL_MILLIS);
                    _fullCheckIntervalMillisWarningIssued = true;
                }
                _fullCheckIntervalMillis = DEFAULT_FULL_CHECK_INTERVAL_MILLIS;
            }
            if (_minFreeDiskBytes < 0) {
                if (!_minFreeDiskBytesWarningIssued) {
                    LOG.warn("largeSegments minFreeDiskBytes must not be negative; using default {}",
                            DEFAULT_MIN_FREE_DISK_BYTES);
                    _minFreeDiskBytesWarningIssued = true;
                }
                _minFreeDiskBytes = DEFAULT_MIN_FREE_DISK_BYTES;
            }
            return new LargeSegmentsConfig(_enabled, _engine, _storagePath, _memoryMaxKeys,
                    _maxConcurrentSyncs, _maxConcurrentFetches, _verification, _fullCheckInterval,
                    _fullCheckIntervalMillis, _preferSqliteArtifact, _minFreeDiskBytes);
        }
    }
}
