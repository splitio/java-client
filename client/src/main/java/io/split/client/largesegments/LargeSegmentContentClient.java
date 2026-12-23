package io.split.client.largesegments;

import com.google.common.net.InetAddresses;
import io.split.auth.AuthError;
import io.split.client.dtos.LargeSegmentDefinitionV2;
import org.apache.hc.core5.http.HttpStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.net.URI;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.zip.GZIPInputStream;

/** Downloads and verifies large-segment content without leaking network or callback failures to callers. */
public final class LargeSegmentContentClient {
    private static final Logger LOG = LoggerFactory.getLogger(LargeSegmentContentClient.class);
    /** Returned when the received or declared content size is invalid. */
    public static final String SIZE_MISMATCH = "size_mismatch";
    /** Returned when the content digest differs from the declared hash. */
    public static final String HASH_MISMATCH = "hash_mismatch";
    /** Returned when the content encoding or compression is invalid. */
    public static final String FORMAT_MISMATCH = "format_mismatch";

    private static final int BUFFER_SIZE = 8192;
    private static final int COMPRESSION_NONE = 0;
    private static final int COMPRESSION_GZIP = 1;
    private static final long DEFAULT_MAX_CONTENT_BYTES = 128L * 1024 * 1024;

    private final LargeSegmentHttpClient _httpClient;
    private final Clock _clock;
    private final long _maxContentBytes;

    /** Creates a client with the Phase 1 in-memory content limit; a missing HTTP client fails downloads. */
    public LargeSegmentContentClient(LargeSegmentHttpClient httpClient) {
        this(httpClient, Clock.systemUTC(), DEFAULT_MAX_CONTENT_BYTES);
    }

    LargeSegmentContentClient(LargeSegmentHttpClient httpClient, Clock clock) {
        this(httpClient, clock, DEFAULT_MAX_CONTENT_BYTES);
    }

    LargeSegmentContentClient(LargeSegmentHttpClient httpClient, Clock clock, long maxContentBytes) {
        _httpClient = httpClient;
        _clock = Objects.requireNonNull(clock, "clock");
        if (maxContentBytes <= 0) {
            throw new IllegalArgumentException("maxContentBytes must be positive");
        }
        _maxContentBytes = maxContentBytes;
    }

    /** Enforces declared sizes and applies the Phase 1 in-memory limit to every download. */
    public LargeSegmentContentResult download(LargeSegmentDefinitionV2.File file) {
        return download(file, () -> false);
    }

