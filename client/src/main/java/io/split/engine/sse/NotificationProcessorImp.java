package io.split.engine.sse;

import com.google.common.annotations.VisibleForTesting;
import io.split.client.dtos.Split;
import io.split.engine.common.Synchronizer;
import io.split.engine.sse.dtos.GenericNotificationData;
import io.split.engine.sse.dtos.IncomingNotification;
import io.split.engine.sse.dtos.LargeSegmentDefinitionUpdateNotification;
import io.split.engine.sse.dtos.SplitKillNotification;
import io.split.engine.sse.dtos.StatusNotification;
import io.split.engine.sse.dtos.SegmentQueueDto;
import io.split.engine.sse.dtos.CommonChangeNotification;
import io.split.engine.sse.workers.FeatureFlagsWorker;
import io.split.engine.sse.workers.Worker;

import static com.google.common.base.Preconditions.checkNotNull;

public class NotificationProcessorImp implements NotificationProcessor {
    private final FeatureFlagsWorker _featureFlagsWorker;
    private final Worker<SegmentQueueDto> _segmentWorker;
    private final PushStatusTracker _pushStatusTracker;
    private final Synchronizer _synchronizer;

    @VisibleForTesting
    /* package private */ NotificationProcessorImp(FeatureFlagsWorker featureFlagsWorker,
                                                   Worker<SegmentQueueDto> segmentWorker,
                                                   PushStatusTracker pushStatusTracker) {
        this(featureFlagsWorker, segmentWorker, pushStatusTracker, null);
    }

    @VisibleForTesting
    /* package private */ NotificationProcessorImp(FeatureFlagsWorker featureFlagsWorker,
                                                   Worker<SegmentQueueDto> segmentWorker,
                                                   PushStatusTracker pushStatusTracker,
                                                   Synchronizer synchronizer) {
        _featureFlagsWorker = checkNotNull(featureFlagsWorker);
        _segmentWorker = checkNotNull(segmentWorker);
        _pushStatusTracker = checkNotNull(pushStatusTracker);
        _synchronizer = synchronizer;
    }

    public static NotificationProcessorImp build(FeatureFlagsWorker featureFlagsWorker, Worker<SegmentQueueDto> segmentWorker,
                                                 PushStatusTracker pushStatusTracker) {
        return new NotificationProcessorImp(featureFlagsWorker, segmentWorker, pushStatusTracker);
    }

    /** Builds a processor with optional large-segment push handling. */
    public static NotificationProcessorImp build(FeatureFlagsWorker featureFlagsWorker, Worker<SegmentQueueDto> segmentWorker,
                                                 PushStatusTracker pushStatusTracker, Synchronizer synchronizer) {
        return new NotificationProcessorImp(featureFlagsWorker, segmentWorker, pushStatusTracker, synchronizer);
    }

    public void processUpdates(IncomingNotification notification) {
        _featureFlagsWorker.addToQueue(notification);
    }

    @Override
    public void process(IncomingNotification notification) {
        notification.handler(this);
    }

    @Override
    public void processSplitKill(SplitKillNotification splitKillNotification) {
        _featureFlagsWorker.kill(splitKillNotification);
        _featureFlagsWorker.addToQueue(new CommonChangeNotification<>(GenericNotificationData.builder()
                .changeNumber(splitKillNotification.getChangeNumber())
                .channel(splitKillNotification.getChannel())
                .build(), Split.class));
    }

    @Override
    public void processSegmentUpdate(long changeNumber, String segmentName) {
        _segmentWorker.addToQueue(new SegmentQueueDto(segmentName, changeNumber));
    }

    /** Validates and schedules each V2 entry, or coalesces malformed input into fallback. */
    @Override
    public void processLargeSegmentDefinitionUpdate(LargeSegmentDefinitionUpdateNotification notification) {
        if (_synchronizer == null) {
            return;
        }
        if (notification == null || notification.getEntries() == null || notification.getEntries().stream().anyMatch(entry ->
                entry == null || entry.getName() == null || entry.getName().isEmpty()
                        || entry.getChangeNumber() == null || entry.getIntervalMs() == null || entry.getIntervalMs() < 0)) {
            _synchronizer.onLargeSegmentDefinitionUpdateError();
            return;
        }
        for (LargeSegmentDefinitionUpdateNotification.Entry entry : notification.getEntries()) {
            _synchronizer.onLargeSegmentDefinitionUpdate(entry.getName(), entry.getChangeNumber(), entry.getIntervalMs());
        }
    }

    @Override
    public void processStatus(StatusNotification statusNotification) {
        statusNotification.handlerStatus(_pushStatusTracker);
    }
}
