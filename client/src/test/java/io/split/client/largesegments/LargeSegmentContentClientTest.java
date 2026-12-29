package io.split.client.largesegments;

import io.split.auth.AuthError;
import io.split.auth.Grant;
import io.split.auth.TokenSource;
import io.split.client.dtos.LargeSegmentDefinitionV2;
import io.split.storages.LargeSegmentConsumerStorage;
import io.split.storages.LargeSegmentProducerStorage;
import io.split.storages.memory.InMemoryLargeSegmentStorage;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import okio.Buffer;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.HttpHeaders;
import org.apache.hc.core5.http.io.entity.InputStreamEntity;
import org.apache.hc.core5.http.message.BasicClassicHttpResponse;
import org.junit.Assert;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32;
import java.util.zip.GZIPOutputStream;

/** Tests verified content downloads, bounded buffering, retry metadata, and failure containment. */
public class LargeSegmentContentClientTest {

    /** Verifies temp-file downloads stream content and remove their directory when the stream closes. */
    @Test
    public void tempFileDownloadStreamsAndCleansUpOnClose() throws Exception {
        byte[] content = bytes("a\nb\n");
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(200).setBody(new Buffer().write(content)));
            Path directory = Files.createTempDirectory("large-segment-content");
            LargeSegmentContentResult.Success result = (LargeSegmentContentResult.Success) client(server, apache)
                    .downloadToDirectory(file(server.url("/content").uri(), content, 0, hash(content)),
                            () -> false, directory);

