package io.split.client.largesegments;

import io.split.auth.AuthError;
import io.split.auth.Grant;
import io.split.auth.TokenSource;
import io.split.client.RequestDecorator;
import io.split.client.dtos.RequestContext;
import io.split.telemetry.domain.enums.HTTPLatenciesEnum;
import io.split.telemetry.domain.enums.LastSynchronizationRecordsEnum;
import io.split.telemetry.domain.enums.ResourceEnum;
import io.split.telemetry.storage.TelemetryRuntimeProducer;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpHeaders;

import java.io.Closeable;
import java.io.IOException;
import java.net.URI;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class LargeSegmentHttpClient implements Closeable {
    private final CloseableHttpClient _httpClient;
    private final TokenSource _tokenSource;
    private final RequestDecorator _requestDecorator;
    private final TelemetryRuntimeProducer _telemetry;

    public LargeSegmentHttpClient(CloseableHttpClient httpClient, TokenSource tokenSource) {
        this(httpClient, tokenSource, new RequestDecorator(null), null);
    }

    public LargeSegmentHttpClient(CloseableHttpClient httpClient, TokenSource tokenSource,
                                  RequestDecorator requestDecorator) {
        this(httpClient, tokenSource, requestDecorator, null);
    }

    public LargeSegmentHttpClient(CloseableHttpClient httpClient, TokenSource tokenSource,
                                  RequestDecorator requestDecorator, TelemetryRuntimeProducer telemetry) {
        _httpClient = Objects.requireNonNull(httpClient, "httpClient");
        _tokenSource = Objects.requireNonNull(tokenSource, "tokenSource");
        _requestDecorator = Objects.requireNonNull(requestDecorator, "requestDecorator");
        _telemetry = telemetry;
    }

    /**
     * Returns a raw streamed response for a successful status. Every failure response is closed before this method
     * returns or throws. The caller owns and must close a returned response.
     */
    public LargeSegmentHttpResponse get(URI uri) throws IOException, AuthError {
        Grant grant = _tokenSource.current();
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                return execute(uri, grant);
            } catch (LargeSegmentHttpException e) {
                if (e.statusCode() != 401 || attempt == 1) {
                    throw e;
                }
                grant = _tokenSource.refresh(grant);
            }
        }
        throw new IllegalStateException("unreachable");
    }

    private LargeSegmentHttpResponse execute(URI uri, Grant grant) throws IOException {
        HttpGet request = new HttpGet(uri);
        for (Map.Entry<String, List<String>> header : _requestDecorator
                .decorateHeaders(new RequestContext(Collections.emptyMap())).headers().entrySet()) {
            for (String value : header.getValue()) {
                request.addHeader(header.getKey(), value);
            }
        }
        request.setHeader(HttpHeaders.AUTHORIZATION, "Bearer " + grant.jwt());
        long start = System.currentTimeMillis();
        CloseableHttpResponse response;
        try {
            response = _httpClient.execute(request);
        } catch (IOException e) {
            recordLatency(start);
            throw e;
        }
        int status = response.getCode();
        if (status >= 200 && status < 300) {
            recordSuccess(start);
            return new LargeSegmentHttpResponse(response);
        }
        recordError(status, start);

        Header retryAfter = response.getFirstHeader(HttpHeaders.RETRY_AFTER);
        LargeSegmentHttpException error = new LargeSegmentHttpException(status,
                retryAfter == null ? null : retryAfter.getValue());
        try {
            response.close();
        } catch (IOException closeError) {
            error.addSuppressed(closeError);
        }
        throw error;
    }

    private void recordSuccess(long start) {
        if (_telemetry != null) {
            _telemetry.recordSuccessfulSync(LastSynchronizationRecordsEnum.LARGE_SEGMENTS, System.currentTimeMillis());
            _telemetry.recordSyncLatency(HTTPLatenciesEnum.LARGE_SEGMENTS, System.currentTimeMillis() - start);
        }
    }

    private void recordError(int status, long start) {
        if (_telemetry != null) {
            _telemetry.recordSyncError(ResourceEnum.LARGE_SEGMENT_SYNC, status);
            _telemetry.recordSyncLatency(HTTPLatenciesEnum.LARGE_SEGMENTS, System.currentTimeMillis() - start);
        }
    }

    private void recordLatency(long start) {
        if (_telemetry != null) {
            _telemetry.recordSyncLatency(HTTPLatenciesEnum.LARGE_SEGMENTS, System.currentTimeMillis() - start);
        }
    }

    @Override
    public void close() throws IOException {
        _httpClient.close();
    }
}
