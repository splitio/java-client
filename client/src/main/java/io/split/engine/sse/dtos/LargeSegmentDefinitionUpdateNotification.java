package io.split.engine.sse.dtos;

import com.google.gson.annotations.SerializedName;
import io.split.engine.sse.NotificationProcessor;

import java.util.List;

/** A V2 large-segment definition update, or an ignored legacy V1 update. */
public final class LargeSegmentDefinitionUpdateNotification extends IncomingNotification {
    private final List<Entry> _entries;

    public LargeSegmentDefinitionUpdateNotification(GenericNotificationData data) {
        this(data.getType(), data.getChannel(), data.getLargeSegments());
    }

    public LargeSegmentDefinitionUpdateNotification(Type type, String channel, List<Entry> entries) {
        super(type, channel);
        _entries = entries;
    }

    public static LargeSegmentDefinitionUpdateNotification invalid() {
        return new LargeSegmentDefinitionUpdateNotification(Type.LS_DEFINITION_UPDATE_V2, null, null);
    }

    public List<Entry> getEntries() {
        return _entries;
    }

    @Override
    public void handler(NotificationProcessor notificationProcessor) {
        if (getType() == Type.LS_DEFINITION_UPDATE_V2) {
            notificationProcessor.processLargeSegmentDefinitionUpdate(this);
        }
    }

    /** The identity and timing fields used to schedule a definition refresh. */
    public static final class Entry {
        @SerializedName("n")
        private String _name;
        @SerializedName("cn")
        private Long _changeNumber;
        @SerializedName("i")
        private Long _intervalMs;

        public Entry(String name, Long changeNumber, Long intervalMs) {
            _name = name;
            _changeNumber = changeNumber;
            _intervalMs = intervalMs;
        }

        public String getName() {
            return _name;
        }

        public Long getChangeNumber() {
            return _changeNumber;
        }

        public Long getIntervalMs() {
            return _intervalMs;
        }
    }
}
