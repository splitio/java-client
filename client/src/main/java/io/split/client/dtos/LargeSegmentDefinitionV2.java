package io.split.client.dtos;

import com.google.gson.annotations.SerializedName;

import java.util.List;

/**
 * Wire DTO of a large segment definition (v2), as returned by the
 * {@code /v2/largeSegmentDefinition/:name} endpoint.
 * <p>
 * Gson ignores unknown keys, which is required for forward compatibility.
 * Use {@link #validate()} before using any other field.
 */
public class LargeSegmentDefinitionV2 {

    public static final String TYPE_NEW_DEFINITION = "LS_NEW_DEFINITION";
    public static final String TYPE_EMPTY = "LS_EMPTY";

    public static final String DTO_VERSION = "dto_version";
    public static final String DTO_TYPE = "dto_type";
    public static final String DTO_MALFORMED = "dto_malformed";

    static final int SUPPORTED_MAJOR_VERSION = 2;
    static final int FORMAT_SQLITE = 3;
    static final int COMPRESSION_NONE = 0;

    /** Wire key "v". Version of the DTO, e.g. "2" or "2.1". Only the major part is checked. */
    @SerializedName("v")
    public String version;
    /** Wire key "t". Definition type: LS_NEW_DEFINITION or LS_EMPTY. */
    @SerializedName("t")
    public String type;
    /** Wire key "cn". Change number. */
    @SerializedName("cn")
    public long changeNumber;
    /** Wire key "sn". Plain text snapshot (format 1). Always present on LS_NEW_DEFINITION. */
    @SerializedName("sn")
    public File snapshot;
    /** Wire key "sa". Snapshot alternates in other formats (today only SQLite, format 3). */
    @SerializedName("sa")
    public List<File> snapshotAlternates;
    /** Wire key "dl". Ordered delta chain (format 2). */
    @SerializedName("dl")
    public List<File> deltas;

    /** A downloadable file object. */
    public static class File {
        /** Wire key "u". Download URL, used verbatim. */
        @SerializedName("u")
        public String url;
        /** Wire key "f". Format: 1 plain text, 2 delta, 3 SQLite. */
        @SerializedName("f")
        public int format;
        /** Wire key "c". Compression: 0 none, 1 gzip. */
        @SerializedName("c")
        public int compression;
        /** Wire key "s". Size in bytes of the file as downloaded. */
        @SerializedName("s")
        public long size;
        /** Wire key "h". Base64 SHA-256 of the file as downloaded. Absent on pre-rollout objects (compression 0). */
        @SerializedName("h")
        public String hash;
        /** Wire key "k". Number of keys. */
        @SerializedName("k")
        public long keyCount;
    }

    /**
     * Validates the DTO.
     *
     * @return null if the DTO can be processed, otherwise one of {@link #DTO_VERSION},
     * {@link #DTO_TYPE} or {@link #DTO_MALFORMED}.
     */
    public String validate() {
        if (!hasSupportedMajorVersion()) {
            return DTO_VERSION;
        }

        if (!TYPE_NEW_DEFINITION.equals(type) && !TYPE_EMPTY.equals(type)) {
            return DTO_TYPE;
        }

        if (TYPE_NEW_DEFINITION.equals(type) && snapshot == null) {
            return DTO_MALFORMED;
        }

        if (isMissingHash(snapshot)) {
            return DTO_MALFORMED;
        }

        if (snapshotAlternates != null) {
            for (File alternate : snapshotAlternates) {
                // Alternates with an unknown format are ignored, so they are not validated.
                if (alternate != null && alternate.format == FORMAT_SQLITE && isMissingHash(alternate)) {
                    return DTO_MALFORMED;
                }
            }
        }

        if (deltas != null) {
            for (File hop : deltas) {
                if (hop == null || isMissingHash(hop)) {
                    return DTO_MALFORMED;
                }
            }
        }

        return null;
    }

    private boolean hasSupportedMajorVersion() {
        if (version == null) {
            return false;
        }
        String major = version.trim();
        int dot = major.indexOf('.');
        if (dot >= 0) {
            major = major.substring(0, dot);
        }
        try {
            return Integer.parseInt(major) == SUPPORTED_MAJOR_VERSION;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    // Pre-rollout objects (c=0) have no hash and are valid.
    private static boolean isMissingHash(File file) {
        return file != null && file.compression != COMPRESSION_NONE && (file.hash == null || file.hash.isEmpty());
    }
}
