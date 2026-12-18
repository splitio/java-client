package io.split.client.largesegments;

import io.split.auth.AuthError;
import io.split.auth.Grant;
import io.split.auth.TokenSource;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpHeaders;

import java.io.Closeable;
import java.io.IOException;
import java.net.URI;
import java.util.Objects;

public final class LargeSegmentHttpClient implements Closeable {
    private final CloseableHttpClient _httpClient;
    private final TokenSource _tokenSource;

    public LargeSegmentHttpClient(CloseableHttpClient httpClient, TokenSource tokenSource) {
        _httpClient = Objects.requireNonNull(httpClient, "httpClient");
        _tokenSource = Objects.requireNonNull(tokenSource, "tokenSource");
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
        request.setHeader(HttpHeaders.AUTHORIZATION, "Bearer " + grant.jwt());
        CloseableHttpResponse response = _httpClient.execute(request);
        int status = response.getCode();
        if (status >= 200 && status < 300) {
            return new LargeSegmentHttpResponse(response);
        }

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

    @Override
    public void close() throws IOException {
        _httpClient.close();
    }
}
