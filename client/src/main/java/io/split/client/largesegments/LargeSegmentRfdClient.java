package io.split.client.largesegments;

import com.google.gson.JsonSyntaxException;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.MalformedJsonException;
import io.split.auth.AuthError;
import io.split.client.dtos.LargeSegmentDefinitionV2;
import io.split.client.utils.Json;
import org.apache.hc.client5.http.utils.DateUtils;
import org.apache.hc.core5.http.HttpStatus;
import org.apache.hc.core5.net.URIBuilder;

import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

public final class LargeSegmentRfdClient {
    private final URI _rootTarget;
    private final LargeSegmentHttpClient _httpClient;
    private final Clock _clock;

    public LargeSegmentRfdClient(URI rootTarget, LargeSegmentHttpClient httpClient) {
        this(rootTarget, httpClient, Clock.systemUTC());
    }

    LargeSegmentRfdClient(URI rootTarget, LargeSegmentHttpClient httpClient, Clock clock) {
        _rootTarget = Objects.requireNonNull(rootTarget, "rootTarget");
        _httpClient = Objects.requireNonNull(httpClient, "httpClient");
        _clock = Objects.requireNonNull(clock, "clock");
    }

    public RfdResult fetch(String segmentName) {
        return fetch(segmentName, null);
    }

    public RfdResult fetch(String segmentName, Long since) {
        try {
            URIBuilder target = new URIBuilder(_rootTarget);
            List<String> pathSegments = new ArrayList<>(target.getPathSegments());
            pathSegments.removeIf(String::isEmpty);
            pathSegments.add("api");
            pathSegments.add("v2");
            pathSegments.add("largeSegmentRFD");
            pathSegments.add(segmentName);
            target.setPathSegments(pathSegments);
            if (since != null) {
                target.addParameter("since", since.toString());
            }
            return execute(target.build());
        } catch (Exception e) {
            return new RfdResult.Failure("invalid_url", null, e);
        }
    }

    private RfdResult execute(URI target) {
        try (LargeSegmentHttpResponse response = _httpClient.get(target)) {
            if (response.statusCode() != HttpStatus.SC_OK) {
                return new RfdResult.Failure("http_" + response.statusCode(), response.statusCode(), null);
            }
            try {
                JsonReader reader = new JsonReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8));
                LargeSegmentDefinitionV2 definition = Json.fromJson(reader, LargeSegmentDefinitionV2.class);
                if (reader.peek() != JsonToken.END_DOCUMENT) {
                    throw new JsonSyntaxException("Trailing content after large segment definition");
                }
                if (definition == null) {
                    return new RfdResult.InvalidDefinition(LargeSegmentDefinitionV2.DTO_MALFORMED, null);
                }
                String validationError = definition.validate();
                return validationError == null
                        ? new RfdResult.Success(definition)
                        : new RfdResult.InvalidDefinition(validationError, null);
            } catch (Exception e) {
                if (hasIoCause(e)) {
                    return new RfdResult.RetryableError("network", null, null, e);
                }
                return new RfdResult.InvalidDefinition(LargeSegmentDefinitionV2.DTO_MALFORMED, e);
            }
        } catch (LargeSegmentHttpException e) {
            return fromHttpError(e);
        } catch (AuthError e) {
            return e.retryable()
                    ? new RfdResult.RetryableError(e.reason(), null, null, e)
                    : new RfdResult.Failure(e.reason(), null, e);
        } catch (IOException e) {
            return new RfdResult.RetryableError("network", null, null, e);
        }
    }

    private RfdResult fromHttpError(LargeSegmentHttpException error) {
        int status = error.statusCode();
        switch (status) {
            case HttpStatus.SC_NOT_MODIFIED:
                return new RfdResult.NotModified();
            case HttpStatus.SC_FORBIDDEN:
                return new RfdResult.Forbidden();
            case HttpStatus.SC_NOT_FOUND:
                return new RfdResult.NotFound();
            case HttpStatus.SC_TOO_MANY_REQUESTS:
            case HttpStatus.SC_SERVICE_UNAVAILABLE:
                return retryableHttpError(error);
            case HttpStatus.SC_UNAUTHORIZED:
                return new RfdResult.Failure("http_401", status, error);
            default:
                if (status >= HttpStatus.SC_INTERNAL_SERVER_ERROR) {
                    return retryableHttpError(error);
                }
                return new RfdResult.Failure("http_" + status, status, error);
        }
    }

    private static boolean hasIoCause(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof IOException && !(current instanceof MalformedJsonException)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private RfdResult.RetryableError retryableHttpError(LargeSegmentHttpException error) {
        return new RfdResult.RetryableError("http_" + error.statusCode(), error.statusCode(),
                parseRetryAfter(error.retryAfter()), error);
    }

    private RfdResult.RetryAfter parseRetryAfter(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        Long delay = null;
        try {
            if (trimmed.matches("[0-9]+")) {
                delay = Long.parseLong(trimmed);
            } else {
                Instant retryAt = DateUtils.parseStandardDate(trimmed);
                if (retryAt != null) {
                    long differenceMillis = Duration.between(Instant.ofEpochMilli(_clock.millis()), retryAt).toMillis();
                    delay = differenceMillis <= 0 ? 0 : 1 + (differenceMillis - 1) / 1000;
                }
            }
        } catch (DateTimeException | ArithmeticException | NumberFormatException ignored) {
            // An invalid Retry-After leaves delaySeconds null; the syncer will use its normal backoff.
        }
        return new RfdResult.RetryAfter(value, delay);
    }
}
