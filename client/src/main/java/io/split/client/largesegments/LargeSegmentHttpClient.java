package io.split.client.largesegments;

import io.split.auth.AuthError;
import io.split.auth.Grant;
import io.split.auth.TokenSource;
import io.split.client.RequestDecorator;
import io.split.client.dtos.RequestContext;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpHeaders;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Closeable;
import java.io.IOException;
import java.net.URI;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class LargeSegmentHttpClient implements Closeable {
    private static final Logger LOG = LoggerFactory.getLogger(LargeSegmentHttpClient.class);

    private final CloseableHttpClient _httpClient;
    private final TokenSource _tokenSource;
    private final RequestDecorator _requestDecorator;

    public LargeSegmentHttpClient(CloseableHttpClient httpClient, TokenSource tokenSource) {
        this(httpClient, tokenSource, new RequestDecorator(null));
    }

    public LargeSegmentHttpClient(CloseableHttpClient httpClient, TokenSource tokenSource,
                                  RequestDecorator requestDecorator) {
        _httpClient = Objects.requireNonNull(httpClient, "httpClient");
        _tokenSource = Objects.requireNonNull(tokenSource, "tokenSource");
        _requestDecorator = Objects.requireNonNull(requestDecorator, "requestDecorator");
    }

    /**
     * Returns a raw streamed response for a successful status. Every failure response is closed before this method
     * returns or throws. The caller owns and must close a returned response.
     */
    public LargeSegmentHttpResponse get(URI uri) throws IOException, AuthError {
        return get(uri, true);
    }

    /** Executes a request with optional Bearer authentication and conditional token refresh. */
    public LargeSegmentHttpResponse get(URI uri, boolean authenticated) throws IOException, AuthError {
        if (!authenticated) {
            return execute(uri, null, false);
        }
        Grant grant = _tokenSource.current();
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                return execute(uri, grant, true);
            } catch (LargeSegmentHttpException e) {
                if (e.statusCode() != 401 || attempt == 1) {
                    throw e;
                }
                grant = _tokenSource.refresh(grant);
            }
        }
        throw new IllegalStateException("unreachable");
    }

    private LargeSegmentHttpResponse execute(URI uri, Grant grant, boolean authenticated) throws IOException {
        HttpGet request = new HttpGet(uri);
        if (authenticated) {
            for (Map.Entry<String, List<String>> header : _requestDecorator
                    .decorateHeaders(new RequestContext(Collections.emptyMap())).headers().entrySet()) {
                for (String value : header.getValue()) {
                    request.addHeader(header.getKey(), value);
                }
            }
            request.setHeader(HttpHeaders.AUTHORIZATION, "Bearer " + grant.jwt());
        }
        CloseableHttpResponse response = _httpClient.execute(request);
        int status = response.getCode();
        LOG.debug("Large segment request GET {} completed with status {}", sanitizedEndpoint(uri), status);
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

    private static String sanitizedEndpoint(URI uri) {
        String endpoint = uri.getScheme() + "://" + uri.getHost();
        if (uri.getPort() != -1) {
            endpoint += ":" + uri.getPort();
        }
        return endpoint + uri.getRawPath();
    }

    @Override
    public void close() throws IOException {
        _httpClient.close();
    }
}
