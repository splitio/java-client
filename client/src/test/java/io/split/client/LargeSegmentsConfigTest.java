package io.split.client;

import org.junit.Assert;
import org.junit.Test;

public class LargeSegmentsConfigTest {

    // CFG-001
    @Test
    public void defaults() {
        LargeSegmentsConfig config = LargeSegmentsConfig.builder().storagePath(null).build();

        Assert.assertTrue(config.enabled());
        Assert.assertNull(config.engine());
        Assert.assertNull(config.storagePath());
        Assert.assertEquals(5_000_000L, config.memoryMaxKeys());
        Assert.assertEquals(2, config.maxConcurrentSyncs());
        Assert.assertEquals(5, config.maxConcurrentFetches());
        Assert.assertEquals(LargeSegmentsConfig.Verification.QUICK, config.verification());
        Assert.assertEquals(10, config.fullCheckInterval());
        Assert.assertEquals(3_600_000L, config.fullCheckIntervalMillis());
        Assert.assertTrue(config.preferSqliteArtifact());
        Assert.assertEquals(LargeSegmentsConfig.DEFAULT_MIN_FREE_DISK_BYTES, config.minFreeDiskBytes());
    }

    // CFG-002
    @Test
    public void optionsAreApplied() {
        LargeSegmentsConfig config = LargeSegmentsConfig.builder()
                .enabled(false)
                .engine("memory")
                .storagePath("/tmp/large-segments")
                .memoryMaxKeys(1000L)
                .maxConcurrentSyncs(3)
                .maxConcurrentFetches(7)
                .verification(LargeSegmentsConfig.Verification.FULL)
                .fullCheckInterval(2)
                .fullCheckIntervalMillis(2000)
                .minFreeDiskBytes(1024)
                .preferSqliteArtifact(false)
                .build();

        Assert.assertFalse(config.enabled());
        Assert.assertEquals("memory", config.engine());
        Assert.assertEquals("/tmp/large-segments", config.storagePath());
        Assert.assertEquals(1000L, config.memoryMaxKeys());
        Assert.assertEquals(3, config.maxConcurrentSyncs());
        Assert.assertEquals(7, config.maxConcurrentFetches());
        Assert.assertEquals(LargeSegmentsConfig.Verification.FULL, config.verification());
        Assert.assertEquals(2, config.fullCheckInterval());
        Assert.assertEquals(2000, config.fullCheckIntervalMillis());
        Assert.assertEquals(1024, config.minFreeDiskBytes());
        Assert.assertFalse(config.preferSqliteArtifact());
    }

    // CFG-003: anything but exactly memory or sqlite is a config error, with no fallback to memory.
    @Test
    public void unsupportedEngineFailsBuild() {
        for (String engine : new String[]{"lmdb", "", "Memory", " memory"}) {
            try {
                LargeSegmentsConfig.builder().engine(engine).build();
                Assert.fail("expected IllegalArgumentException for engine '" + engine + "'");
            } catch (IllegalArgumentException expected) {
                Assert.assertTrue(expected.getMessage().contains("engine"));
            }
        }
    }

    /** Verifies SQLite configuration and validation. */
    @Test
    public void sqliteRequiresStoragePathAndValidVerification() {
        LargeSegmentsConfig config = LargeSegmentsConfig.builder()
                .engine(LargeSegmentsConfig.ENGINE_SQLITE)
                .storagePath("/tmp/large-segments")
                .build();
        Assert.assertEquals(LargeSegmentsConfig.ENGINE_SQLITE, config.engine());
        try {
            LargeSegmentsConfig.builder().engine(LargeSegmentsConfig.ENGINE_SQLITE).build();
            Assert.fail("Expected sqlite without storagePath to fail");
        } catch (IllegalArgumentException expected) {
            Assert.assertTrue(expected.getMessage().contains("storagePath"));
        }
        try {
            LargeSegmentsConfig.builder().verification(null).build();
            Assert.fail("Expected invalid verification to fail");
        } catch (IllegalArgumentException expected) {
            Assert.assertTrue(expected.getMessage().contains("verification"));
        }
        LargeSegmentsConfig.Builder repeated = LargeSegmentsConfig.builder().fullCheckInterval(0);
        Assert.assertEquals(LargeSegmentsConfig.DEFAULT_FULL_CHECK_INTERVAL,
                repeated.build().fullCheckInterval());
        Assert.assertEquals(LargeSegmentsConfig.DEFAULT_FULL_CHECK_INTERVAL,
                repeated.build().fullCheckInterval());
        Assert.assertEquals(LargeSegmentsConfig.DEFAULT_FULL_CHECK_INTERVAL,
                LargeSegmentsConfig.builder().fullCheckInterval(-1).build().fullCheckInterval());
        Assert.assertEquals(LargeSegmentsConfig.DEFAULT_FULL_CHECK_INTERVAL_MILLIS,
                LargeSegmentsConfig.builder().fullCheckIntervalMillis(0).build().fullCheckIntervalMillis());
        Assert.assertEquals(LargeSegmentsConfig.DEFAULT_FULL_CHECK_INTERVAL_MILLIS,
                LargeSegmentsConfig.builder().fullCheckIntervalMillis(-1).build().fullCheckIntervalMillis());
        Assert.assertEquals(LargeSegmentsConfig.DEFAULT_MIN_FREE_DISK_BYTES,
                LargeSegmentsConfig.builder().minFreeDiskBytes(-1).build().minFreeDiskBytes());
    }

    // CFG-004: an unset engine is valid and is never replaced by memory.
    @Test
    public void engineStaysUnsetWhenNotConfigured() {
        Assert.assertNull(LargeSegmentsConfig.builder().enabled(true).build().engine());
    }
}
