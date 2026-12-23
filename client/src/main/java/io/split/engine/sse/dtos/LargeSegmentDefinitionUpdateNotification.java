package io.split.engine.sse.dtos;

import com.google.gson.annotations.SerializedName;
import io.split.engine.sse.NotificationProcessor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** A V2 large-segment definition update, or an ignored legacy V1 update. */
public final class LargeSegmentDefinitionUpdateNotification extends IncomingNotification {
    /** V2 wire type. */
    public static final String TYPE_V2 = "LS_DEFINITION_UPDATE_V2";
    /** Legacy V1 wire type. */
    public static final String TYPE_V1 = "LS_DEFINITION_UPDATE";
    /** Maximum entries retained before the notification falls back to a full sweep. */
    public static final int MAX_ENTRIES = 1000;

    private final String _notificationType;
    private final List<Entry> _entries;

    /** Creates a notification from its generic envelope; null data produces an invalid V2 notification. */
    public LargeSegmentDefinitionUpdateNotification(GenericNotificationData data) {
        this(data == null ? TYPE_V2 : data.getNotificationType(),
                data == null ? null : data.getChannel(),
                data == null ? null : data.getLargeSegments());
    }

    /** Creates a notification with an immutable snapshot of its entries. */
    public LargeSegmentDefinitionUpdateNotification(String notificationType, String channel, List<Entry> entries) {
        super(null, channel);
        _notificationType = notificationType;
        _entries = entries == null || entries.size() > MAX_ENTRIES
                ? null
                : Collections.unmodifiableList(new ArrayList<>(entries));
    }

    /** Returns the marker that triggers a debounced fallback sweep. */
    public static LargeSegmentDefinitionUpdateNotification invalid() {
        return new LargeSegmentDefinitionUpdateNotification(TYPE_V2, null, null);
    }

    /** Returns the V1/V2 wire discriminator without extending the legacy enum. */
    public String getNotificationType() {
        return _notificationType;
    }

    /** Returns immutable entries, or null when fallback is required. */
    public List<Entry> getEntries() {
        return _entries;
    }

    /** Dispatches only V2 updates; legacy V1 notifications are ignored. */
    @Override
    public void handler(NotificationProcessor notificationProcessor) {
        if (TYPE_V2.equals(_notificationType)) {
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
