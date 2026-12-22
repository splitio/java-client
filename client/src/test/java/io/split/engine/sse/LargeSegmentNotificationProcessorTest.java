package io.split.engine.sse;

import io.split.engine.common.Synchronizer;
import io.split.engine.sse.dtos.LargeSegmentDefinitionUpdateNotification;
import io.split.engine.sse.dtos.SegmentQueueDto;
import io.split.engine.sse.workers.FeatureFlagsWorker;
import io.split.engine.sse.workers.SegmentsWorkerImp;
import io.split.engine.sse.workers.Worker;
import org.junit.Before;
import org.junit.Test;
import org.mockito.Mockito;

import java.util.Arrays;

/** Tests for {@link NotificationProcessorImp} large-segment updates. */
public class LargeSegmentNotificationProcessorTest {
    private FeatureFlagsWorker _featureFlagsWorker;
    private Worker<SegmentQueueDto> _segmentWorker;
    private PushStatusTracker _pushStatusTracker;
    private Synchronizer _synchronizer;
    private NotificationProcessorImp _processor;

    @Before
    public void before() {
        _featureFlagsWorker = Mockito.mock(FeatureFlagsWorker.class);
        _segmentWorker = Mockito.mock(SegmentsWorkerImp.class);
        _pushStatusTracker = Mockito.mock(PushStatusTracker.class);
        _synchronizer = Mockito.mock(Synchronizer.class);
        _processor = NotificationProcessorImp.build(_featureFlagsWorker, _segmentWorker, _pushStatusTracker, _synchronizer);
    }

    /** Verifies every valid entry is forwarded with its own CN and interval. */
    @Test
    public void forwardsEveryValidEntry() {
        _processor.process(notification(LargeSegmentDefinitionUpdateNotification.TYPE_V2,
                new LargeSegmentDefinitionUpdateNotification.Entry("a", 2L, 10L),
                new LargeSegmentDefinitionUpdateNotification.Entry("b", 3L, 20L)));
        Mockito.verify(_synchronizer).onLargeSegmentDefinitionUpdate("a", 2L, 10L);
        Mockito.verify(_synchronizer).onLargeSegmentDefinitionUpdate("b", 3L, 20L);
        Mockito.verify(_synchronizer, Mockito.never()).onLargeSegmentDefinitionUpdateError();
    }

    /** Verifies missing entries trigger one fallback sweep. */
    @Test
    public void missingEntriesTriggerFallback() {
        _processor.process(notification(LargeSegmentDefinitionUpdateNotification.TYPE_V2));
        Mockito.verify(_synchronizer).onLargeSegmentDefinitionUpdateError();
    }

    /** Verifies an invalid entry prevents all partial triggers and uses fallback. */
    @Test
    public void invalidEntryPreventsPartialTriggers() {
        _processor.process(notification(LargeSegmentDefinitionUpdateNotification.TYPE_V2,
                new LargeSegmentDefinitionUpdateNotification.Entry("a", 2L, 10L),
                new LargeSegmentDefinitionUpdateNotification.Entry(null, 3L, 20L)));
        Mockito.verify(_synchronizer).onLargeSegmentDefinitionUpdateError();
        Mockito.verify(_synchronizer, Mockito.never())
                .onLargeSegmentDefinitionUpdate(Mockito.anyString(), Mockito.anyLong(), Mockito.anyLong());
    }

    /** Verifies a V2 update without a synchronizer is a no-op. */
    @Test
    public void missingSynchronizerIsANoOp() {
        NotificationProcessorImp processor = new NotificationProcessorImp(_featureFlagsWorker, _segmentWorker, _pushStatusTracker);
        processor.process(notification(LargeSegmentDefinitionUpdateNotification.TYPE_V2,
                new LargeSegmentDefinitionUpdateNotification.Entry("a", 2L, 10L)));
        Mockito.verifyZeroInteractions(_synchronizer, _featureFlagsWorker, _segmentWorker, _pushStatusTracker);
    }

    /** Verifies a negative interval uses fallback without scheduling any entry. */
    @Test
    public void negativeIntervalUsesFallback() {
        _processor.process(notification(LargeSegmentDefinitionUpdateNotification.TYPE_V2,
                new LargeSegmentDefinitionUpdateNotification.Entry("a", 2L, -1L)));
        Mockito.verify(_synchronizer).onLargeSegmentDefinitionUpdateError();
        Mockito.verify(_synchronizer, Mockito.never())
                .onLargeSegmentDefinitionUpdate(Mockito.anyString(), Mockito.anyLong(), Mockito.anyLong());
    }

    /** Verifies a null generic envelope uses fallback instead of throwing. */
    @Test
    public void nullGenericDataTriggersFallback() {
        _processor.process(new LargeSegmentDefinitionUpdateNotification(null));
        Mockito.verify(_synchronizer).onLargeSegmentDefinitionUpdateError();
    }

    /** Verifies a null notification uses fallback without throwing. */
    @Test
    public void nullNotificationTriggersFallback() {
        _processor.processLargeSegmentDefinitionUpdate(null);
        Mockito.verify(_synchronizer).onLargeSegmentDefinitionUpdateError();
    }

    /** Verifies legacy V1 is ignored without worker or synchronizer calls. */
    @Test
    public void legacyV1IsIgnored() {
        _processor.process(notification(LargeSegmentDefinitionUpdateNotification.TYPE_V1));
        Mockito.verifyZeroInteractions(_synchronizer, _featureFlagsWorker, _segmentWorker, _pushStatusTracker);
    }

    private static LargeSegmentDefinitionUpdateNotification notification(String type,
                                                                         LargeSegmentDefinitionUpdateNotification.Entry... entries) {
        return new LargeSegmentDefinitionUpdateNotification(type, "org_env_ls",
                entries.length == 0 ? null : Arrays.asList(entries));
    }
}
