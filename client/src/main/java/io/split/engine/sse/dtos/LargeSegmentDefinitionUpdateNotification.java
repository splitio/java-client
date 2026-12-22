package io.split.engine.sse.dtos;

import com.google.gson.annotations.SerializedName;
import io.split.engine.sse.NotificationProcessor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** A V2 large-segment definition update, or an ignored legacy V1 update. */
public final class LargeSegmentDefinitionUpdateNotification extends IncomingNotification {
    private final List<Entry> _entries;

    /** Creates a notification from its generic envelope. */
    public LargeSegmentDefinitionUpdateNotification(GenericNotificationData data) {
        this(data.getType(), data.getChannel(), data.getLargeSegments());
    }

    /** Creates a notification with an immutable snapshot of its entries. */
    public LargeSegmentDefinitionUpdateNotification(Type type, String channel, List<Entry> entries) {
        super(type, channel);
        _entries = entries == null ? null : Collections.unmodifiableList(new ArrayList<>(entries));
    }

    public static LargeSegmentDefinitionUpdateNotification invalid() {
        return new LargeSegmentDefinitionUpdateNotification(Type.LS_DEFINITION_UPDATE_V2, null, null);
    }

    /** Returns immutable entries, or null when fallback is required. */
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

        /** Creates an entry with its segment name, CN, and delay interval. */
        public Entry(String name, Long changeNumber, Long intervalMs) {
            _name = name;
            _changeNumber = changeNumber;
            _intervalMs = intervalMs;
        }

        /** Returns the segment name. */
        public String getName() {
            return _name;
        }

        /** Returns the entry change number. */
        public Long getChangeNumber() {
            return _changeNumber;
        }

        /** Returns the random-delay interval in milliseconds. */
        public Long getIntervalMs() {
            return _intervalMs;
        }
    }
}
