package io.split.engine.sse;

import io.split.client.utils.Json;
import io.split.engine.sse.dtos.GenericNotificationData;
import io.split.engine.sse.dtos.IncomingNotification;
import io.split.engine.sse.dtos.LargeSegmentDefinitionUpdateNotification;
import io.split.engine.sse.exceptions.EventParsingException;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/** Tests for {@link NotificationParserImp} large-segment notifications. */
public class LargeSegmentNotificationParserTest {
    private final NotificationParserImp _parser = new NotificationParserImp();

    /** Verifies V2 entries retain their name, change number, and interval. */
    @Test
    public void parsesV2Entries() throws Exception {
        LargeSegmentDefinitionUpdateNotification notification = parse(
                "{\"type\":\"LS_DEFINITION_UPDATE_V2\",\"cn\":10,\"ls\":["
                        + "{\"n\":\"seg\",\"cn\":11,\"i\":50,\"t\":\"LS_NEW_DEFINITION\",\"v\":\"2.0\"}]}");
        Assert.assertEquals(LargeSegmentDefinitionUpdateNotification.TYPE_V2, notification.getNotificationType());
        Assert.assertNull(notification.getType());
        Assert.assertEquals(1, notification.getEntries().size());
        Assert.assertEquals("seg", notification.getEntries().get(0).getName());
        Assert.assertEquals(Long.valueOf(11), notification.getEntries().get(0).getChangeNumber());
        Assert.assertEquals(Long.valueOf(50), notification.getEntries().get(0).getIntervalMs());
    }

    /** Verifies a missing ls field produces the fallback notification. */
    @Test
    public void missingEntriesProduceFallbackNotification() throws Exception {
        LargeSegmentDefinitionUpdateNotification notification = parse(
                "{\"type\":\"LS_DEFINITION_UPDATE_V2\",\"cn\":10}");
        Assert.assertNull(notification.getEntries());
    }

    /** Verifies malformed V2 JSON produces the fallback notification. */
    @Test
    public void malformedV2ProducesFallbackNotification() throws Exception {
        LargeSegmentDefinitionUpdateNotification notification = parse(
                "{\"type\":\"LS_DEFINITION_UPDATE_V2\",\"cn\":10,\"ls\":[{\"n\":");
        Assert.assertEquals(LargeSegmentDefinitionUpdateNotification.TYPE_V2, notification.getNotificationType());
        Assert.assertNull(notification.getEntries());
    }

    /** Verifies legacy V1 remains parseable but distinct from V2. */
    @Test
    public void parsesIgnoredLegacyV1() throws Exception {
        LargeSegmentDefinitionUpdateNotification notification = parse(
                "{\"type\":\"LS_DEFINITION_UPDATE\",\"cn\":10}");
        Assert.assertEquals(LargeSegmentDefinitionUpdateNotification.TYPE_V1, notification.getNotificationType());
    }

    /** Verifies a JSON null large-segment envelope produces the fallback notification. */
    @Test
    public void nullLargeSegmentEnvelopeProducesFallbackNotification() throws Exception {
        LargeSegmentDefinitionUpdateNotification notification = (LargeSegmentDefinitionUpdateNotification)
                _parser.parseMessage("{\"id\":\"1\",\"channel\":\"org_env_ls\",\"data\":\"null\"}");
        Assert.assertEquals(LargeSegmentDefinitionUpdateNotification.TYPE_V2, notification.getNotificationType());
        Assert.assertNull(notification.getEntries());
    }

    /** Verifies null input fails with the declared checked exception, not NPE. */
    @Test(expected = EventParsingException.class)
    public void nullPayloadThrowsCheckedParsingException() throws Exception {
        _parser.parseMessage(null);
    }

