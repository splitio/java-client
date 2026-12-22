package io.split.engine.common;

import io.split.engine.sse.dtos.SplitKillNotification;

public interface Synchronizer {
    boolean syncAll();
    void startPeriodicFetching();
    void stopPeriodicFetching();
    void refreshSplits(Long targetChangeNumber, Long ruleBasedSegmentChangeNumber);
    void localKillSplit(SplitKillNotification splitKillNotification);
    void refreshSegment(String segmentName, Long targetChangeNumber);
    void startPeriodicDataRecording();
    void stopPeriodicDataRecording();
    void forceRefreshSegment(String segmentName);

    /** Reconciles large-segment references after a successful flag/RBS definition update. */
    default void onDefinitionsChanged() { }

    /** Triggers a conditional large-segment sweep without blocking SDK readiness. */
    default void sweepLargeSegments() { }
}
