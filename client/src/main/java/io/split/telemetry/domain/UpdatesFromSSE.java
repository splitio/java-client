package io.split.telemetry.domain;

import com.google.gson.annotations.SerializedName;

public class UpdatesFromSSE {

    /* package private */ static final String FIELD_FEATURE_FLAGS = "sp";
    /* package private */ static final String FIELD_LARGE_SEGMENTS = "mls";

    @SerializedName(FIELD_LARGE_SEGMENTS)
    private long largeSegments;

    @SerializedName(FIELD_FEATURE_FLAGS)
    private long splits;

    /** Returns the number of large-segment updates received over SSE. */
    public long getLargeSegments() {
        return largeSegments;
    }

    /** Sets the number of large-segment updates received over SSE. */
    public void setLargeSegments(long largeSegments) {
        this.largeSegments = largeSegments;
    }

    public long getSplits() {
        return splits;
    }

    public void setSplits(long splits) {
        this.splits = splits;
    }
}