package io.split.client.largesegments;

import io.split.telemetry.storage.TelemetryRuntimeProducer;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.core5.http.HttpEntity;

import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;

public final class LargeSegmentHttpResponse implements Closeable {
    private final CloseableHttpResponse _response;
    private final TelemetryRuntimeProducer _telemetry;
    private final long _start;
    private final Object _completionLock = new Object();
    private boolean _completed;

    LargeSegmentHttpResponse(CloseableHttpResponse response) {
        this(response, null, 0);
    }

    LargeSegmentHttpResponse(CloseableHttpResponse response, TelemetryRuntimeProducer telemetry, long start) {
        _response = response;
        _telemetry = telemetry;
        _start = start;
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

    void markSuccessful() {
        synchronized (_completionLock) {
            if (_completed) {
                return;
            }
            _completed = true;
            if (_telemetry != null) {
                LargeSegmentTelemetry.success(_telemetry);
                LargeSegmentTelemetry.latency(_telemetry, System.currentTimeMillis() - _start);
            }
        }
    }

    @Override
    public void close() throws IOException {
        try {
            _response.close();
        } finally {
            synchronized (_completionLock) {
                if (!_completed) {
                    _completed = true;
                    if (_telemetry != null) {
                        LargeSegmentTelemetry.latency(_telemetry, System.currentTimeMillis() - _start);
                    }
                }
            }
        }
    }
}
