package io.split.client.dtos;

import io.split.client.utils.Json;
import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;

public class LargeSegmentDefinitionV2Test {

    private static LargeSegmentDefinitionV2.File file(int f, int c, String h) {
        LargeSegmentDefinitionV2.File file = new LargeSegmentDefinitionV2.File();
        file.url = "https://example.test/file";
        file.format = f;
        file.compression = c;
        file.size = 10;
        file.hash = h;
        file.keyCount = 3;
        return file;
    }

    private static LargeSegmentDefinitionV2 valid() {
        LargeSegmentDefinitionV2 dto = new LargeSegmentDefinitionV2();
        dto.version = "2";
        dto.type = LargeSegmentDefinitionV2.TYPE_NEW_DEFINITION;
        dto.changeNumber = 5;
        dto.snapshot = file(1, 1, "hash");
        return dto;
    }

    @Test
    public void validNewDefinition() {
        Assert.assertNull(valid().validate());
    }

    // DTO-001
    @Test
    public void versionMustHaveMajor2() {
        for (String version : new String[]{null, "", "1", "3", "1.9", "abc", "v2"}) {
            LargeSegmentDefinitionV2 dto = valid();
            dto.version = version;
            Assert.assertEquals("version " + version, LargeSegmentDefinitionV2.DTO_VERSION, dto.validate());
        }
        for (String version : new String[]{"2", "2.0", "2.7"}) {
            LargeSegmentDefinitionV2 dto = valid();
            dto.version = version;
            Assert.assertNull("version " + version, dto.validate());
        }
    }

    // DTO-002
    @Test
    public void unknownTypeIsRejected() {
        for (String type : new String[]{null, "", "LS_OTHER", "ls_empty"}) {
            LargeSegmentDefinitionV2 dto = valid();
            dto.type = type;
            Assert.assertEquals("type " + type, LargeSegmentDefinitionV2.DTO_TYPE, dto.validate());
        }
    }

    // DTO-003
    @Test
    public void newDefinitionWithoutSnapshotIsMalformed() {
        LargeSegmentDefinitionV2 dto = valid();
        dto.snapshot = null;
        dto.snapshotAlternates = Arrays.asList(file(3, 1, "hash"));

        Assert.assertEquals(LargeSegmentDefinitionV2.DTO_MALFORMED, dto.validate());
    }

    // DTO-004
    @Test
    public void compressedFileWithoutHashIsMalformed() {
        LargeSegmentDefinitionV2 snapshot = valid();
        snapshot.snapshot = file(1, 1, null);
        Assert.assertEquals(LargeSegmentDefinitionV2.DTO_MALFORMED, snapshot.validate());

        LargeSegmentDefinitionV2 emptyHash = valid();
        emptyHash.snapshot = file(1, 1, "");
        Assert.assertEquals(LargeSegmentDefinitionV2.DTO_MALFORMED, emptyHash.validate());

        LargeSegmentDefinitionV2 delta = valid();
        delta.deltas = Arrays.asList(file(2, 1, null));
        Assert.assertEquals(LargeSegmentDefinitionV2.DTO_MALFORMED, delta.validate());

        LargeSegmentDefinitionV2 alternate = valid();
        alternate.snapshotAlternates = Arrays.asList(file(3, 1, null));
        Assert.assertEquals(LargeSegmentDefinitionV2.DTO_MALFORMED, alternate.validate());
    }

    // DTO-005
    @Test
    public void nullEntryInDeltaChainIsMalformed() {
        LargeSegmentDefinitionV2 dto = valid();
        dto.deltas = Arrays.asList(file(2, 1, "hash"), null);

        Assert.assertEquals(LargeSegmentDefinitionV2.DTO_MALFORMED, dto.validate());
    }

    // DTO-006
    @Test
    public void unknownKeysAreIgnored() {
        LargeSegmentDefinitionV2 dto = Json.fromJson("{\"v\":\"2\",\"t\":\"LS_NEW_DEFINITION\",\"cn\":9,\"extra\":{\"x\":1},"
                + "\"sn\":{\"u\":\"https://x\",\"f\":1,\"c\":1,\"s\":4,\"h\":\"abc\",\"k\":2,\"future\":true}}", LargeSegmentDefinitionV2.class);

        Assert.assertNull(dto.validate());
        Assert.assertEquals(9, dto.changeNumber);
        Assert.assertEquals("https://x", dto.snapshot.url);
        Assert.assertEquals(2, dto.snapshot.keyCount);
    }

    // DTO-007
    @Test
    public void alternatesWithUnknownFormatAreIgnored() {
        LargeSegmentDefinitionV2 dto = valid();
        dto.snapshotAlternates = Arrays.asList(file(99, 1, null), file(3, 1, "hash"));

        Assert.assertNull(dto.validate());
    }

    // DTO-008
    @Test
    public void preRolloutObjectsWithoutHashAreValid() {
        LargeSegmentDefinitionV2 dto = valid();
        dto.snapshot = file(1, 0, null);
        dto.deltas = Arrays.asList(file(2, 0, null));
        dto.snapshotAlternates = Arrays.asList(file(3, 0, null));

        Assert.assertNull(dto.validate());
    }

    // DTO-009
    @Test
    public void emptyDefinitionNeedsNoFiles() {
        LargeSegmentDefinitionV2 dto = Json.fromJson("{\"v\":\"2\",\"t\":\"LS_EMPTY\",\"cn\":12}", LargeSegmentDefinitionV2.class);

        Assert.assertNull(dto.validate());
        Assert.assertEquals(12, dto.changeNumber);
    }

    // DTO-010: the order of the rules is version, type, then malformed.
    @Test
    public void rulesAreCheckedInOrder() {
        LargeSegmentDefinitionV2 dto = new LargeSegmentDefinitionV2();
        Assert.assertEquals(LargeSegmentDefinitionV2.DTO_VERSION, dto.validate());
        dto.version = "2";
        Assert.assertEquals(LargeSegmentDefinitionV2.DTO_TYPE, dto.validate());
        dto.type = LargeSegmentDefinitionV2.TYPE_NEW_DEFINITION;
        Assert.assertEquals(LargeSegmentDefinitionV2.DTO_MALFORMED, dto.validate());
    }
}
