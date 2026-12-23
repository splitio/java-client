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
                .build();

        Assert.assertFalse(config.enabled());
        Assert.assertEquals("memory", config.engine());
        Assert.assertEquals("/tmp/large-segments", config.storagePath());
        Assert.assertEquals(1000L, config.memoryMaxKeys());
        Assert.assertEquals(3, config.maxConcurrentSyncs());
        Assert.assertEquals(7, config.maxConcurrentFetches());
    }

    // CFG-003: anything but exactly "memory" is a config error, with no fallback to memory.
    @Test
    public void unsupportedEngineFailsBuild() {
        for (String engine : new String[]{"sqlite", "lmdb", "", "Memory", " memory"}) {
            try {
                LargeSegmentsConfig.builder().engine(engine).build();
                Assert.fail("expected IllegalArgumentException for engine '" + engine + "'");
            } catch (IllegalArgumentException expected) {
                Assert.assertTrue(expected.getMessage().contains("engine"));
            }
        }
    }

    // CFG-004: an unset engine is valid and is never replaced by memory.
    @Test
    public void engineStaysUnsetWhenNotConfigured() {
        Assert.assertNull(LargeSegmentsConfig.builder().enabled(true).build().engine());
    }
}