    /** Enforces declared sizes and content limits, returning cancellation callback failures as cancellation. */
    public LargeSegmentContentResult download(LargeSegmentDefinitionV2.File file, BooleanSupplier cancelled) {
        if (file == null) {
            return new LargeSegmentContentResult.Failure("invalid_url", null, null);
        }
        if (cancelled == null || isCancelled(cancelled)) {
            return new LargeSegmentContentResult.Cancelled();
        }
        final URI target;
        try {
            target = URI.create(file.url);
            String scheme = target.getScheme();
            int port = target.getPort();
            boolean secureOrLoopback = "https".equalsIgnoreCase(scheme)
                    || ("http".equalsIgnoreCase(scheme) && isLoopback(target.getHost()));
            if (!target.isAbsolute() || target.getHost() == null || port < -1 || port > 65535
                    || !secureOrLoopback) {
                return new LargeSegmentContentResult.Failure("invalid_url", null, null);
            }
        } catch (RuntimeException e) {
            return new LargeSegmentContentResult.Failure("invalid_url", null, e);
        }
        if (file.compression != COMPRESSION_NONE && file.compression != COMPRESSION_GZIP) {
            return new LargeSegmentContentResult.Failure(FORMAT_MISMATCH, null, null);
        }
        if (file.compression != COMPRESSION_NONE && (file.hash == null || file.hash.isEmpty())) {
            return new LargeSegmentContentResult.Failure(LargeSegmentDefinitionV2.DTO_MALFORMED, null, null);
        }
        boolean sizePresent = hasDeclaredSize(file);
        if (sizePresent && (file.size < 0 || file.size > Integer.MAX_VALUE)) {
            return new LargeSegmentContentResult.Failure(SIZE_MISMATCH, null, null);
        }
        if (sizePresent && file.size > _maxContentBytes) {
            return new LargeSegmentContentResult.CapacityExceeded(file.size, _maxContentBytes);
        }
        if (_httpClient == null) {
            return new LargeSegmentContentResult.Failure("http_client_missing", null, null);
        }
        long sizeLimit = sizePresent ? file.size : _maxContentBytes;
        try (LargeSegmentHttpResponse response = _httpClient.get(target)) {
            if (response.statusCode() != HttpStatus.SC_OK) {
                return new LargeSegmentContentResult.Failure(
                        "http_" + response.statusCode(), response.statusCode(), null);
            }

            MessageDigest digest = newSha256();
            InputStream body = response.body();
            List<byte[]> contentChunks = new ArrayList<>();
            byte[] gzipPrefix = new byte[2];
            int gzipPrefixSize = 0;
            byte[] currentChunk = new byte[BUFFER_SIZE];
            int currentChunkSize = 0;
            long actualSize = 0;
            while (true) {
                if (isCancelled(cancelled)) {
                    return new LargeSegmentContentResult.Cancelled();
                }
                int read = body.read(currentChunk, currentChunkSize, BUFFER_SIZE - currentChunkSize);
                if (read < 0) {
                    break;
                }
                actualSize += read;
                if (actualSize > sizeLimit) {
                    return sizePresent
                            ? new LargeSegmentContentResult.Failure(SIZE_MISMATCH, null, null)
                            : new LargeSegmentContentResult.CapacityExceeded(actualSize, _maxContentBytes);
                }
                if (read == 0) {
                    continue;
                }
                if (gzipPrefixSize < gzipPrefix.length) {
                    int prefixBytes = Math.min(gzipPrefix.length - gzipPrefixSize, read);
                    System.arraycopy(currentChunk, currentChunkSize, gzipPrefix, gzipPrefixSize, prefixBytes);
                    gzipPrefixSize += prefixBytes;
                }
                digest.update(currentChunk, currentChunkSize, read);
                currentChunkSize += read;
                if (currentChunkSize == BUFFER_SIZE) {
                    contentChunks.add(currentChunk);
                    currentChunk = new byte[BUFFER_SIZE];
                    currentChunkSize = 0;
                }
            }
            if (currentChunkSize > 0) {
                contentChunks.add(Arrays.copyOf(currentChunk, currentChunkSize));
            }

            if (sizePresent && actualSize != file.size) {
                return new LargeSegmentContentResult.Failure(SIZE_MISMATCH, null, null);
            }
            boolean preRollout = file.compression == COMPRESSION_NONE && file.hash == null;
            if (!preRollout) {
                String actualHash = Base64.getEncoder().encodeToString(digest.digest());
                if (!actualHash.equals(file.hash)) {
                    return new LargeSegmentContentResult.Failure(HASH_MISMATCH, null, null);
                }
                boolean gzipMagic = gzipPrefixSize == gzipPrefix.length
                        && gzipPrefix[0] == (byte) 0x1f
                        && gzipPrefix[1] == (byte) 0x8b;
                if ((file.compression == COMPRESSION_GZIP) != gzipMagic) {
                    return new LargeSegmentContentResult.Failure(FORMAT_MISMATCH, null, null);
                }
            }

            try {
                InputStream stream = newContentStream(contentChunks);
                if (file.compression == COMPRESSION_GZIP) {
                    try (InputStream validation = new GZIPInputStream(stream)) {
                        byte[] discard = new byte[BUFFER_SIZE];
                        while (validation.read(discard) != -1) {
                            // Validate the complete gzip stream without retaining decompressed content.
                        }
                    }
                    stream = new GZIPInputStream(newContentStream(contentChunks));
                }
                return new LargeSegmentContentResult.Success(stream, contentChunks.size());
            } catch (EOFException e) {
                return new LargeSegmentContentResult.RetryableError("network", null, null, e);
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
        } catch (RuntimeException e) {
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
            case HttpStatus.SC_UNAUTHORIZED:
                return new LargeSegmentContentResult.Failure("http_401", status, error);
            default:
                if (LargeSegmentRetry.isRetryableStatus(status)) {
                    return retryableHttpError(error);
                }
                return new LargeSegmentContentResult.Failure("http_" + status, status, error);
        }
    }

    private LargeSegmentContentResult.RetryableError retryableHttpError(LargeSegmentHttpException error) {
        return new LargeSegmentContentResult.RetryableError("http_" + error.statusCode(), error.statusCode(),
                LargeSegmentRetry.parseRetryAfter(error.retryAfter(), _clock), error);
    }


    private static boolean hasDeclaredSize(LargeSegmentDefinitionV2.File file) {
        return !(file instanceof LargeSegmentContentFile) || ((LargeSegmentContentFile) file).sizePresent();
    }

    private static InputStream newContentStream(List<byte[]> contentChunks) {
        List<InputStream> streams = new ArrayList<>(contentChunks.size());
        for (byte[] chunk : contentChunks) {
            streams.add(new ByteArrayInputStream(chunk));
        }
        return new SequenceInputStream(Collections.enumeration(streams));
    }

    private static boolean isLoopback(String host) {
        if ("localhost".equalsIgnoreCase(host)) {
            return true;
        }
        String address = host != null && host.startsWith("[") && host.endsWith("]")
                ? host.substring(1, host.length() - 1)
                : host;
        try {
            return InetAddresses.forString(address).isLoopbackAddress();
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean isCancelled(BooleanSupplier cancelled) {
        try {
            return cancelled.getAsBoolean();
        } catch (Throwable e) {
            LOG.warn("Large segment content download cancelled because the cancellation callback failed: {}",
                    e.getClass().getSimpleName(), e);
            return true;
        }
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}
