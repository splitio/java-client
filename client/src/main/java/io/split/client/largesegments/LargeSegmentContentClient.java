package io.split.client.largesegments;

import io.split.auth.AuthError;
import io.split.client.dtos.LargeSegmentDefinitionV2;
import org.apache.hc.client5.http.utils.DateUtils;
import org.apache.hc.core5.http.HttpStatus;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.zip.GZIPInputStream;

public final class LargeSegmentContentClient {
    public static final String SIZE_MISMATCH = "size_mismatch";
    public static final String HASH_MISMATCH = "hash_mismatch";
    public static final String FORMAT_MISMATCH = "format_mismatch";

    private static final int BUFFER_SIZE = 8192;
    private static final int COMPRESSION_NONE = 0;
    private static final int COMPRESSION_GZIP = 1;

    private final LargeSegmentHttpClient _httpClient;
    private final Clock _clock;

    public LargeSegmentContentClient(LargeSegmentHttpClient httpClient) {
        this(httpClient, Clock.systemUTC());
    }

    LargeSegmentContentClient(LargeSegmentHttpClient httpClient, Clock clock) {
        _httpClient = Objects.requireNonNull(httpClient, "httpClient");
        _clock = Objects.requireNonNull(clock, "clock");
    }

    public LargeSegmentContentResult download(LargeSegmentDefinitionV2.File file) {
        return download(file, () -> false);
    }

    public LargeSegmentContentResult download(LargeSegmentDefinitionV2.File file, BooleanSupplier cancelled) {
        Objects.requireNonNull(file, "file");
        Objects.requireNonNull(cancelled, "cancelled");
        final URI target;
        try {
            target = URI.create(file.url);
            String scheme = target.getScheme();
            if (!target.isAbsolute() || target.getHost() == null
                    || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
                return new LargeSegmentContentResult.Failure("invalid_url", null, null);
            }
        } catch (RuntimeException e) {
            return new LargeSegmentContentResult.Failure("invalid_url", null, e);
        }
        if (file.compression != COMPRESSION_NONE && file.compression != COMPRESSION_GZIP) {
            return new LargeSegmentContentResult.Failure(FORMAT_MISMATCH, null, null);
        }

        try (LargeSegmentHttpResponse response = _httpClient.get(target)) {
            if (response.statusCode() != HttpStatus.SC_OK) {
                return new LargeSegmentContentResult.Failure(
                        "http_" + response.statusCode(), response.statusCode(), null);
            }

            MessageDigest digest = newSha256();
            ByteArrayOutputStream downloaded = new ByteArrayOutputStream(
                    (int) Math.min(Math.max(file.size, 0), BUFFER_SIZE));
            InputStream body = response.body();
            byte[] buffer = new byte[BUFFER_SIZE];
            long actualSize = 0;
            while (true) {
                if (cancelled.getAsBoolean()) {
                    return new LargeSegmentContentResult.Cancelled();
                }
                int read = body.read(buffer);
                if (read < 0) {
                    break;
                }
                actualSize += read;
                if (actualSize > file.size) {
                    return new LargeSegmentContentResult.Failure(SIZE_MISMATCH, null, null);
                }
                downloaded.write(buffer, 0, read);
                digest.update(buffer, 0, read);
            }

            if (actualSize != file.size) {
                return new LargeSegmentContentResult.Failure(SIZE_MISMATCH, null, null);
            }
            boolean preRollout = file.compression == COMPRESSION_NONE && file.hash == null;
            if (!preRollout) {
                String actualHash = Base64.getEncoder().encodeToString(digest.digest());
                if (!actualHash.equals(file.hash)) {
                    return new LargeSegmentContentResult.Failure(HASH_MISMATCH, null, null);
                }
                byte[] bytes = downloaded.toByteArray();
                boolean gzipMagic = bytes.length >= 2
                        && bytes[0] == (byte) 0x1f
                        && bytes[1] == (byte) 0x8b;
                if ((file.compression == COMPRESSION_GZIP) != gzipMagic) {
                    return new LargeSegmentContentResult.Failure(FORMAT_MISMATCH, null, null);
                }
            }

            byte[] verifiedBytes = downloaded.toByteArray();
            try {
                InputStream stream = new ByteArrayInputStream(verifiedBytes);
                return new LargeSegmentContentResult.Success(file.compression == COMPRESSION_GZIP
                        ? new GZIPInputStream(stream)
                        : stream);
            } catch (IOException e) {
                return new LargeSegmentContentResult.Failure(FORMAT_MISMATCH, null, e);
            }
        } catch (LargeSegmentHttpException e) {
            return fromHttpError(e);
        } catch (AuthError e) {
            return e.retryable()
                    ? new LargeSegmentContentResult.RetryableError(e.reason(), null, null, e)
                    : new LargeSegmentContentResult.Failure(e.reason(), null, e);
        } catch (IOException e) {
            return new LargeSegmentContentResult.RetryableError("network", null, null, e);
        }
    }

    private LargeSegmentContentResult fromHttpError(LargeSegmentHttpException error) {
        int status = error.statusCode();
        switch (status) {
            case HttpStatus.SC_FORBIDDEN:
                return new LargeSegmentContentResult.Forbidden();
            case HttpStatus.SC_NOT_FOUND:
                return new LargeSegmentContentResult.NotFound();
            case HttpStatus.SC_TOO_MANY_REQUESTS:
            case HttpStatus.SC_SERVICE_UNAVAILABLE:
                return retryableHttpError(error);
            case HttpStatus.SC_UNAUTHORIZED:
                return new LargeSegmentContentResult.Failure("http_401", status, error);
            default:
                if (status >= HttpStatus.SC_INTERNAL_SERVER_ERROR) {
                    return retryableHttpError(error);
                }
                return new LargeSegmentContentResult.Failure("http_" + status, status, error);
        }
    }

    private LargeSegmentContentResult.RetryableError retryableHttpError(LargeSegmentHttpException error) {
        return new LargeSegmentContentResult.RetryableError("http_" + error.statusCode(), error.statusCode(),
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

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}