    /** Verifies notification entries cannot be mutated through either reference. */
    @Test(expected = UnsupportedOperationException.class)
    public void entriesAreDefensivelyCopiedAndImmutable() {
        List<LargeSegmentDefinitionUpdateNotification.Entry> entries = new ArrayList<>();
        entries.add(new LargeSegmentDefinitionUpdateNotification.Entry("a", 1L, 1L));
        LargeSegmentDefinitionUpdateNotification notification = new LargeSegmentDefinitionUpdateNotification(
                LargeSegmentDefinitionUpdateNotification.TYPE_V2, "channel", entries);
        entries.clear();
        Assert.assertEquals(1, notification.getEntries().size());
        notification.getEntries().clear();
    }

    /** Verifies raw unknown types and builder-provided entries preserve their contracts. */
    @Test
    public void rawTypeAndBuilderEntriesPreserveContracts() {
        GenericNotificationData unknown = Json.fromJson("{\"type\":\"LS_DEFINITION_UPDATE_V2\"}",
                GenericNotificationData.class);
        Assert.assertNull(unknown.getType());
        Assert.assertEquals(LargeSegmentDefinitionUpdateNotification.TYPE_V2, unknown.getNotificationType());
        Assert.assertNull(GenericNotificationData.builder().build().getType());
        GenericNotificationData legacy = Json.fromJson("{\"type\":\"SPLIT_UPDATE\"}", GenericNotificationData.class);
        Assert.assertEquals(IncomingNotification.Type.SPLIT_UPDATE, legacy.getType());
        LargeSegmentDefinitionUpdateNotification.Entry entry = new LargeSegmentDefinitionUpdateNotification.Entry("a", 1L, 1L);
        GenericNotificationData built = GenericNotificationData.builder()
                .largeSegments(java.util.Collections.singletonList(entry)).build();
        Assert.assertEquals(1, built.getLargeSegments().size());
        Assert.assertEquals("a", built.getLargeSegments().get(0).getName());
    }

    /** Verifies entry limits are enforced during parsing and by both defensive constructors. */
    @Test
    public void excessiveEntriesProduceFallbackInsteadOfRetainingUnboundedLists() throws Exception {
        LargeSegmentDefinitionUpdateNotification atLimit = parse(entriesPayload(
                LargeSegmentDefinitionUpdateNotification.MAX_ENTRIES));
        Assert.assertEquals(LargeSegmentDefinitionUpdateNotification.MAX_ENTRIES, atLimit.getEntries().size());
        LargeSegmentDefinitionUpdateNotification overLimit = parse(entriesPayload(
                LargeSegmentDefinitionUpdateNotification.MAX_ENTRIES + 1));
        Assert.assertNull(overLimit.getEntries());

        List<LargeSegmentDefinitionUpdateNotification.Entry> entries = java.util.Collections.nCopies(
                LargeSegmentDefinitionUpdateNotification.MAX_ENTRIES + 1,
                new LargeSegmentDefinitionUpdateNotification.Entry("a", 1L, 1L));
        Assert.assertNull(new LargeSegmentDefinitionUpdateNotification(
                LargeSegmentDefinitionUpdateNotification.TYPE_V2, "channel", entries).getEntries());
        Assert.assertNull(GenericNotificationData.builder().largeSegments(entries).build().getLargeSegments());
    }

    private static String entriesPayload(int count) {
        StringBuilder data = new StringBuilder("{\"type\":\"LS_DEFINITION_UPDATE_V2\",\"cn\":10,\"ls\":[");
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                data.append(',');
            }
            data.append("{\"n\":\"seg").append(i).append("\",\"cn\":11,\"i\":50}");
        }
        return data.append("]}").toString();
    }

    private LargeSegmentDefinitionUpdateNotification parse(String data) throws Exception {
        String escaped = data.replace("\\", "\\\\").replace("\"", "\\\"");
        return (LargeSegmentDefinitionUpdateNotification) _parser.parseMessage(
                "{\"id\":\"1\",\"channel\":\"org_env_ls\",\"data\":\"" + escaped + "\"}");
    }
}
