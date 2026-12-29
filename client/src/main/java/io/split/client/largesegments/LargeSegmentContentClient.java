package io.split.client.largesegments;

import com.google.common.net.InetAddresses;
import io.split.auth.AuthError;
import io.split.client.dtos.LargeSegmentDefinitionV2;
import org.apache.hc.core5.http.HttpStatus;
import org.apache.hc.core5.net.URIBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.io.SequenceInputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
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
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;
import java.util.zip.ZipException;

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
    /** Default maximum undeclared content size for bounded downloads (128 MiB). */
    public static final long DEFAULT_MAX_CONTENT_BYTES = 128L * 1024 * 1024;
    private static final String SDK_URL_PLACEHOLDER = "{{SDK_URL}}";

    private final LargeSegmentHttpClient _httpClient;
    private final Clock _clock;
    private final long _maxContentBytes;
    private final String _sdkURL;

    /** Creates a client for absolute content URLs; templates require the configured-root constructor. */
    public LargeSegmentContentClient(LargeSegmentHttpClient httpClient) {
        this(httpClient, null, Clock.systemUTC(), DEFAULT_MAX_CONTENT_BYTES);
    }

    /** Creates a client that resolves content templates against the configured SDK root. */
    public LargeSegmentContentClient(LargeSegmentHttpClient httpClient, URI rootTarget) {
        this(httpClient, rootTarget, Clock.systemUTC(), DEFAULT_MAX_CONTENT_BYTES);
    }

    LargeSegmentContentClient(LargeSegmentHttpClient httpClient, Clock clock) {
        this(httpClient, null, clock, DEFAULT_MAX_CONTENT_BYTES);
    }

    LargeSegmentContentClient(LargeSegmentHttpClient httpClient, Clock clock, long maxContentBytes) {
        this(httpClient, null, clock, maxContentBytes);
    }

    private LargeSegmentContentClient(LargeSegmentHttpClient httpClient, URI rootTarget, Clock clock,
                                      long maxContentBytes) {
        _httpClient = httpClient;
        _clock = Objects.requireNonNull(clock, "clock");
        if (maxContentBytes <= 0) {
            throw new IllegalArgumentException("maxContentBytes must be positive");
        }
        _maxContentBytes = maxContentBytes;
        if (rootTarget == null) {
            _sdkURL = null;
            return;
        }
        try {
            URIBuilder sdkURL = new URIBuilder(rootTarget);
            List<String> pathSegments = new ArrayList<>(sdkURL.getPathSegments());
            pathSegments.removeIf(String::isEmpty);
            pathSegments.add("api");
            sdkURL.setPathSegments(pathSegments);
            _sdkURL = sdkURL.build().toString();
        } catch (Exception e) {
            throw new IllegalArgumentException("invalid SDK root", e);
        }
    }

    /** Enforces declared sizes and applies the Phase 1 in-memory limit to every download. */
    public LargeSegmentContentResult download(LargeSegmentDefinitionV2.File file) {
        return download(file, () -> false);
    }

    /** Enforces declared sizes and content limits, returning cancellation callback failures as cancellation. */
    public LargeSegmentContentResult download(LargeSegmentDefinitionV2.File file, BooleanSupplier cancelled) {
        return downloadInternal(file, cancelled, null);
    }

    /** Streams verified content into the supplied temporary directory instead of retaining it in memory. */
    public LargeSegmentContentResult downloadToDirectory(LargeSegmentDefinitionV2.File file, BooleanSupplier cancelled,
                                                         Path temporaryDirectory) {
        if (temporaryDirectory == null) {
            return new LargeSegmentContentResult.Failure("invalid_temp_directory", null, null);
        }
        try {
            if (!Files.isDirectory(temporaryDirectory)) {
                return new LargeSegmentContentResult.Failure("invalid_temp_directory", null, null);
            }
            try (java.util.stream.Stream<Path> entries = Files.list(temporaryDirectory)) {
                if (entries.findAny().isPresent()) {
                    return new LargeSegmentContentResult.Failure("invalid_temp_directory", null, null);
                }
            }
        } catch (IOException | SecurityException e) {
            return new LargeSegmentContentResult.Failure("invalid_temp_directory", null, e);
        }
        return downloadInternal(file, cancelled, temporaryDirectory);
    }

    private LargeSegmentContentResult downloadInternal(LargeSegmentDefinitionV2.File file, BooleanSupplier cancelled,
                                                       Path temporaryDirectory) {
        boolean fileMode = temporaryDirectory != null;
        boolean retainTemporary = false;
        LargeSegmentContentResult.Success success = null;
        try {
        if (file == null) {
            return new LargeSegmentContentResult.Failure("invalid_url", null, null);
        }
        if (cancelled == null || isCancelled(cancelled)) {
            return new LargeSegmentContentResult.Cancelled();
        }
        final ResolvedTarget resolved;
        final URI target;
        try {
            resolved = resolveTarget(file.url, _sdkURL);
            target = resolved.uri;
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
        if (sizePresent && (file.size < 0 || (!fileMode && file.size > Integer.MAX_VALUE))) {
            return new LargeSegmentContentResult.Failure(SIZE_MISMATCH, null, null);
        }
        if (!fileMode && sizePresent && file.size > _maxContentBytes) {
            return new LargeSegmentContentResult.CapacityExceeded(file.size, _maxContentBytes);
        }
        if (_httpClient == null) {
            return new LargeSegmentContentResult.Failure("http_client_missing", null, null);
        }
        long sizeLimit = sizePresent ? file.size : _maxContentBytes;
        {
        try (LargeSegmentHttpResponse response = _httpClient.get(target, resolved.authenticated)) {
            if (response.statusCode() != HttpStatus.SC_OK) {
                return new LargeSegmentContentResult.Failure(
                        "http_" + response.statusCode(), response.statusCode(), null);
            }

            MessageDigest digest = newSha256();
            Path contentFile = fileMode ? temporaryDirectory.resolve("content.bin") : null;
            if (fileMode) {
                createLocalDirectories(temporaryDirectory);
            }
            List<byte[]> contentChunks = new ArrayList<>();
            byte[] gzipPrefix = new byte[2];
            int gzipPrefixSize = 0;
            long actualSize = 0;
            try (OutputStream output = fileMode ? newLocalOutput(contentFile) : null) {
                InputStream body = response.body();
                byte[] currentChunk = new byte[BUFFER_SIZE];
                int currentChunkSize = 0;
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
                    if (fileMode) {
                        output.write(currentChunk, currentChunkSize, read);
                    }
                    currentChunkSize += read;
                    if (currentChunkSize == BUFFER_SIZE) {
                        if (!fileMode) {
                            contentChunks.add(currentChunk);
                        }
                        currentChunk = new byte[BUFFER_SIZE];
                        currentChunkSize = 0;
                    }
                }
                if (!fileMode && currentChunkSize > 0) {
                    contentChunks.add(Arrays.copyOf(currentChunk, currentChunkSize));
                }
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
                InputStream stream = fileMode ? newLocalInput(contentFile) : newContentStream(contentChunks);
                try {
                    if (file.compression == COMPRESSION_GZIP) {
                        validateGzip(fileMode ? newLocalInput(contentFile) : newContentStream(contentChunks));
                        stream = new GZIPInputStream(stream);
                    }
                    if (fileMode) {
                        stream = new DeleteOnCloseInputStream(stream, temporaryDirectory);
                    }
                    success = new LargeSegmentContentResult.Success(stream, contentChunks.size());
                } catch (IOException | RuntimeException e) {
                    if (fileMode) {
                        try {
                            stream.close();
                        } catch (IOException closeFailure) {
                            e.addSuppressed(closeFailure);
                        }
                    }
                    throw e;
                }
            } catch (LocalContentException e) {
                return localFailure(e);
            } catch (EOFException e) {
                return new LargeSegmentContentResult.RetryableError("network", null, null, e);
            } catch (IOException e) {
                return new LargeSegmentContentResult.Failure(FORMAT_MISMATCH, null, e);
            }
        } catch (LocalContentException e) {
            return localFailure(e);
        } catch (LargeSegmentHttpException e) {
            return fromHttpError(e);
        } catch (AuthError e) {
            return e.retryable()
                    ? new LargeSegmentContentResult.RetryableError(e.reason(), null, null, e)
                    : new LargeSegmentContentResult.Failure(e.reason(), null, e);
        } catch (IOException e) {
            return new LargeSegmentContentResult.RetryableError("network", null, null, e);
        } catch (SecurityException e) {
            return fileMode ? new LargeSegmentContentResult.Failure("local_io", null, e)
                    : new LargeSegmentContentResult.RetryableError("network", null, null, e);
        } catch (RuntimeException e) {
            return new LargeSegmentContentResult.RetryableError("network", null, null, e);
        }
        retainTemporary = fileMode;
        return success;
        }
        } finally {
            if (fileMode && !retainTemporary) {
                if (success != null) {
                    try (InputStream ignored = success.decompressingStream()) {
                        // The temporary stream owns cleanup of its downloaded file.
                    } catch (IOException e) {
                        LOG.debug("Unable to close a temporary large segment stream after download failure", e);
                    }
                } else {
                    deleteTemporaryDirectory(temporaryDirectory);
                }
            }
        }
    }

    static final class LocalContentException extends IOException {
        LocalContentException(Throwable cause) {
            super(cause);
        }
    }

    static final class LocalInputStream extends FilterInputStream {
        LocalInputStream(InputStream input) {
            super(input);
        }

        @Override
        public int read() throws IOException {
            try {
                return super.read();
            } catch (IOException e) {
                throw new LocalContentException(e);
            }
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            try {
                return super.read(buffer, offset, length);
            } catch (IOException e) {
                throw new LocalContentException(e);
            }
        }

        @Override
        public void close() throws IOException {
            try {
                super.close();
            } catch (IOException e) {
                throw new LocalContentException(e);
            }
        }
    }

    static final class LocalOutputStream extends FilterOutputStream {
        LocalOutputStream(OutputStream output) {
            super(output);
        }

        @Override
        public void write(int value) throws IOException {
            try {
                out.write(value);
            } catch (IOException e) {
                throw new LocalContentException(e);
            }
        }

        @Override
        public void write(byte[] buffer, int offset, int length) throws IOException {
            try {
                out.write(buffer, offset, length);
            } catch (IOException e) {
                throw new LocalContentException(e);
            }
        }

        @Override
        public void close() throws IOException {
            try {
                super.close();
            } catch (IOException e) {
                throw new LocalContentException(e);
            }
        }
    }

    static void createLocalDirectories(Path directory) throws LocalContentException {
        try {
            Files.createDirectories(directory);
        } catch (IOException | SecurityException e) {
            throw new LocalContentException(e);
        }
    }

    static InputStream newLocalInput(Path file) throws LocalContentException {
        try {
            return new LocalInputStream(Files.newInputStream(file));
        } catch (IOException | SecurityException e) {
            throw new LocalContentException(e);
        }
    }

    static OutputStream newLocalOutput(Path file) throws LocalContentException {
        try {
            return new LocalOutputStream(Files.newOutputStream(file));
        } catch (IOException | SecurityException e) {
            throw new LocalContentException(e);
        }
    }

    static LargeSegmentContentResult.Failure localFailure(IOException error) {
        return new LargeSegmentContentResult.Failure(isDiskFull(error) ? "disk_full" : "local_io", null, error);
    }

    static boolean isDiskFull(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            String reason = current instanceof java.nio.file.FileSystemException
                    ? ((java.nio.file.FileSystemException) current).getReason() : current.getMessage();
            if (reason != null) {
                String normalized = reason.toLowerCase(java.util.Locale.ROOT);
                if (normalized.contains("enospc") || normalized.contains("no space")
                        || normalized.contains("disk full")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static final class DeleteOnCloseInputStream extends FilterInputStream {
        private final Path _directory;

        private DeleteOnCloseInputStream(InputStream input, Path directory) {
            super(input);
            _directory = directory;
        }

        @Override
        public void close() throws IOException {
            try {
                super.close();
            } finally {
                deleteTemporaryDirectory(_directory);
            }
        }
    }

    private static void deleteTemporaryDirectory(Path directory) {
        try {
            Files.deleteIfExists(directory.resolve("content.bin"));
            Files.deleteIfExists(directory);
        } catch (IOException | SecurityException e) {
            LOG.warn("Unable to clean temporary large-segment content in {} ({})",
                    directory, e.getClass().getSimpleName());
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

    private static void validateGzip(InputStream source) throws IOException {
        try (PushbackInputStream input = new PushbackInputStream(source, BUFFER_SIZE)) {
            boolean memberRead = false;
            while (true) {
                int first = input.read();
                if (first < 0) {
                    if (memberRead) {
                        return;
                    }
                    throw new EOFException("Truncated gzip member magic");
                }
                int second = input.read();
                if (second < 0) {
                    if (memberRead) {
                        throw new ZipException("Trailing data after gzip member");
                    }
                    throw new EOFException("Truncated gzip member magic");
                }
                if (first != 0x1f || second != 0x8b) {
                    throw new ZipException("Trailing data after gzip member");
                }
                memberRead = true;
                readGzipHeader(input);
                inflateMember(input);
            }
        }
    }

    private static void readGzipHeader(InputStream input) throws IOException {
        CRC32 headerCrc = new CRC32();
        headerCrc.update(0x1f);
        headerCrc.update(0x8b);
        int method = readHeaderByte(input, headerCrc, "Truncated gzip member header");
        if (method != 8) {
            throw new ZipException("Invalid gzip header");
        }
        int flags = readHeaderByte(input, headerCrc, "Truncated gzip member header");
        if ((flags & 0xe0) != 0) {
            throw new ZipException("Invalid gzip header");
        }
        readHeaderBytes(input, headerCrc, 6, "Truncated gzip member header");
        if ((flags & 4) != 0) {
            byte[] lengthBytes = readHeaderBytes(input, headerCrc, 2, "Truncated gzip optional header");
            int length = (lengthBytes[0] & 0xff) | ((lengthBytes[1] & 0xff) << 8);
            skipHeaderBytes(input, headerCrc, length, "Truncated gzip optional header");
        }
        if ((flags & 8) != 0) {
            skipZeroTerminatedHeader(input, headerCrc, "Truncated gzip optional header");
        }
        if ((flags & 16) != 0) {
            skipZeroTerminatedHeader(input, headerCrc, "Truncated gzip optional header");
        }
        if ((flags & 2) != 0) {
            int expectedCrc = readLittleEndianShort(input);
            if ((headerCrc.getValue() & 0xffffL) != expectedCrc) {
                throw new ZipException("Gzip header CRC mismatch");
            }
        }
    }

    private static void inflateMember(PushbackInputStream input) throws IOException {
        Inflater inflater = new Inflater(true);
        CRC32 crc = new CRC32();
        byte[] compressed = new byte[BUFFER_SIZE];
        byte[] output = new byte[BUFFER_SIZE];
        int compressedCount = 0;
        long size = 0;
        try {
            while (!inflater.finished()) {
                if (inflater.needsDictionary()) {
                    throw new ZipException("Gzip deflate stream requires a dictionary");
                }
                if (inflater.needsInput()) {
                    compressedCount = input.read(compressed);
                    if (compressedCount < 0) {
                        throw new EOFException("Truncated gzip deflate data");
                    }
                    inflater.setInput(compressed, 0, compressedCount);
                }
                int produced = inflater.inflate(output);
                if (produced > 0) {
                    crc.update(output, 0, produced);
                    size = (size + produced) & 0xffffffffL;
                } else if (!inflater.finished() && !inflater.needsInput() && !inflater.needsDictionary()) {
                    throw new ZipException("Gzip deflate stream made no progress");
                }
            }
            int remaining = inflater.getRemaining();
            if (remaining > 0) {
                input.unread(compressed, compressedCount - remaining, remaining);
            }
        } catch (DataFormatException e) {
            ZipException failure = new ZipException("Invalid gzip deflate stream");
            failure.initCause(e);
            throw failure;
        } finally {
            inflater.end();
        }
        long expectedCrc = readLittleEndianInt(input);
        long expectedSize = readLittleEndianInt(input);
        if (crc.getValue() != expectedCrc || size != expectedSize) {
            throw new ZipException("Gzip trailer mismatch");
        }
    }

    private static int readHeaderByte(InputStream input, CRC32 crc, String eofMessage) throws IOException {
        int value = input.read();
        if (value < 0) {
            throw new EOFException(eofMessage);
        }
        crc.update(value);
        return value;
    }

    private static byte[] readHeaderBytes(InputStream input, CRC32 crc, int count, String eofMessage)
            throws IOException {
        byte[] bytes = new byte[count];
        readFully(input, bytes, 0, count, eofMessage);
        crc.update(bytes, 0, count);
        return bytes;
    }

    private static void skipHeaderBytes(InputStream input, CRC32 crc, int count, String eofMessage)
            throws IOException {
        int remaining = count;
        while (remaining > 0) {
            byte[] bytes = readHeaderBytes(input, crc, Math.min(BUFFER_SIZE, remaining), eofMessage);
            remaining -= bytes.length;
        }
    }

    private static void skipZeroTerminatedHeader(InputStream input, CRC32 crc, String eofMessage) throws IOException {
        while (readHeaderByte(input, crc, eofMessage) != 0) {
            // Optional header fields are bounded by the already-buffered wire content.
        }
    }

    private static int readLittleEndianShort(InputStream input) throws IOException {
        byte[] bytes = new byte[2];
        readFully(input, bytes, 0, bytes.length, "Truncated gzip optional header");
        return (bytes[0] & 0xff) | ((bytes[1] & 0xff) << 8);
    }

    private static long readLittleEndianInt(InputStream input) throws IOException {
        byte[] bytes = new byte[4];
        readFully(input, bytes, 0, bytes.length, "Truncated gzip trailer");
        return (bytes[0] & 0xffL) | ((bytes[1] & 0xffL) << 8)
                | ((bytes[2] & 0xffL) << 16) | ((bytes[3] & 0xffL) << 24);
    }

    private static void readFully(InputStream input, byte[] buffer, int offset, int length, String eofMessage)
            throws IOException {
        int position = offset;
        int remaining = length;
        while (remaining > 0) {
            int read = input.read(buffer, position, remaining);
            if (read < 0) {
                throw new EOFException(eofMessage);
            }
            position += read;
            remaining -= read;
        }
    }

    private static InputStream newContentStream(List<byte[]> contentChunks) {
        List<InputStream> streams = new ArrayList<>(contentChunks.size());
        for (byte[] chunk : contentChunks) {
            streams.add(new ByteArrayInputStream(chunk));
        }
        return new SequenceInputStream(Collections.enumeration(streams));
    }

    private static ResolvedTarget resolveTarget(String template, String sdkURL) {
        String placeholderPrefix = SDK_URL_PLACEHOLDER + "/";
        if (template.startsWith(placeholderPrefix)) {
            if (sdkURL == null) {
                throw new IllegalArgumentException("SDK root is required for URL templates");
            }
            String rest = template.substring(placeholderPrefix.length());
            if (rest.contains("{{")) {
                throw new IllegalArgumentException("invalid large segment URL template");
            }
            String base = sdkURL;
            while (base.endsWith("/")) {
                base = base.substring(0, base.length() - 1);
            }
            if (!isAbsoluteHttp(URI.create(base))) {
                throw new IllegalArgumentException("SDK URL is not an absolute HTTP URL");
            }
            return new ResolvedTarget(URI.create(base + "/" + rest), true);
        }
        if (template.contains("{{")) {
            throw new IllegalArgumentException("invalid large segment URL template");
        }
        URI target = URI.create(template);
        if (!isAbsoluteHttp(target)) {
            throw new IllegalArgumentException("content URL is not an absolute HTTP URL");
        }
        boolean authenticated = sdkURL != null && isSameOrigin(target, URI.create(sdkURL));
        return new ResolvedTarget(target, authenticated);
    }

    private static boolean isSameOrigin(URI target, URI sdkURL) {
        return target.getScheme().equalsIgnoreCase(sdkURL.getScheme())
                && target.getHost().equalsIgnoreCase(sdkURL.getHost())
                && effectivePort(target) == effectivePort(sdkURL);
    }

    private static int effectivePort(URI target) {
        if (target.getPort() != -1) {
            return target.getPort();
        }
        return "https".equalsIgnoreCase(target.getScheme()) ? 443 : 80;
    }

    private static boolean isAbsoluteHttp(URI target) {
        return target.isAbsolute() && target.getHost() != null
                && ("http".equalsIgnoreCase(target.getScheme()) || "https".equalsIgnoreCase(target.getScheme()));
    }

    private static final class ResolvedTarget {
        private final URI uri;
        private final boolean authenticated;

        private ResolvedTarget(URI uri, boolean authenticated) {
            this.uri = uri;
            this.authenticated = authenticated;
        }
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
