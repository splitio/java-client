package io.split.engine.sse.dtos;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import com.google.gson.TypeAdapter;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.JsonWriter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

final class BoundedLargeSegmentEntriesAdapter extends TypeAdapter<List<LargeSegmentDefinitionUpdateNotification.Entry>> {
    private static final Gson ENTRY_GSON = new Gson();

    @Override
    public void write(JsonWriter writer, List<LargeSegmentDefinitionUpdateNotification.Entry> entries) throws IOException {
        if (entries == null || entries.size() > LargeSegmentDefinitionUpdateNotification.MAX_ENTRIES) {
            writer.nullValue();
            return;
        }
        writer.beginArray();
        for (LargeSegmentDefinitionUpdateNotification.Entry entry : entries) {
            ENTRY_GSON.toJson(entry, LargeSegmentDefinitionUpdateNotification.Entry.class, writer);
        }
        writer.endArray();
    }

    @Override
    public List<LargeSegmentDefinitionUpdateNotification.Entry> read(JsonReader reader) throws IOException {
        if (reader.peek() == JsonToken.NULL) {
            reader.nextNull();
            return null;
        }
        List<LargeSegmentDefinitionUpdateNotification.Entry> entries = new ArrayList<>();
        reader.beginArray();
        while (reader.hasNext()) {
            if (entries.size() >= LargeSegmentDefinitionUpdateNotification.MAX_ENTRIES) {
                throw new JsonParseException("Too many large-segment notification entries");
            }
            entries.add(ENTRY_GSON.fromJson(reader, LargeSegmentDefinitionUpdateNotification.Entry.class));
        }
        reader.endArray();
        return entries;
    }
}
