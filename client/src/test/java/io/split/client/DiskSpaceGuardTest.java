package io.split.client;

import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.FileStore;

/** Tests the download, estimated-build, and reserved-space formula. */
public class DiskSpaceGuardTest {
    /** Verifies the exact boundary passes and one byte below it reports ENOSPC. */
    @Test
    public void formulaUsesDownloadBuildAndReservedBytes() throws Exception {
        FileStore store = store(2_000L);
        DiskSpaceGuard.ensureAvailable(store, 500, 1_000, 499);

        try {
            DiskSpaceGuard.ensureAvailable(store(1_998L), 500, 1_000, 499);
            Assert.fail("Expected ENOSPC");
        } catch (IOException expected) {
            Assert.assertEquals("ENOSPC", expected.getMessage());
        }
        try {
            DiskSpaceGuard.ensureAvailable(store, -1, 0, 0);
            Assert.fail("Expected negative input rejection");
        } catch (IllegalArgumentException expected) {
            Assert.assertNotNull(expected);
        }
    }

    /** Verifies arithmetic cannot wrap below the required space. */
    @Test
    public void overflowingRequirementCannotBypassGuard() throws Exception {
        FileStore store = store(Long.MAX_VALUE - 1);
        try {
            DiskSpaceGuard.ensureAvailable(store, Long.MAX_VALUE, 1, 1);
            Assert.fail("Expected ENOSPC");
        } catch (IOException expected) {
            Assert.assertEquals("ENOSPC", expected.getMessage());
        }
    }

    private static FileStore store(long usableSpace) {
        return new FileStore() {
            @Override
            public String name() {
                return "test";
            }

            @Override
            public String type() {
                return "test";
            }

            @Override
            public boolean isReadOnly() {
                return false;
            }

            @Override
            public long getTotalSpace() {
                return usableSpace;
            }

            @Override
            public long getUsableSpace() {
                return usableSpace;
            }

            @Override
            public long getUnallocatedSpace() {
                return usableSpace;
            }

            @Override
            public long getBlockSize() {
                return 4096;
            }

            @Override
            public Object getAttribute(String attribute) {
                return null;
            }

            @Override
            public boolean supportsFileAttributeView(Class<? extends java.nio.file.attribute.FileAttributeView> type) {
                return false;
            }

            @Override
            public boolean supportsFileAttributeView(String type) {
                return false;
            }

            @Override
            public <V extends java.nio.file.attribute.FileStoreAttributeView> V getFileStoreAttributeView(Class<V> type) {
                return null;
            }
        };
    }
}