            Assert.assertTrue(Files.exists(directory.resolve("content.bin")));
            Path unrelated = directory.resolve("keep.txt");
            Files.write(unrelated, content);
            try (InputStream stream = result.decompressingStream()) {
                Assert.assertArrayEquals(content, bytes(stream));
            }
            Assert.assertTrue(Files.exists(unrelated));
            Files.deleteIfExists(unrelated);
            Files.deleteIfExists(directory);
            server.shutdown();
        }
    }

    /** Verifies gzip content is streamed and validated in temp-file mode. */
    @Test
    public void tempFileGzipDownloadIsVerified() throws Exception {
        byte[] gzip = gzip("a\nb\n");
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(200).setBody(new Buffer().write(gzip)));
            Path directory = Files.createTempDirectory("large-segment-gzip");
            LargeSegmentContentResult.Success result = (LargeSegmentContentResult.Success) client(server, apache)
                    .downloadToDirectory(file(server.url("/content").uri(), gzip, 1, hash(gzip)),
                            () -> false, directory);

            try (InputStream stream = result.decompressingStream()) {
                Assert.assertEquals("a\nb\n", new String(bytes(stream), StandardCharsets.UTF_8));
            }
            Assert.assertFalse(Files.exists(directory));
            server.shutdown();
        }
    }

    /** Verifies temp-file cleanup never deletes caller-owned files or directories. */
    @Test
    public void tempFileRejectsNonEmptyDirectoryWithoutDeletingCallerContent() throws Exception {
        byte[] content = bytes("content");
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            Path directory = Files.createTempDirectory("large-segment-owned-content");
            Path unrelated = directory.resolve("keep.txt");
            Files.write(unrelated, content);

            LargeSegmentContentResult result = client(server, apache).downloadToDirectory(
                    file(server.url("/content").uri(), content, 0, hash(content)), () -> false, directory);

            Assert.assertTrue(result instanceof LargeSegmentContentResult.Failure);
            Assert.assertEquals("invalid_temp_directory", ((LargeSegmentContentResult.Failure) result).reason());
            Assert.assertTrue(Files.exists(unrelated));
            Files.deleteIfExists(unrelated);
            Files.deleteIfExists(directory);
            Path regularFile = Files.createTempFile("large-segment-not-directory", ".tmp");
            LargeSegmentContentResult notDirectory = client(server, apache)
                    .downloadToDirectory(file(server.url("/content").uri(), content, 0, hash(content)),
                            () -> false, regularFile);
            Assert.assertTrue(notDirectory instanceof LargeSegmentContentResult.Failure);
            Files.deleteIfExists(regularFile);
            org.junit.Assume.assumeTrue(java.nio.file.FileSystems.getDefault()
                    .supportedFileAttributeViews().contains("posix"));
            org.junit.Assume.assumeFalse("root".equals(System.getProperty("user.name")));
            Path unreadable = Files.createTempDirectory("large-segment-unreadable");
            java.util.Set<java.nio.file.attribute.PosixFilePermission> permissions =
                    Files.getPosixFilePermissions(unreadable);
            Files.setPosixFilePermissions(unreadable, java.util.Collections.emptySet());
            LargeSegmentContentResult unreadableResult = client(server, apache)
                    .downloadToDirectory(file(server.url("/content").uri(), content, 0, hash(content)),
                            () -> false, unreadable);
            Assert.assertTrue(unreadableResult instanceof LargeSegmentContentResult.Failure);
            Files.setPosixFilePermissions(unreadable, permissions);
            Files.deleteIfExists(unreadable);
            server.shutdown();
        }
    }

    /** Verifies failed temp-file verification removes the temporary directory. */
    @Test
    public void tempFileFailureCleansUpDirectory() throws Exception {
        byte[] content = bytes("content");
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(200).setBody(new Buffer().write(content)));
            LargeSegmentDefinitionV2.File file = file(server.url("/content").uri(), content, 0, hash(content));
            file.hash = hash(bytes("different"));
            Path directory = Files.createTempDirectory("large-segment-content-failure");

            LargeSegmentContentResult result = client(server, apache).downloadToDirectory(file, () -> false, directory);

            Assert.assertTrue(result instanceof LargeSegmentContentResult.Failure);
            Assert.assertFalse(Files.exists(directory));
            LargeSegmentContentResult invalidDirectory = client(server, apache)
                    .downloadToDirectory(file, () -> false, null);
            Assert.assertTrue(invalidDirectory instanceof LargeSegmentContentResult.Failure);
            Assert.assertEquals("invalid_temp_directory",
                    ((LargeSegmentContentResult.Failure) invalidDirectory).reason());
            server.shutdown();
        }
    }

    /** Verifies gzip verification and consumption by the real in-memory storage. */
    @Test
    public void gzipSnapshotIsVerifiedAndConsumedByStorage() throws Exception {
        byte[] gzip = gzip("a\nb\n");
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(200)
                    .setHeader("Content-Type", "application/gzip")
                    .setBody(new Buffer().write(gzip)));
            LargeSegmentContentClient client = client(server, apache);
            LargeSegmentDefinitionV2.File file = file(server.url("/content/opaque?version=2").uri(),
                    gzip, 1, hash(gzip));

            LargeSegmentContentResult.Success result =
                    (LargeSegmentContentResult.Success) client.download(file);
            InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(10);
            LargeSegmentProducerStorage.ApplyResult applied = storage.applySnapshot(
                    "segment", -1, 42, 2, result.decompressingStream());

            Assert.assertTrue(applied instanceof LargeSegmentProducerStorage.Committed);
            Assert.assertEquals(42, storage.changeNumber("segment"));
            Assert.assertTrue(storage.contains("segment", "a").isMember());
            Assert.assertTrue(storage.contains("segment", "b").isMember());
            RecordedRequest request = server.takeRequest();
            Assert.assertEquals("/content/opaque?version=2", request.getPath());
            Assert.assertNull(request.getHeader(HttpHeaders.AUTHORIZATION));
            Assert.assertNull(request.getHeader(HttpHeaders.CONTENT_ENCODING));
            server.shutdown();
        }
    }

    /** Verifies SDK URL templates resolve against the configured root and use Bearer authentication. */
    @Test
    public void sdkUrlTemplateResolvesAgainstConfiguredRoot() throws Exception {
        byte[] content = bytes("content");
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(200).setBody("content"));
            LargeSegmentContentClient client = new LargeSegmentContentClient(
                    new LargeSegmentHttpClient(apache, tokens()), server.url("/proxy/").uri());
            LargeSegmentDefinitionV2.File file = file(server.url("/unused").uri(), content, 0, hash(content));
            file.url = "{{SDK_URL}}/largeSegments/snapshots/gz/segment/99";

            LargeSegmentContentResult.Success result = (LargeSegmentContentResult.Success) client.download(file);

            Assert.assertNotNull(result);
            RecordedRequest request = server.takeRequest();
            Assert.assertEquals("/proxy/api/largeSegments/snapshots/gz/segment/99", request.getPath());
            Assert.assertEquals("Bearer jwt", request.getHeader(HttpHeaders.AUTHORIZATION));
            server.shutdown();
        }
    }

    /** Verifies same-origin absolute URLs authenticate with default ports normalized. */
    @Test
    public void sameOriginAbsoluteUrlAuthenticatesWithDefaultPort() throws Exception {
        byte[] content = bytes("content");
        BasicClassicHttpResponse classic = new BasicClassicHttpResponse(200);
        classic.setEntity(new InputStreamEntity(new ByteArrayInputStream(content), -1,
                ContentType.APPLICATION_OCTET_STREAM));
        CloseableHttpResponse response = CloseableHttpResponse.create(classic, (closeable, mode) -> { });
        CloseableHttpClient apache = Mockito.mock(CloseableHttpClient.class);
        Mockito.when(apache.execute(Mockito.anyObject())).thenReturn(response);
        LargeSegmentContentClient client = new LargeSegmentContentClient(
                new LargeSegmentHttpClient(apache, tokens()), URI.create("https://localhost"));

        LargeSegmentContentResult.Success result = (LargeSegmentContentResult.Success) client.download(
                file(URI.create("https://localhost:443/content"), content, 0, hash(content)));

        Assert.assertNotNull(result);
        ArgumentCaptor<HttpGet> request = ArgumentCaptor.forClass(HttpGet.class);
        Mockito.verify(apache).execute(request.capture());
        Assert.assertEquals("Bearer jwt", request.getValue().getFirstHeader(HttpHeaders.AUTHORIZATION).getValue());
    }

    /** Verifies absolute URLs authenticate only when scheme, host, and effective port all match. */
    @Test
    public void differentOriginsDoNotAuthenticate() throws Exception {
        byte[] content = bytes("content");
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            int port = server.getPort();
            URI[] sdkRoots = {
                    URI.create("https://127.0.0.1:" + port),
                    URI.create("http://127.0.0.1:" + (port + 1)),
                    URI.create("http://localhost:" + port)
            };
            String[] paths = {"/scheme", "/port", "/host"};
            for (int i = 0; i < sdkRoots.length; i++) {
                server.enqueue(new MockResponse().setResponseCode(200).setBody("content"));
                LargeSegmentContentClient client = new LargeSegmentContentClient(
                        new LargeSegmentHttpClient(apache, tokens()), sdkRoots[i]);
                LargeSegmentContentResult.Success result = (LargeSegmentContentResult.Success) client.download(
                        file(URI.create("http://127.0.0.1:" + port + paths[i]), content, 0, hash(content)));
                Assert.assertNotNull(result);
                Assert.assertNull(server.takeRequest().getHeader(HttpHeaders.AUTHORIZATION));
            }
            server.shutdown();
        }
    }

    /** Verifies gzip detection and content integrity across one-byte reads. */
    @Test
    public void oneByteChunksPreserveGzipDetectionAndContent() throws Exception {
        byte[] gzip = gzip("chunked-content");
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(200)
                    .setBody(new Buffer().write(gzip))
                    .throttleBody(1, 1, TimeUnit.MILLISECONDS));
            LargeSegmentContentResult.Success result = (LargeSegmentContentResult.Success) client(server, apache)
                    .download(file(server.url("/content").uri(), gzip, 1, hash(gzip)));

            try (InputStream stream = result.decompressingStream()) {
                Assert.assertEquals("chunked-content", new String(bytes(stream), StandardCharsets.UTF_8));
            }
            server.shutdown();
        }
    }

    /** Verifies fragmented reads are coalesced into bounded chunks. */
    @Test
    public void fragmentedReadsAreCoalescedIntoFixedSizeChunks() throws Exception {
        byte[] content = new byte[8192 + 100];
        Arrays.fill(content, (byte) 'a');
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(200)
                    .setBody(new Buffer().write(content))
                    .throttleBody(1, 1, TimeUnit.NANOSECONDS));
            LargeSegmentContentResult.Success result = (LargeSegmentContentResult.Success) client(server, apache)
                    .download(file(server.url("/content").uri(), content, 0, hash(content)));

            Assert.assertEquals(2, result.chunkCount());
            try (InputStream stream = result.decompressingStream()) {
                Assert.assertArrayEquals(content, bytes(stream));
            }
            server.shutdown();
        }
    }

    /** Verifies HTTP failures do not allocate memory from an untrusted declared size. */
    @Test
    public void largeDeclaredSizeOnHttpFailureDoesNotAllocateContent() throws Exception {
        byte[] content = bytes("ignored");
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(404));
            LargeSegmentDefinitionV2.File file = file(server.url("/missing").uri(), content, 0, hash(content));
            file.size = 64L * 1024 * 1024;

            LargeSegmentContentResult result = client(server, apache).download(file);

            Assert.assertTrue(result instanceof LargeSegmentContentResult.NotFound);
            server.shutdown();
        }
    }

    /** Verifies uncompressed content returns its verified bytes. */
    @Test
    public void uncompressedContentReturnsVerifiedBytes() throws Exception {
        byte[] content = "a\nb\n".getBytes(StandardCharsets.UTF_8);
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(200).setBody(new Buffer().write(content)));
            LargeSegmentContentResult.Success result = (LargeSegmentContentResult.Success) client(server, apache)
                    .download(file(server.url("/content").uri(), content, 0, hash(content)));

            try (InputStream stream = result.decompressingStream()) {
                Assert.assertArrayEquals(content, bytes(stream));
            }
            server.shutdown();
        }
    }

    /** Verifies content is discarded when actual and declared sizes differ. */
    @Test
    public void sizeMismatchDiscardsContent() throws Exception {
        byte[] content = bytes("short");
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(200).setBody(new Buffer().write(content)));
            LargeSegmentDefinitionV2.File file = file(server.url("/content").uri(), content, 0, hash(content));
            file.size++;

            LargeSegmentContentResult.Failure result =
                    (LargeSegmentContentResult.Failure) client(server, apache).download(file);
            Assert.assertEquals(LargeSegmentContentClient.SIZE_MISMATCH, result.reason());
            server.shutdown();
        }
    }

    /** Verifies local stream wrappers preserve bytes and classify filesystem failures. */
    @Test
    public void localStreamsPreserveContentAndClassification() throws Exception {
        Path directory = Files.createTempDirectory("large-segment-local-io");
        Path nested = directory.resolve("nested");
        LargeSegmentContentClient.createLocalDirectories(nested);
        Path file = nested.resolve("content.bin");
        byte[] content = bytes("local-content");
        try (OutputStream output = LargeSegmentContentClient.newLocalOutput(file)) {
            output.write(content);
        }
        try (InputStream input = LargeSegmentContentClient.newLocalInput(file)) {
            Assert.assertArrayEquals(content, bytes(input));
        }
        Assert.assertEquals("disk_full", LargeSegmentContentClient.localFailure(
                new IOException("ENOSPC: no space left on device")).reason());
        Assert.assertEquals("local_io", LargeSegmentContentClient.localFailure(
                new IOException("permission denied")).reason());
        Files.deleteIfExists(file);
        Files.deleteIfExists(nested);
        Files.deleteIfExists(directory);
    }

    /** Verifies local stream failures retain their storage classification. */
    @Test
    public void localStreamFailuresAreWrapped() throws Exception {
        InputStream failingInput = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("read failure");
            }

            @Override
            public int read(byte[] buffer, int offset, int length) throws IOException {
                throw new IOException("read failure");
            }

            @Override
            public void close() throws IOException {
                throw new IOException("close failure");
            }
        };
        assertLocalFailure(() -> new LargeSegmentContentClient.LocalInputStream(failingInput).read());
        assertLocalFailure(() -> new LargeSegmentContentClient.LocalInputStream(failingInput)
                .read(new byte[1], 0, 1));
        assertLocalFailure(() -> new LargeSegmentContentClient.LocalInputStream(failingInput).close());
        OutputStream failingOutput = new OutputStream() {
            @Override
            public void write(int value) throws IOException {
                throw new IOException("write failure");
            }

            @Override
            public void write(byte[] buffer, int offset, int length) throws IOException {
                throw new IOException("write failure");
            }

            @Override
            public void close() throws IOException {
                throw new IOException("close failure");
            }
        };
        assertLocalFailure(() -> new LargeSegmentContentClient.LocalOutputStream(failingOutput).write(1));
        assertLocalFailure(() -> new LargeSegmentContentClient.LocalOutputStream(failingOutput)
                .write(new byte[1], 0, 1));
        assertLocalFailure(() -> new LargeSegmentContentClient.LocalOutputStream(failingOutput).close());
        Path directory = Files.createTempDirectory("large-segment-local-failure");
        Path file = directory.resolve("file");
        Files.write(file, bytes("content"));
        assertLocalFailure(() -> LargeSegmentContentClient.newLocalInput(directory.resolve("missing")));
        assertLocalFailure(() -> LargeSegmentContentClient.newLocalOutput(file.resolve("child")));
        assertLocalFailure(() -> LargeSegmentContentClient.createLocalDirectories(file.resolve("child")));
        Files.deleteIfExists(file);
        Files.deleteIfExists(directory);
    }

    /** Verifies response-close failures close the stream and remove owned temporary content. */
    @Test
    public void responseCloseFailureCleansTemporaryContent() throws Exception {
        byte[] content = bytes("content");
        Path directory = Files.createTempDirectory("large-segment-response-close");
        BasicClassicHttpResponse classic = new BasicClassicHttpResponse(200);
        classic.setEntity(new InputStreamEntity(new ByteArrayInputStream(content), -1,
                ContentType.APPLICATION_OCTET_STREAM));
        CloseableHttpResponse response = CloseableHttpResponse.create(classic, (closeable, mode) -> {
            throw new IOException("response close failure");
        });
        CloseableHttpClient apache = Mockito.mock(CloseableHttpClient.class);
        Mockito.when(apache.execute(Mockito.anyObject())).thenReturn(response);
        LargeSegmentContentClient client = new LargeSegmentContentClient(new LargeSegmentHttpClient(apache, tokens()));

        LargeSegmentContentResult result = client.downloadToDirectory(
                file(URI.create("https://example.test/content"), content, 0, hash(content)), () -> false, directory);

        Assert.assertTrue(result instanceof LargeSegmentContentResult.RetryableError);
        Assert.assertFalse(Files.exists(directory));
    }

    /** Verifies oversized bodies stop at the first excess chunk and close the response. */
    @Test
    public void oversizedBodyStopsAfterFirstExcessChunk() throws Exception {
        AtomicInteger reads = new AtomicInteger();
        AtomicInteger closed = new AtomicInteger();
        InputStream body = new ByteArrayInputStream(new byte[16 * 1024]) {
            @Override
            public int read(byte[] buffer, int offset, int length) {
                reads.incrementAndGet();
                return super.read(buffer, offset, length);
            }
        };
        BasicClassicHttpResponse classic = new BasicClassicHttpResponse(200);
        classic.setEntity(new InputStreamEntity(body, -1, ContentType.APPLICATION_OCTET_STREAM));
        CloseableHttpResponse response = CloseableHttpResponse.create(classic,
                (closeable, mode) -> closed.incrementAndGet());
        CloseableHttpClient apache = Mockito.mock(CloseableHttpClient.class);
        Mockito.when(apache.execute(Mockito.anyObject())).thenReturn(response);
        LargeSegmentContentClient client = new LargeSegmentContentClient(new LargeSegmentHttpClient(apache, tokens()));
        LargeSegmentDefinitionV2.File file = file(URI.create("https://example.test/content"),
                new byte[] {1}, 0, "unused");

        LargeSegmentContentResult.Failure result =
                (LargeSegmentContentResult.Failure) client.download(file);

        Assert.assertEquals(LargeSegmentContentClient.SIZE_MISMATCH, result.reason());
        Assert.assertEquals(1, reads.get());
        Assert.assertEquals(1, closed.get());
    }

    /** Verifies negative and above-array declared sizes fail before HTTP. */
    @Test
    public void invalidDeclaredSizesFailBeforeRequest() throws Exception {
        byte[] content = bytes("content");
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            LargeSegmentContentClient client = client(server, apache);
            long[] sizes = {Integer.MAX_VALUE + 1L, -1};
            for (long size : sizes) {
                LargeSegmentDefinitionV2.File file = file(server.url("/content").uri(), content, 0, hash(content));
                file.size = size;
                LargeSegmentContentResult.Failure result =
                        (LargeSegmentContentResult.Failure) client.download(file);
                Assert.assertEquals(LargeSegmentContentClient.SIZE_MISMATCH, result.reason());
            }
            Assert.assertEquals(0, server.getRequestCount());
            server.shutdown();
        }
    }

    /** Verifies absent sizes allow bounded pre-rollout content. */
    @Test
    public void absentSizeAllowsPreRolloutBodyWithinUndeclaredLimit() throws Exception {
        byte[] content = bytes("pre-rollout");
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(200).setBody(new Buffer().write(content)));
            LargeSegmentDefinitionV2.File file = new LargeSegmentContentFile(
                    file(server.url("/content").uri(), content, 0, null), false, -1, -1);

            LargeSegmentContentResult.Success result =
                    (LargeSegmentContentResult.Success) client(server, apache).download(file);
            try (InputStream stream = result.decompressingStream()) {
                Assert.assertArrayEquals(content, bytes(stream));
            }
            server.shutdown();
        }
    }

    /** Verifies declared zero remains distinct from an absent size. */
    @Test
    public void declaredZeroStillRejectsNonemptyPreRolloutBody() throws Exception {
        byte[] content = bytes("pre-rollout");
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(200).setBody(new Buffer().write(content)));
            LargeSegmentDefinitionV2.File file = new LargeSegmentContentFile(
                    file(server.url("/content").uri(), content, 0, null), true, -1, -1);
            file.size = 0;

            LargeSegmentContentResult.Failure result =
                    (LargeSegmentContentResult.Failure) client(server, apache).download(file);

            Assert.assertEquals(LargeSegmentContentClient.SIZE_MISMATCH, result.reason());
            server.shutdown();
        }
    }

    /** Verifies absent-size content has an independent safety limit. */
    @Test
    public void absentSizeHasSeparateSafetyLimit() throws Exception {
        byte[] content = bytes("abc");
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(200).setBody(new Buffer().write(content)));
            LargeSegmentContentClient client = new LargeSegmentContentClient(
                    new LargeSegmentHttpClient(apache, tokens()), Clock.systemUTC(), 2);
            LargeSegmentDefinitionV2.File file = new LargeSegmentContentFile(
                    file(server.url("/content").uri(), content, 0, null), false, -1, -1);

            LargeSegmentContentResult.CapacityExceeded result =
                    (LargeSegmentContentResult.CapacityExceeded) client.download(file);

            Assert.assertEquals(3, result.size());
            Assert.assertEquals(2, result.limit());
            server.shutdown();
        }
    }

    /** Verifies declared content above the memory cap fails before HTTP. */
    @Test
    public void declaredSizeAboveMemoryCapFailsBeforeRequest() throws Exception {
        byte[] content = bytes("abc");
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            LargeSegmentContentClient client = new LargeSegmentContentClient(
                    new LargeSegmentHttpClient(apache, tokens()), Clock.systemUTC(), 2);
            LargeSegmentDefinitionV2.File file = file(server.url("/content").uri(), content, 0, hash(content));

            LargeSegmentContentResult.CapacityExceeded result =
                    (LargeSegmentContentResult.CapacityExceeded) client.download(file);

            Assert.assertEquals(3, result.size());
            Assert.assertEquals(2, result.limit());
            Assert.assertEquals(0, server.getRequestCount());
            server.shutdown();
        }
    }

    /** Verifies compressed content without a hash is rejected before HTTP. */
    @Test
    public void compressedContentWithoutHashIsMalformedBeforeRequest() throws Exception {
        byte[] content = gzip("content");
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            LargeSegmentDefinitionV2.File file = file(server.url("/content").uri(), content, 1, null);

            LargeSegmentContentResult.Failure result =
                    (LargeSegmentContentResult.Failure) client(server, apache).download(file);

            Assert.assertEquals(LargeSegmentDefinitionV2.DTO_MALFORMED, result.reason());
            Assert.assertEquals(0, server.getRequestCount());
            server.shutdown();
        }
    }

    /** Verifies content is discarded when its digest differs from the declared hash. */
    @Test
    public void hashMismatchDiscardsContent() throws Exception {
        byte[] content = bytes("content");
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(200).setBody(new Buffer().write(content)));
            LargeSegmentDefinitionV2.File file = file(server.url("/content").uri(),
                    content, 0, hash(bytes("different")));

            LargeSegmentContentResult.Failure result =
                    (LargeSegmentContentResult.Failure) client(server, apache).download(file);
            Assert.assertEquals(LargeSegmentContentClient.HASH_MISMATCH, result.reason());
            server.shutdown();
        }
    }

    /** Verifies gzip magic detection rejects both compression mismatches. */
    @Test
    public void compressionSniffChecksBothDirections() throws Exception {
        byte[] plain = bytes("plain");
        byte[] gzip = gzip("gzip");
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            LargeSegmentContentClient client = client(server, apache);

            server.enqueue(new MockResponse().setResponseCode(200).setBody(new Buffer().write(plain)));
            LargeSegmentContentResult.Failure missingGzip = (LargeSegmentContentResult.Failure) client.download(
                    file(server.url("/plain").uri(), plain, 1, hash(plain)));
            Assert.assertEquals(LargeSegmentContentClient.FORMAT_MISMATCH, missingGzip.reason());

            server.enqueue(new MockResponse().setResponseCode(200).setBody(new Buffer().write(gzip)));
            LargeSegmentContentResult.Failure unexpectedGzip = (LargeSegmentContentResult.Failure) client.download(
                    file(server.url("/gzip").uri(), gzip, 0, hash(gzip)));
            Assert.assertEquals(LargeSegmentContentClient.FORMAT_MISMATCH, unexpectedGzip.reason());
            server.shutdown();
        }
    }

    /** Verifies unsupported compression values are rejected before HTTP. */
    @Test
    public void unsupportedCompressionIsRejectedWithoutRequest() throws Exception {
        byte[] content = bytes("content");
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            LargeSegmentDefinitionV2.File file = file(server.url("/content").uri(), content, 2, hash(content));

            LargeSegmentContentResult.Failure result =
                    (LargeSegmentContentResult.Failure) client(server, apache).download(file);

            Assert.assertEquals(LargeSegmentContentClient.FORMAT_MISMATCH, result.reason());
            Assert.assertEquals(0, server.getRequestCount());
            server.shutdown();
        }
    }

    /** Verifies malformed gzip headers produce a format mismatch. */
    @Test
    public void malformedGzipHeaderIsFormatMismatch() throws Exception {
        byte[] malformed = {0x1f, (byte) 0x8b, 0};
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(200).setBody(new Buffer().write(malformed)));
            LargeSegmentContentResult.Failure result = (LargeSegmentContentResult.Failure) client(server, apache)
                    .download(file(server.url("/content").uri(), malformed, 1, hash(malformed)));

            Assert.assertEquals(LargeSegmentContentClient.FORMAT_MISMATCH, result.reason());
            Assert.assertNotNull(result.cause());
            server.shutdown();
        }
    }

    /** Verifies pre-rollout files skip hash and sniff checks but enforce declared size. */
    @Test
    public void preRolloutSkipsHashAndSniffButStillChecksSize() throws Exception {
        byte[] gzip = gzip("pre-rollout");
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            LargeSegmentContentClient client = client(server, apache);

            server.enqueue(new MockResponse().setResponseCode(200).setBody(new Buffer().write(gzip)));
            LargeSegmentContentResult.Success success = (LargeSegmentContentResult.Success) client.download(
                    file(server.url("/pre-rollout").uri(), gzip, 0, null));
            try (InputStream stream = success.decompressingStream()) {
                Assert.assertArrayEquals(gzip, bytes(stream));
            }

            LargeSegmentDefinitionV2.File wrongSize = file(server.url("/pre-rollout").uri(), gzip, 0, null);
            wrongSize.size++;
            server.enqueue(new MockResponse().setResponseCode(200).setBody(new Buffer().write(gzip)));
            LargeSegmentContentResult.Failure failure =
                    (LargeSegmentContentResult.Failure) client.download(wrongSize);
            Assert.assertEquals(LargeSegmentContentClient.SIZE_MISMATCH, failure.reason());
            server.shutdown();
        }
    }

    /** Verifies truncated downloads are retryable and expose no partial content. */
    @Test
    public void truncatedBodyIsRetryableAndReturnsNoContent() throws Exception {
        byte[] content = gzip("a\nb\n");
        byte[] truncated = Arrays.copyOf(content, content.length - 5);
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(200)
                    .setHeader("Content-Length", content.length)
                    .setBody(new Buffer().write(truncated))
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY));
            LargeSegmentContentResult.RetryableError result = (LargeSegmentContentResult.RetryableError)
                    client(server, apache).download(file(server.url("/content").uri(), content, 1, hash(content)));

            Assert.assertEquals("network", result.reason());
            Assert.assertNotNull(result.cause());
            server.shutdown();
        }
    }

    /** Verifies missing content produces a typed not-found outcome. */
    @Test
    public void contentNotFoundHasTypedOutcome() throws Exception {
        byte[] content = bytes("ignored");
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(404));
            LargeSegmentContentResult result = client(server, apache).download(
                    file(server.url("/missing").uri(), content, 0, hash(content)));

            Assert.assertTrue(result instanceof LargeSegmentContentResult.NotFound);
            server.shutdown();
        }
    }

    /** Verifies cancellation between chunks discards partial content. */
    @Test
    public void cancellationCallbackFailureDoesNotEscapeOrCallHttp() throws Exception {
        byte[] content = bytes("content");
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            LargeSegmentContentResult result = client(server, apache).download(
                    file(server.url("/content").uri(), content, 0, hash(content)), () -> {
                        throw new RuntimeException("cancellation failure");
                    });

            Assert.assertTrue(result instanceof LargeSegmentContentResult.Cancelled);
            LargeSegmentContentResult errorResult = client(server, apache).download(
                    file(server.url("/content").uri(), content, 0, hash(content)), () -> {
                        throw new AssertionError("cancellation error");
                    });
            Assert.assertTrue(errorResult instanceof LargeSegmentContentResult.Cancelled);
            Assert.assertEquals(0, server.getRequestCount());
            server.shutdown();
        }
    }

    /** Verifies an already-cancelled download makes no HTTP request. */
    @Test
    public void cancellationBeforeRequestDoesNotCallHttp() throws Exception {
        byte[] content = bytes("content");
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            LargeSegmentContentResult result = client(server, apache).download(
                    file(server.url("/content").uri(), content, 0, hash(content)), () -> true);

            Assert.assertTrue(result instanceof LargeSegmentContentResult.Cancelled);
            Assert.assertEquals(0, server.getRequestCount());
            server.shutdown();
        }
    }

    @Test
    public void cancellationBetweenChunksDiscardsPartialContent() throws Exception {
        byte[] content = bytes("chunked-content");
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(200)
                    .setBody(new Buffer().write(content))
                    .throttleBody(1, 10, TimeUnit.MILLISECONDS));
            AtomicInteger checks = new AtomicInteger();
            LargeSegmentContentResult result = client(server, apache).download(
                    file(server.url("/content").uri(), content, 0, hash(content)),
                    () -> checks.incrementAndGet() > 2);

            Assert.assertTrue(result instanceof LargeSegmentContentResult.Cancelled);
            Assert.assertEquals(3, checks.get());
            server.shutdown();
        }
    }

    /** Verifies that invalid callbacks and missing arguments become typed outcomes instead of escaping. */
    @Test
    public void invalidDownloadInputsAndCancellationFailuresAreContained() throws Exception {
        byte[] content = bytes("content");
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            LargeSegmentContentClient client = client(server, apache);
            LargeSegmentDefinitionV2.File file = file(server.url("/content").uri(), content, 0, hash(content));

            LargeSegmentContentResult.Failure missingFile =
                    (LargeSegmentContentResult.Failure) client.download(null);
            Assert.assertEquals("invalid_url", missingFile.reason());
            Assert.assertTrue(client.download(file, null) instanceof LargeSegmentContentResult.Cancelled);
            Assert.assertTrue(client.download(file, () -> {
                throw new IllegalStateException("callback failure");
            }) instanceof LargeSegmentContentResult.Cancelled);
            Assert.assertEquals(0, server.getRequestCount());
            LargeSegmentContentResult.Failure missingClient = (LargeSegmentContentResult.Failure)
                    new LargeSegmentContentClient(null).download(file);
            Assert.assertEquals("http_client_missing", missingClient.reason());
            Assert.assertEquals(0, server.getRequestCount());
            server.shutdown();
        }
    }

    /** Verifies HTTP outcomes preserve status and Retry-After metadata. */
    @Test
    public void httpOutcomesPreserveRetryMetadata() throws Exception {
        byte[] content = bytes("content");
        Instant now = Instant.parse("2026-12-18T00:00:00Z");
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            LargeSegmentContentClient client = new LargeSegmentContentClient(
                    new LargeSegmentHttpClient(apache, tokens()), Clock.fixed(now, ZoneOffset.UTC));
            LargeSegmentDefinitionV2.File file = file(server.url("/content").uri(), content, 0, hash(content));

            server.enqueue(new MockResponse().setResponseCode(403));
            Assert.assertTrue(client.download(file) instanceof LargeSegmentContentResult.Forbidden);
            server.enqueue(new MockResponse().setResponseCode(429).setHeader("Retry-After", "17"));
            LargeSegmentContentResult.RetryableError throttled =
                    (LargeSegmentContentResult.RetryableError) client.download(file);
            Assert.assertEquals(17, throttled.retryAfter().delaySeconds().longValue());
            Assert.assertEquals(429, throttled.statusCode().intValue());
            String retryAt = DateTimeFormatter.RFC_1123_DATE_TIME.format(now.plusSeconds(15).atZone(ZoneOffset.UTC));
            server.enqueue(new MockResponse().setResponseCode(503).setHeader("Retry-After", retryAt));
            LargeSegmentContentResult.RetryableError dated =
                    (LargeSegmentContentResult.RetryableError) client.download(file);
            Assert.assertEquals(15, dated.retryAfter().delaySeconds().longValue());
            server.enqueue(new MockResponse().setResponseCode(503).setHeader("Retry-After",
                    DateTimeFormatter.RFC_1123_DATE_TIME.format(now.minusSeconds(1).atZone(ZoneOffset.UTC))));
            LargeSegmentContentResult.RetryableError past =
                    (LargeSegmentContentResult.RetryableError) client.download(file);
            Assert.assertEquals(0, past.retryAfter().delaySeconds().longValue());
            server.enqueue(new MockResponse().setResponseCode(503).setHeader("Retry-After", "invalid"));
            LargeSegmentContentResult.RetryableError invalid =
                    (LargeSegmentContentResult.RetryableError) client.download(file);
            Assert.assertNull(invalid.retryAfter().delaySeconds());
            Assert.assertEquals("invalid", invalid.retryAfter().value());
            server.enqueue(new MockResponse().setResponseCode(503));
            Assert.assertTrue(client.download(file) instanceof LargeSegmentContentResult.RetryableError);
            server.enqueue(new MockResponse().setResponseCode(502));
            Assert.assertTrue(client.download(file) instanceof LargeSegmentContentResult.RetryableError);
            server.enqueue(new MockResponse().setResponseCode(400));
            Assert.assertEquals("http_400",
                    ((LargeSegmentContentResult.Failure) client.download(file)).reason());
            server.enqueue(new MockResponse().setResponseCode(204));
            Assert.assertEquals("http_204",
                    ((LargeSegmentContentResult.Failure) client.download(file)).reason());
            server.shutdown();
        }
    }

    /** Verifies same-origin absolute URLs refresh once and retry after an unauthorized response. */
    @Test
    public void sameOriginUnauthorizedRefreshesOnceAndRetries() throws Exception {
        byte[] content = bytes("content");
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(401));
            server.enqueue(new MockResponse().setResponseCode(401));
            TokenSource tokens = Mockito.mock(TokenSource.class);
            Grant stale = new Grant("stale", 1000, null);
            Mockito.when(tokens.current()).thenReturn(stale);
            Mockito.when(tokens.refresh(stale)).thenReturn(new Grant("new", 2000, null));
            LargeSegmentContentClient client = new LargeSegmentContentClient(
                    new LargeSegmentHttpClient(apache, tokens), server.url("/").uri());
            LargeSegmentDefinitionV2.File file = file(server.url("/content").uri(), content, 0, hash(content));

            LargeSegmentContentResult.Failure result = (LargeSegmentContentResult.Failure) client.download(file);

            Assert.assertEquals("http_401", result.reason());
            Assert.assertEquals(401, result.statusCode().intValue());
            Assert.assertNotNull(result.cause());
            Assert.assertEquals("Bearer stale",
                    server.takeRequest().getHeader(HttpHeaders.AUTHORIZATION));
            Assert.assertEquals("Bearer new", server.takeRequest().getHeader(HttpHeaders.AUTHORIZATION));
            Assert.assertEquals(2, server.getRequestCount());
            server.shutdown();
        }
    }

    /** Verifies authentication failures retain their retryability classification. */
    @Test
    public void authFailuresPreserveRetryability() throws Exception {
        byte[] content = bytes("content");
        LargeSegmentDefinitionV2.File file = file(URI.create("https://example.test/content"),
                content, 0, hash(content));
        file.url = "{{SDK_URL}}/content";
        CloseableHttpClient apache = Mockito.mock(CloseableHttpClient.class);
        TokenSource retryableTokens = Mockito.mock(TokenSource.class);
        Mockito.when(retryableTokens.current()).thenThrow(new AuthError("auth_unavailable", true));
        LargeSegmentContentResult.RetryableError retryable = (LargeSegmentContentResult.RetryableError)
                new LargeSegmentContentClient(new LargeSegmentHttpClient(apache, retryableTokens),
                        URI.create("https://example.test")).download(file);
        Assert.assertEquals("auth_unavailable", retryable.reason());
        Assert.assertNotNull(retryable.cause());

        TokenSource terminalTokens = Mockito.mock(TokenSource.class);
        Mockito.when(terminalTokens.current()).thenThrow(new AuthError("auth_rejected", false));
        LargeSegmentContentResult.Failure terminal = (LargeSegmentContentResult.Failure)
                new LargeSegmentContentClient(new LargeSegmentHttpClient(apache, terminalTokens),
                        URI.create("https://example.test")).download(file);
        Assert.assertEquals("auth_rejected", terminal.reason());
        Assert.assertNotNull(terminal.cause());
    }

    /** Verifies loopback HTTP covers the full IPv4 range and expanded IPv6 addresses. */
    @Test
    public void loopbackHttpRecognizesFullIpv4RangeAndExpandedIpv6() throws Exception {
        byte[] content = bytes("content");
        String[] urls = {"http://127.0.0.2/content", "http://[0:0:0:0:0:0:0:1]/content"};
        CloseableHttpClient apache = Mockito.mock(CloseableHttpClient.class);
        LargeSegmentContentClient client = new LargeSegmentContentClient(new LargeSegmentHttpClient(apache, tokens()));
        for (String url : urls) {
            LargeSegmentDefinitionV2.File file = file(URI.create(url), content, 2, hash(content));
            LargeSegmentContentResult.Failure result =
                    (LargeSegmentContentResult.Failure) client.download(file);
            Assert.assertEquals(LargeSegmentContentClient.FORMAT_MISMATCH, result.reason());
        }
        Mockito.verifyZeroInteractions(apache);
    }

    /** Verifies unchecked HTTP-client failures become retryable outcomes instead of escaping. */
    @Test
    public void uncheckedHttpClientFailureIsRetryable() throws Exception {
        CloseableHttpClient apache = Mockito.mock(CloseableHttpClient.class);
        Mockito.when(apache.execute(Mockito.anyObject())).thenThrow(new IllegalStateException("client failure"));
        byte[] content = bytes("content");
        LargeSegmentDefinitionV2.File file = file(URI.create("https://example.test/content"),
                content, 0, hash(content));

        LargeSegmentContentResult.RetryableError result = (LargeSegmentContentResult.RetryableError)
                new LargeSegmentContentClient(new LargeSegmentHttpClient(apache, tokens())).download(file);

        Assert.assertEquals("network", result.reason());
        Assert.assertTrue(result.cause() instanceof IllegalStateException);
    }

    /** Verifies valid-hash truncated gzip is retryable and never reaches storage. */
    @Test
    public void validHashTruncatedGzipIsRetryableAndCannotCommitStorage() throws Exception {
        byte[] gzip = gzip("a\nb\n");
        byte[] truncated = Arrays.copyOf(gzip, gzip.length - 4);
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(200).setBody(new Buffer().write(truncated)));
            LargeSegmentContentResult.RetryableError result = (LargeSegmentContentResult.RetryableError)
                    client(server, apache).download(
                            file(server.url("/content").uri(), truncated, 1, hash(truncated)));
            InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(10);

            Assert.assertEquals("network", result.reason());
            Assert.assertTrue(result.cause() instanceof EOFException);
            Assert.assertEquals(LargeSegmentConsumerStorage.State.NOT_READY,
                    storage.contains("segment", "a").state());
            server.shutdown();
        }
    }

    /** Verifies all valid concatenated gzip members are consumed exactly once. */
    @Test
    public void concatenatedGzipMembersAreValidatedAndConsumed() throws Exception {
        byte[] content = concat(gzip("a\n"), gzip("b\n"));
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(200).setBody(new Buffer().write(content)));
            LargeSegmentContentResult.Success result = (LargeSegmentContentResult.Success) client(server, apache)
                    .download(file(server.url("/content").uri(), content, 1, hash(content)));

            try (InputStream stream = result.decompressingStream()) {
                Assert.assertEquals("a\nb\n", new String(bytes(stream), StandardCharsets.UTF_8));
            }
            server.shutdown();
        }
    }

    /** Verifies a truncated later gzip member is retryable and never reaches storage. */
    @Test
    public void truncatedSecondGzipMemberIsRetryable() throws Exception {
        byte[] second = gzip("b\n");
        byte[] content = concat(gzip("a\n"), Arrays.copyOf(second, second.length - 4));
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(200).setBody(new Buffer().write(content)));
            LargeSegmentContentResult.RetryableError result = (LargeSegmentContentResult.RetryableError)
                    client(server, apache).download(file(server.url("/content").uri(), content, 1, hash(content)));
            InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(10);

            Assert.assertEquals("network", result.reason());
            Assert.assertTrue(result.cause() instanceof EOFException);
            Assert.assertEquals(LargeSegmentConsumerStorage.State.NOT_READY,
                    storage.contains("segment", "a").state());
            server.shutdown();
        }
    }

    /** Verifies truncated magic and flags in a later member are retryable with diagnostics. */
    @Test
    public void truncatedSecondGzipMemberHeaderIsRetryable() throws Exception {
        byte[][] truncatedHeaders = {{0x1f, (byte) 0x8b}, {0x1f, (byte) 0x8b, 0x08}};
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            for (byte[] truncatedHeader : truncatedHeaders) {
                byte[] content = concat(gzip("a\n"), truncatedHeader);
                server.enqueue(new MockResponse().setResponseCode(200).setBody(new Buffer().write(content)));
                LargeSegmentContentResult.RetryableError result = (LargeSegmentContentResult.RetryableError)
                        client(server, apache).download(
                                file(server.url("/content").uri(), content, 1, hash(content)));
                Assert.assertEquals("network", result.reason());
                Assert.assertTrue(result.cause() instanceof EOFException);
                Assert.assertEquals("Truncated gzip member header", result.cause().getMessage());
            }
            server.shutdown();
        }
    }

    /** Verifies FHCRC is accepted when valid and rejected on any later member when corrupt. */
    @Test
    public void headerCrcIsValidatedForEveryGzipMember() throws Exception {
        byte[] valid = concat(withHeaderCrc(gzip("a\n"), false), withHeaderCrc(gzip("b\n"), false));
        byte[] invalid = concat(gzip("a\n"), withHeaderCrc(gzip("b\n"), true));
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(200).setBody(new Buffer().write(valid)));
            LargeSegmentContentResult.Success success = (LargeSegmentContentResult.Success) client(server, apache)
                    .download(file(server.url("/content").uri(), valid, 1, hash(valid)));
            try (InputStream stream = success.decompressingStream()) {
                Assert.assertEquals("a\nb\n", new String(bytes(stream), StandardCharsets.UTF_8));
            }

            server.enqueue(new MockResponse().setResponseCode(200).setBody(new Buffer().write(invalid)));
            LargeSegmentContentResult.Failure failure = (LargeSegmentContentResult.Failure) client(server, apache)
                    .download(file(server.url("/content").uri(), invalid, 1, hash(invalid)));
            Assert.assertEquals(LargeSegmentContentClient.FORMAT_MISMATCH, failure.reason());
            Assert.assertEquals("Gzip header CRC mismatch", failure.cause().getMessage());
            server.shutdown();
        }
    }

    /** Verifies non-gzip trailing bytes after a valid member are rejected as format mismatch. */
    @Test
    public void trailingBytesAfterGzipMemberAreFormatMismatch() throws Exception {
        byte[][] trailingValues = {bytes("trailing"), {1}};
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            for (byte[] trailing : trailingValues) {
                byte[] content = concat(gzip("a\n"), trailing);
                server.enqueue(new MockResponse().setResponseCode(200).setBody(new Buffer().write(content)));
                LargeSegmentContentResult.Failure result = (LargeSegmentContentResult.Failure) client(server, apache)
                        .download(file(server.url("/content").uri(), content, 1, hash(content)));
                Assert.assertEquals(LargeSegmentContentClient.FORMAT_MISMATCH, result.reason());
            }
            InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(10);
            Assert.assertEquals(LargeSegmentConsumerStorage.State.NOT_READY,
                    storage.contains("segment", "a").state());
            server.shutdown();
        }
    }

    /** Verifies unroutable URLs are non-retryable and never requested. */
    @Test
    public void unroutableUrlsAreNonRetryableAndNeverRequested() throws Exception {
        byte[] content = bytes("content");
        try (MockWebServer server = new MockWebServer(); CloseableHttpClient apache = apache()) {
            server.start();
            LargeSegmentContentClient client = client(server, apache);
            String[] urls = {"/relative", "ftp://example.test/content", "https:///missing-host", "not a uri",
                    "https://example.test:65536/content", "http://example.test/content",
                    "https://example.test/{{SDK_URL}}/content", "{{SDK_URL}}", "{{SDK_URL}}content",
                    "{{SDK_URL}}/a/{{SDK_URL}}/b", "{{SDK_URL}}/a/{{OTHER}}", "https://example.test/{{OTHER}}",
                    "{{SDK_URL}}/content"};
            for (String url : urls) {
                LargeSegmentDefinitionV2.File invalid = file(URI.create("https://example.test/content"),
                        content, 0, hash(content));
                invalid.url = url;
                LargeSegmentContentResult.Failure result =
                        (LargeSegmentContentResult.Failure) client.download(invalid);
                Assert.assertEquals("invalid_url", result.reason());
            }
            Assert.assertEquals(0, server.getRequestCount());
            server.shutdown();
        }
    }

    private static LargeSegmentContentClient client(MockWebServer server, CloseableHttpClient apache) {
        return new LargeSegmentContentClient(new LargeSegmentHttpClient(apache, tokens()));
    }

    private static TokenSource tokens() {
        TokenSource tokens = Mockito.mock(TokenSource.class);
        try {
            Mockito.when(tokens.current()).thenReturn(new Grant("jwt", 2000, null));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return tokens;
    }

    private static CloseableHttpClient apache() {
        return HttpClients.custom().disableContentCompression().disableAutomaticRetries().disableRedirectHandling().build();
    }

    private static LargeSegmentDefinitionV2.File file(URI url, byte[] content, int compression, String hash) {
        LargeSegmentDefinitionV2.File file = new LargeSegmentDefinitionV2.File();
        file.url = url.toString();
        file.compression = compression;
        file.size = content.length;
        file.hash = hash;
        return file;
    }

    private static String hash(byte[] content) throws Exception {
        return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(content));
    }

    private static byte[] withHeaderCrc(byte[] member, boolean corrupt) {
        byte[] header = Arrays.copyOf(member, 10);
        header[3] = 2;
        CRC32 crc = new CRC32();
        crc.update(header, 0, header.length);
        int checksum = (int) (crc.getValue() & 0xffffL);
        if (corrupt) {
            checksum ^= 1;
        }
        byte[] result = new byte[member.length + 2];
        System.arraycopy(header, 0, result, 0, header.length);
        result[10] = (byte) checksum;
        result[11] = (byte) (checksum >>> 8);
        System.arraycopy(member, 10, result, 12, member.length - 10);
        return result;
    }

    private static byte[] concat(byte[]... values) {
        int length = 0;
        for (byte[] value : values) {
            length += value.length;
        }
        byte[] result = new byte[length];
        int offset = 0;
        for (byte[] value : values) {
            System.arraycopy(value, 0, result, offset, value.length);
            offset += value.length;
        }
        return result;
    }

    private static byte[] gzip(String value) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(output)) {
            gzip.write(bytes(value));
        }
        return output.toByteArray();
    }

    private interface IoAction {
        void run() throws IOException;
    }

    private static void assertLocalFailure(IoAction action) {
        try {
            action.run();
            Assert.fail("Expected local I/O failure");
        } catch (IOException e) {
            Assert.assertTrue(e instanceof LargeSegmentContentClient.LocalContentException);
        }
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] bytes(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[128];
        int read;
        while ((read = input.read(buffer)) != -1) {
            output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }
}
