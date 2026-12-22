package io.split.engine.sse;

import io.split.engine.sse.dtos.IncomingNotification;
import io.split.engine.sse.dtos.LargeSegmentDefinitionUpdateNotification;
import io.split.engine.sse.dtos.SplitKillNotification;
import io.split.engine.sse.dtos.StatusNotification;

public interface NotificationProcessor {
    void process(IncomingNotification notification);
    void processUpdates(IncomingNotification notification);
    void processSplitKill(SplitKillNotification splitKillNotification);
    void processSegmentUpdate(long changeNumber, String segmentName);
    /** Processes a V2 large-segment update; legacy implementations ignore it. */
    default void processLargeSegmentDefinitionUpdate(LargeSegmentDefinitionUpdateNotification notification) { }
    void processStatus(StatusNotification statusNotification);
}