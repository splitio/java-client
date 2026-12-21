package io.split.client.largesegments;

import com.google.gson.Gson;
import com.google.gson.JsonDeserializationContext;
import com.google.gson.JsonDeserializer;
import com.google.gson.JsonElement;
import io.split.client.dtos.LargeSegmentDefinitionV2;

import java.lang.reflect.Type;

final class LargeSegmentContentFileDeserializer implements JsonDeserializer<LargeSegmentDefinitionV2.File> {
    private static final Gson DELEGATE = new Gson();

    @Override
    public LargeSegmentDefinitionV2.File deserialize(JsonElement json, Type type,
                                                     JsonDeserializationContext context) {
        LargeSegmentDefinitionV2.File file = DELEGATE.fromJson(json, LargeSegmentDefinitionV2.File.class);
        if (file == null) {
            return null;
        }
        return new LargeSegmentContentFile(file, json.isJsonObject() && json.getAsJsonObject().has("s"));
    }
}
