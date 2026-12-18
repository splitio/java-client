package io.split.client.largesegments;

import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.core5.http.HttpEntity;

import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;

public final class LargeSegmentHttpResponse implements Closeable {
    private final CloseableHttpResponse _response;

    LargeSegmentHttpResponse(CloseableHttpResponse response) {
        _response = response;
    }

    public int statusCode() {
        return _response.getCode();
    }

    public String header(String name) {
        return _response.getFirstHeader(name) == null ? null : _response.getFirstHeader(name).getValue();
    }

    /** The raw response stream. No decompression or buffering is applied. */
    public InputStream body() throws IOException {
        HttpEntity entity = _response.getEntity();
        return entity == null ? new ByteArrayInputStream(new byte[0]) : entity.getContent();
    }

    @Override
    public void close() throws IOException {
        _response.close();
    }
}
