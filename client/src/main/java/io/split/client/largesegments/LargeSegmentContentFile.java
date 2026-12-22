package io.split.client.largesegments;

import io.split.client.dtos.LargeSegmentDefinitionV2;

/** File metadata with the presence of the optional wire size preserved. */
final class LargeSegmentContentFile extends LargeSegmentDefinitionV2.File {
    private final boolean _sizePresent;
    private final long _sourceChangeNumber;
    private final long _targetChangeNumber;

    LargeSegmentContentFile(LargeSegmentDefinitionV2.File source, boolean sizePresent,
                            long sourceChangeNumber, long targetChangeNumber) {
        url = source.url;
        format = source.format;
        compression = source.compression;
        size = source.size;
        hash = source.hash;
        keyCount = source.keyCount;
        _sizePresent = sizePresent;
        _sourceChangeNumber = sourceChangeNumber;
        _targetChangeNumber = targetChangeNumber;
    }

    boolean sizePresent() {
        return _sizePresent;
    }

    long sourceChangeNumber() {
        return _sourceChangeNumber;
    }

    long targetChangeNumber() {
        return _targetChangeNumber;
    }
}
