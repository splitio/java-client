package io.split.client.largesegments;

import io.split.storages.LargeSegmentProducerStorage;
import io.split.client.dtos.LargeSegmentDefinitionV2;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;

/** Internal SQLite artifact capabilities used by the large-segment coordinator. */
public interface SqliteArtifactStorage {
    /** Returns whether SQLite artifacts are preferred over text snapshots. */
    boolean preferSqliteArtifact();

    /** Returns whether token creation was rejected because the bounded SQLite slot table is full. */
    default boolean isCapacityExceeded(LargeSegmentProducerStorage.CommitToken token, String name) {
        return false;
    }

    /** Returns whether a download and its estimated built generation fit within the disk-space policy. */
    default boolean hasDiskSpace(String name, LargeSegmentDefinitionV2.File file) {
        return true;
    }

    /** Returns whether this storage can download content into a temporary directory. */
    default boolean supportsTemporaryDownloads() {
        return false;
    }

    /**
     * Creates a temporary download directory owned by the SQLite storage root.
     *
     * @throws IOException if the temporary download directory cannot be created.
     */
    default Path createDownloadDirectory(String name) throws IOException {
        throw new IOException("temporary_downloads_unsupported");
    }

    /** Returns whether the committed database is fresh enough for a delta, verifying it when necessary. */
    default boolean ensureFresh(String name) {
        return true;
    }

    /** Validates and adopts a downloaded SQLite artifact, or returns Invalid for text-snapshot fallback. */
    LargeSegmentProducerStorage.ApplyResult adoptFile(
            LargeSegmentProducerStorage.CommitToken token, String name, long expectedStartCn, long targetCn, long k,
            InputStream stream);
}
