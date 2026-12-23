package io.split.client.largesegments;

import io.split.storages.LargeSegmentProducerStorage;

import java.io.InputStream;

/** Internal SQLite artifact capabilities used by the large-segment coordinator. */
public interface SqliteArtifactStorage {
    /** Returns whether SQLite artifacts are preferred over text snapshots. */
    boolean preferSqliteArtifact();

    /** Returns whether token creation was rejected because the bounded SQLite slot table is full. */
    default boolean isCapacityExceeded(LargeSegmentProducerStorage.CommitToken token, String name) {
        return false;
    }

    /** Validates and adopts a downloaded SQLite artifact, or returns Invalid for text-snapshot fallback. */
    LargeSegmentProducerStorage.ApplyResult adoptFile(
            LargeSegmentProducerStorage.CommitToken token, String name, long expectedStartCn, long targetCn, long k,
            InputStream stream);
}
