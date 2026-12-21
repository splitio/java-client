package io.split.client.largesegments;

import io.split.client.dtos.LargeSegmentDefinitionV2;

/** File metadata with the presence of the optional wire size preserved. */
final class LargeSegmentContentFile extends LargeSegmentDefinitionV2.File {
    private final boolean _sizePresent;

    LargeSegmentContentFile(LargeSegmentDefinitionV2.File source, boolean sizePresent) {
        url = source.url;
        format = source.format;
        compression = source.compression;
        size = source.size;
        hash = source.hash;
        keyCount = source.keyCount;
        _sizePresent = sizePresent;
    }

    boolean sizePresent() {
        return _sizePresent;
    }
}
