package io.split.client;

import io.split.auth.Grant;
import io.split.auth.TokenSource;
import io.split.client.largesegments.LargeSegmentContentClient;
import io.split.client.largesegments.LargeSegmentHttpClient;
import io.split.client.largesegments.LargeSegmentRfdClient;
import io.split.client.largesegments.LargeSegmentSynchronizer;
import io.split.client.largesegments.SqliteArtifactStorage;
import io.split.storages.LargeSegmentConsumerStorage;
import io.split.storages.LargeSegmentProducerStorage;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okio.Buffer;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.log4j.Level;
import org.apache.log4j.Logger;
import org.apache.log4j.SimpleLayout;
import org.apache.log4j.WriterAppender;
import org.junit.After;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.Mockito;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Verifies SQLite artifact selection in the large-segment coordinator. */
public class SqliteSynchronizerTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-23T00:00:00Z"), ZoneOffset.UTC);

    /** Temporary coordinator storage. */
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private MockWebServer _server;
    private LocalLargeSegmentStorageRoot _root;
    private SqliteLargeSegmentStorage _storage;
    private LargeSegmentSynchronizer _synchronizer;

    /** Stops the coordinator and closes storage resources. */
    @After
    public void close() throws Exception {
        if (_synchronizer != null) {
            _synchronizer.shutdown();
        }
        if (_storage != null) {
            _storage.close();
        }
        if (_root != null) {
            _root.close();
        }
        if (_server != null) {
            _server.shutdown();
        }
    }

    /** Verifies a valid f=3 artifact is preferred over sn. */
    @Test
    public void validSqliteArtifactIsPreferred() throws Exception {
        Logger logger = Logger.getLogger(LargeSegmentSynchronizer.class);
        StringWriter output = new StringWriter();
        WriterAppender appender = new WriterAppender(new SimpleLayout(), output);
        Level previousLevel = logger.getLevel();
        logger.addAppender(appender);
        logger.setLevel(Level.INFO);
        try {
            Path sqlite = folder.newFile("valid.sqlite").toPath();
            createValidDatabase(sqlite);
            newFixture(true);
            _server.enqueue(new MockResponse().setBody(definition("/sqlite-artifact")));
            _server.enqueue(new MockResponse().setBody(new Buffer().write(Files.readAllBytes(sqlite))));
            _server.enqueue(new MockResponse().setBody("a\n"));

            _synchronizer.onDefinitionsChanged(Collections.singleton("segment"));

            awaitMember();
            awaitLog(output);
            Assert.assertEquals(2, _server.getRequestCount());
            Set<String> paths = requestPaths();
            Assert.assertTrue(paths.contains("/sqlite-artifact"));
            Assert.assertFalse(paths.contains("/text-snapshot"));
            Assert.assertTrue(output.toString().contains(
                    "Large segment segment loaded at cn=1 with 1 keys from sqlite"));
        } finally {
            logger.removeAppender(appender);
            logger.setLevel(previousLevel);
            appender.close();
        }
    }

    /** Verifies an invalid artifact falls back to sn in the same sync. */
    @Test
    public void invalidSqliteArtifactFallsBackToTextSnapshot() throws Exception {
        newFixture(true);
        _server.enqueue(new MockResponse().setBody(definition("/invalid-sqlite")));
        _server.enqueue(new MockResponse().setBody("not-a-sqlite-file"));
        _server.enqueue(new MockResponse().setBody("a\n"));

        _synchronizer.onDefinitionsChanged(Collections.singleton("segment"));

        awaitMember();
        Set<String> paths = requestPaths();
        Assert.assertTrue(paths.contains("/invalid-sqlite"));
        Assert.assertTrue(paths.contains("/text-snapshot"));
    }

    /** Verifies an artifact HTTP failure falls back to text. */
    @Test
    public void failedArtifactDownloadFallsBackToTextSnapshot() throws Exception {
        newFixture(true);
        _server.enqueue(new MockResponse().setBody(definition("/failed-sqlite")));
        _server.enqueue(new MockResponse().setResponseCode(500));
        _server.enqueue(new MockResponse().setBody("a\n"));

        _synchronizer.onDefinitionsChanged(Collections.singleton("segment"));

        awaitMember();
        Set<String> paths = requestPaths();
        Assert.assertTrue(paths.contains("/failed-sqlite"));
        Assert.assertTrue(paths.contains("/text-snapshot"));
    }

    /** Verifies a metadata-valid artifact without the keys schema falls back to text. */
    @Test
    public void missingKeysSchemaFallsBackToTextSnapshot() throws Exception {
        Path sqlite = folder.newFile("missing-schema.sqlite").toPath();
        createMissingSchemaDatabase(sqlite);
        newFixture(true);
        _server.enqueue(new MockResponse().setBody(definition("/missing-schema")));
        _server.enqueue(new MockResponse().setBody(new Buffer().write(Files.readAllBytes(sqlite))));
        _server.enqueue(new MockResponse().setBody("a\n"));

        _synchronizer.onDefinitionsChanged(Collections.singleton("segment"));

        awaitMember();
        Set<String> paths = requestPaths();
        Assert.assertTrue(paths.contains("/missing-schema"));
        Assert.assertTrue(paths.contains("/text-snapshot"));
    }

    /** Verifies preferSqliteArtifact=false bypasses f=3 downloads. */
    @Test
    public void disabledArtifactPreferenceUsesTextSnapshot() throws Exception {
        newFixture(false);
        _server.enqueue(new MockResponse().setBody(definition("/unused-sqlite")));
        _server.enqueue(new MockResponse().setBody("a\n"));

        _synchronizer.onDefinitionsChanged(Collections.singleton("segment"));

        awaitMember();
        Set<String> paths = requestPaths();
        Assert.assertTrue(paths.contains("/text-snapshot"));
        Assert.assertFalse(paths.contains("/unused-sqlite"));
    }

    /** Verifies null and non-SQLite alternates are ignored. */
    @Test
    public void nonSqliteAlternatesAreIgnored() throws Exception {
        newFixture(true);
        String definition = "{\"v\":2,\"t\":\"LS_NEW_DEFINITION\",\"cn\":1,"
                + "\"sn\":{\"u\":\"" + _server.url("/text-snapshot") + "\",\"f\":0,\"c\":0,\"k\":1},"
                + "\"sa\":[null,{\"u\":\"" + _server.url("/unused-text-alternate")
                + "\",\"f\":0,\"c\":0,\"k\":1}],\"dl\":[]}";
        _server.enqueue(new MockResponse().setBody(definition));
        _server.enqueue(new MockResponse().setBody("a\n"));

        _synchronizer.onDefinitionsChanged(Collections.singleton("segment"));

        awaitMember();
        Set<String> paths = requestPaths();
        Assert.assertTrue(paths.contains("/text-snapshot"));
        Assert.assertFalse(paths.contains("/unused-text-alternate"));
    }

    /** Verifies a storage-level adoption error retains fallback to a usable text snapshot. */
    @Test
    public void adoptionErrorFallsBackToTextSnapshot() throws Exception {
        Path sqlite = folder.newFile("adoption-error.sqlite").toPath();
        createValidDatabase(sqlite);
        newFixture(true);
        Files.createDirectory(_root.path().resolve("state.json.tmp"));
        _server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                try {
                    String path = request.getRequestUrl().encodedPath();
                    if ("/error-sqlite".equals(path)) {
                        return new MockResponse().setBody(new Buffer().write(Files.readAllBytes(sqlite)));
                    }
                    if ("/text-snapshot".equals(path)) {
                        Files.deleteIfExists(_root.path().resolve("state.json.tmp"));
                        return new MockResponse().setBody("a\n");
                    }
                    return new MockResponse().setBody(definition("/error-sqlite"));
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            }
        });

        _synchronizer.onDefinitionsChanged(Collections.singleton("segment"));

        awaitMember();
        Set<String> paths = requestPaths();
        Assert.assertTrue(paths.contains("/error-sqlite"));
        Assert.assertTrue(paths.contains("/text-snapshot"));
    }

    /** Verifies a full slot table rejects snapshot and empty definitions before content download. */
    @Test
    public void capacityRejectsDefinitionsBeforeDownload() throws Exception {
        newFixture(true);
        for (int i = 0; i < 10_000; i++) {
            Assert.assertNotNull(_storage.commitToken("segment-" + i));
        }
        _server.enqueue(new MockResponse().setBody(definition("/must-not-download")));
        _server.enqueue(new MockResponse().setBody("{\"v\":2,\"t\":\"LS_EMPTY\",\"cn\":1}"));

        _synchronizer.onDefinitionsChanged(Collections.singleton("snapshot-overflow"));
        Assert.assertNotNull(_server.takeRequest(5, TimeUnit.SECONDS));
        Assert.assertNull(_server.takeRequest(250, TimeUnit.MILLISECONDS));
        Assert.assertEquals(1, _server.getRequestCount());
        Assert.assertEquals(LargeSegmentConsumerStorage.State.NOT_READY,
                _storage.contains("snapshot-overflow", "a").state());

        _synchronizer.onDefinitionsChanged(Collections.singleton("empty-overflow"));
        Assert.assertNotNull(_server.takeRequest(5, TimeUnit.SECONDS));
        Assert.assertNull(_server.takeRequest(250, TimeUnit.MILLISECONDS));
        Assert.assertEquals(2, _server.getRequestCount());
        Assert.assertEquals(LargeSegmentConsumerStorage.State.NOT_READY,
                _storage.contains("empty-overflow", "a").state());
    }

    /** Verifies a missing root retains the engine-missing fallback. */
    @Test
    public void nullRootUsesEngineMissing() throws Exception {
        TokenSource tokens = Mockito.mock(TokenSource.class);
        Mockito.when(tokens.current()).thenReturn(new Grant("jwt", Long.MAX_VALUE, null, "env-one"));
        _storage = new SqliteLargeSegmentStorage(() -> null, tokens, CLOCK,
                LargeSegmentsConfig.Verification.QUICK, 10, true);

        Assert.assertEquals(LargeSegmentConsumerStorage.State.NOT_READY, _storage.contains("segment", "a").state());
        Assert.assertTrue(_storage.isEngineMissing());
    }

    /** Verifies unsupported filesystems disable large segments without mapping to a missing engine. */
    @Test
    public void unsupportedFilesystemUsesNotReady() throws Exception {
        _root = LocalLargeSegmentStorageRoot.open(folder.getRoot().toPath().resolve("storage"), "unsupported");
        TokenSource tokens = Mockito.mock(TokenSource.class);
        Mockito.when(tokens.current()).thenReturn(new Grant("jwt", Long.MAX_VALUE, null, "env-one"));
        _storage = new SqliteLargeSegmentStorage(() -> _root, tokens, CLOCK,
                LargeSegmentsConfig.Verification.QUICK, 10, true);

        LargeSegmentConsumerStorage.LookupResult result = _storage.contains("segment", "a");

        Assert.assertEquals(LargeSegmentConsumerStorage.State.NOT_READY, result.state());
        Assert.assertFalse(_storage.isEngineMissing());
        Assert.assertTrue(_storage.isDisabled());
        startSynchronizer(tokens);
        _synchronizer.onDefinitionsChanged(Collections.singleton("segment"));
        Assert.assertTrue(_synchronizer.waitUntilReady(0));
    }

    /** Verifies a held lock disables only the contending storage instance. */
    @Test
    public void heldLockUsesNotReady() throws Exception {
        newFixture(true);
        Assert.assertNotNull(_storage.commitToken("segment"));
        LocalLargeSegmentStorageRoot contending = LocalLargeSegmentStorageRoot.open(_root.path());
        Assert.assertFalse(contending.isEnabled());
        TokenSource tokens = Mockito.mock(TokenSource.class);
        Mockito.when(tokens.current()).thenReturn(new Grant("jwt", Long.MAX_VALUE, null, "env-one"));
        SqliteLargeSegmentStorage contender = new SqliteLargeSegmentStorage(() -> contending, tokens, CLOCK,
                LargeSegmentsConfig.Verification.QUICK, 10, true);
        try {
            LargeSegmentConsumerStorage.LookupResult result = contender.contains("segment", "a");
            Assert.assertEquals(LargeSegmentConsumerStorage.State.NOT_READY, result.state());
            Assert.assertFalse(contender.isEngineMissing());
            Assert.assertTrue(contender.isDisabled());
            LargeSegmentHttpClient http = new LargeSegmentHttpClient(HttpClients.custom()
                    .disableAutomaticRetries().disableContentCompression().disableRedirectHandling().build(), tokens);
            LargeSegmentSynchronizer readiness = new LargeSegmentSynchronizer(contender,
                    new LargeSegmentRfdClient(_server.url("/").uri(), http), new LargeSegmentContentClient(http), http,
                    1, 1, 10000, Executors.defaultThreadFactory());
            try {
                readiness.onDefinitionsChanged(Collections.singleton("segment"));
                Assert.assertTrue(readiness.waitUntilReady(0));
            } finally {
                readiness.shutdown();
            }
        } finally {
            contender.close();
            contending.close();
        }
    }

    /** Verifies unsupported temporary downloads fall back to the legacy in-memory path. */
    @Test
    public void unsupportedTemporaryDownloadsUseLegacyPath() throws Exception {
        _server = new MockWebServer();
        _server.start();
        TokenSource tokens = Mockito.mock(TokenSource.class);
        Mockito.when(tokens.current()).thenReturn(new Grant("jwt", Long.MAX_VALUE, null, "env-one"));
        LargeSegmentHttpClient http = new LargeSegmentHttpClient(HttpClients.custom()
                .disableAutomaticRetries().disableContentCompression().disableRedirectHandling().build(), tokens);
        LargeSegmentProducerStorage storage = Mockito.mock(LargeSegmentProducerStorage.class,
                Mockito.withSettings().extraInterfaces(SqliteArtifactStorage.class));
        SqliteArtifactStorage sqlite = (SqliteArtifactStorage) storage;
        LargeSegmentProducerStorage.CommitToken token = Mockito.mock(LargeSegmentProducerStorage.CommitToken.class);
        Mockito.when(storage.commitToken("segment")).thenReturn(token);
        Mockito.when(storage.canAdmit(token, "segment", 1)).thenReturn(true);
        Mockito.when(storage.applySnapshot(Mockito.eq(token), Mockito.eq("segment"), Mockito.eq(0L), Mockito.eq(1L),
                Mockito.eq(1L), Mockito.any())).thenReturn(new LargeSegmentProducerStorage.Committed(1, 1));
        Mockito.when(sqlite.hasDiskSpace(Mockito.eq("segment"), Mockito.any())).thenReturn(true);
        Mockito.doThrow(new IOException("temporary_downloads_unsupported"))
                .when(sqlite).createDownloadDirectory("segment");
        _synchronizer = new LargeSegmentSynchronizer(storage,
                new LargeSegmentRfdClient(_server.url("/").uri(), http), new LargeSegmentContentClient(http), http,
                1, 2, 10000, Executors.defaultThreadFactory());
        _server.enqueue(new MockResponse().setBody(definition("/legacy-content")));
        _server.enqueue(new MockResponse().setBody("a\n"));

        _synchronizer.onDefinitionsChanged(Collections.singleton("segment"));

        Mockito.verify(storage, Mockito.timeout(5000)).applySnapshot(Mockito.eq(token), Mockito.eq("segment"),
                Mockito.eq(0L), Mockito.eq(1L), Mockito.eq(1L), Mockito.any());
        Assert.assertEquals(2, _server.getRequestCount());
    }

    /** Verifies the default freshness capability preserves existing storage implementations. */
    @Test
    public void defaultEnsureFreshIsTrue() {
        SqliteArtifactStorage storage = new SqliteArtifactStorage() {
            @Override
            public boolean preferSqliteArtifact() {
                return false;
            }

            @Override
            public LargeSegmentProducerStorage.ApplyResult adoptFile(
                    LargeSegmentProducerStorage.CommitToken token, String name, long expectedStartCn, long targetCn,
                    long keys, InputStream stream) {
                return new LargeSegmentProducerStorage.Invalid("unused");
            }
        };
        Assert.assertTrue(storage.ensureFresh("segment"));
    }

    /** Verifies a quick-valid persisted generation supplies since to the first RFD after restart. */
    @Test
    public void restartUsesPersistedChangeNumberForFirstRfd() throws Exception {
        newFixture(true);
        LargeSegmentProducerStorage.CommitToken token = _storage.commitToken("segment");
        Assert.assertTrue(_storage.applySnapshot(token, "segment", -1, 7, 1,
                new java.io.ByteArrayInputStream("a\n".getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                instanceof LargeSegmentProducerStorage.Committed);
        _synchronizer.shutdown();
        _storage.close();
        TokenSource tokens = Mockito.mock(TokenSource.class);
        Mockito.when(tokens.current()).thenReturn(new Grant("jwt", Long.MAX_VALUE, null, "env-one"));
        _storage = new SqliteLargeSegmentStorage(() -> _root, tokens, CLOCK,
                LargeSegmentsConfig.Verification.QUICK, 10, true);
        LargeSegmentHttpClient http = new LargeSegmentHttpClient(HttpClients.custom()
                .disableAutomaticRetries().disableContentCompression().disableRedirectHandling().build(), tokens);
        _synchronizer = new LargeSegmentSynchronizer(_storage,
                new LargeSegmentRfdClient(_server.url("/").uri(), http), new LargeSegmentContentClient(http), http,
                1, 2, 10000, Executors.defaultThreadFactory());
        _server.enqueue(new MockResponse().setResponseCode(304));

        _synchronizer.onDefinitionsChanged(Collections.singleton("segment"));

        RecordedRequest request = _server.takeRequest(5, TimeUnit.SECONDS);
        Assert.assertNotNull(request);
        Assert.assertEquals("7", request.getRequestUrl().queryParameter("since"));
    }

    /** Verifies a failed freshness check skips the delta and retries with a full snapshot. */
    @Test
    public void staleStorageSkipsDeltaAndForcesFullSnapshot() throws Exception {
        _server = new MockWebServer();
        _server.start();
        TokenSource tokens = Mockito.mock(TokenSource.class);
        Mockito.when(tokens.current()).thenReturn(new Grant("jwt", Long.MAX_VALUE, null, "env-one"));
        LargeSegmentHttpClient http = new LargeSegmentHttpClient(HttpClients.custom()
                .disableAutomaticRetries().disableContentCompression().disableRedirectHandling().build(), tokens);
        LargeSegmentProducerStorage storage = Mockito.mock(LargeSegmentProducerStorage.class,
                Mockito.withSettings().extraInterfaces(SqliteArtifactStorage.class));
        SqliteArtifactStorage sqlite = (SqliteArtifactStorage) storage;
        LargeSegmentProducerStorage.CommitToken token = Mockito.mock(LargeSegmentProducerStorage.CommitToken.class);
        long[] changeNumber = {1};
        Mockito.when(storage.commitToken("segment")).thenReturn(token);
        Mockito.when(storage.changeNumber("segment")).thenAnswer(invocation -> changeNumber[0]);
        Mockito.when(storage.canAdmit(token, "segment", 1)).thenReturn(true);
        Mockito.when(sqlite.hasDiskSpace(Mockito.eq("segment"), Mockito.any())).thenReturn(true);
        Mockito.when(sqlite.ensureFresh("segment")).thenAnswer(invocation -> {
            changeNumber[0] = -1;
            return false;
        });
        Mockito.when(storage.applySnapshot(Mockito.eq(token), Mockito.eq("segment"), Mockito.eq(-1L), Mockito.eq(2L),
                Mockito.eq(1L), Mockito.any())).thenAnswer(invocation -> {
                    try (InputStream input = (InputStream) invocation.getArguments()[5]) {
                        changeNumber[0] = 2;
                    }
                    return new LargeSegmentProducerStorage.Committed(2, 1);
                });
        _synchronizer = new LargeSegmentSynchronizer(storage,
                new LargeSegmentRfdClient(_server.url("/").uri(), http), new LargeSegmentContentClient(http), http,
                1, 2, 1, Executors.defaultThreadFactory());
        String definition = deltaDefinition();
        _server.enqueue(new MockResponse().setBody(definition));
        _server.enqueue(new MockResponse().setBody(definition));
        _server.enqueue(new MockResponse().setBody("b\n"));

        _synchronizer.onDefinitionsChanged(Collections.singleton("segment"));

        Mockito.verify(storage, Mockito.timeout(5000)).applySnapshot(Mockito.eq(token), Mockito.eq("segment"),
                Mockito.eq(-1L), Mockito.eq(2L), Mockito.eq(1L), Mockito.any());
        RecordedRequest first = _server.takeRequest(5, TimeUnit.SECONDS);
        RecordedRequest second = _server.takeRequest(5, TimeUnit.SECONDS);
        RecordedRequest snapshot = _server.takeRequest(5, TimeUnit.SECONDS);
        Assert.assertEquals("1", first.getRequestUrl().queryParameter("since"));
        Assert.assertNull(second.getRequestUrl().queryParameter("since"));
        Assert.assertEquals("/text-snapshot", snapshot.getRequestUrl().encodedPath());
        Assert.assertEquals(3, _server.getRequestCount());
    }

    private String deltaDefinition() {
        return "{\"v\":2,\"t\":\"LS_NEW_DEFINITION\",\"cn\":2,"
                + "\"sn\":{\"u\":\"" + _server.url("/text-snapshot") + "\",\"f\":0,\"c\":0,\"k\":1},"
                + "\"dl\":[{\"u\":\"" + _server.url("/delta") + "\",\"f\":0,\"c\":0,\"k\":1,"
                + "\"sc\":1,\"tc\":2}]}";
    }

    /** Verifies shutdown during a download preserves committed data and releases the storage lock. */
    @Test
    public void shutdownDuringDownloadKeepsCommittedDataAndReleasesLock() throws Exception {
        newFixture(true);
        Assert.assertTrue(_storage.applySnapshot(_storage.commitToken("segment"), "segment", -1, 1, 1,
                new java.io.ByteArrayInputStream("a\n".getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                instanceof LargeSegmentProducerStorage.Committed);
        String definition = "{\"v\":2,\"t\":\"LS_NEW_DEFINITION\",\"cn\":2,"
                + "\"sn\":{\"u\":\"" + _server.url("/slow-snapshot") + "\",\"f\":0,\"c\":0,\"k\":1},\"dl\":[]}";
        _server.enqueue(new MockResponse().setBody(definition));
        _server.enqueue(new MockResponse().setBody("b\n").throttleBody(1, 1, TimeUnit.SECONDS));
        _synchronizer.onDefinitionsChanged(Collections.singleton("segment"));
        Assert.assertNotNull(_server.takeRequest(5, TimeUnit.SECONDS));
        Assert.assertNotNull(_server.takeRequest(5, TimeUnit.SECONDS));

        _synchronizer.shutdown();
        _storage.close();
        _root.close();

        _root = LocalLargeSegmentStorageRoot.open(folder.getRoot().toPath().resolve("storage"), "ext4");
        Assert.assertTrue(_root.isEnabled());
        TokenSource tokens = Mockito.mock(TokenSource.class);
        Mockito.when(tokens.current()).thenReturn(new Grant("jwt", Long.MAX_VALUE, null, "env-one"));
        _storage = new SqliteLargeSegmentStorage(() -> _root, tokens, CLOCK,
                LargeSegmentsConfig.Verification.QUICK, 10, true);
        Assert.assertTrue(_storage.contains("segment", "a").isMember());
        Assert.assertEquals(1, _storage.changeNumber("segment"));
    }

    private void startSynchronizer(TokenSource tokens) throws Exception {
        if (_server == null) {
            _server = new MockWebServer();
            _server.start();
        }
        LargeSegmentHttpClient http = new LargeSegmentHttpClient(HttpClients.custom()
                .disableAutomaticRetries().disableContentCompression().disableRedirectHandling().build(), tokens);
        _synchronizer = new LargeSegmentSynchronizer(_storage,
                new LargeSegmentRfdClient(_server.url("/").uri(), http), new LargeSegmentContentClient(http), http,
                1, 1, 10000, Executors.defaultThreadFactory());
    }

    private void newFixture(boolean preferArtifact) throws Exception {
        _server = new MockWebServer();
        _server.start();
        _root = LocalLargeSegmentStorageRoot.open(folder.getRoot().toPath().resolve("storage"), "ext4");
        TokenSource tokens = Mockito.mock(TokenSource.class);
        Mockito.when(tokens.current()).thenReturn(new Grant("jwt", Long.MAX_VALUE, null, "env-one"));
        _storage = new SqliteLargeSegmentStorage(() -> _root, tokens, CLOCK,
                LargeSegmentsConfig.Verification.QUICK, 10, preferArtifact);
        LargeSegmentHttpClient http = new LargeSegmentHttpClient(HttpClients.custom()
                .disableAutomaticRetries().disableContentCompression().disableRedirectHandling().build(), tokens);
        _synchronizer = new LargeSegmentSynchronizer(_storage,
                new LargeSegmentRfdClient(_server.url("/").uri(), http), new LargeSegmentContentClient(http), http,
                1, 2, 10000, Executors.defaultThreadFactory());
    }

    private String definition(String artifactPath) {
        return "{\"v\":2,\"t\":\"LS_NEW_DEFINITION\",\"cn\":1,"
                + "\"sn\":{\"u\":\"" + _server.url("/text-snapshot") + "\",\"f\":0,\"c\":0,\"k\":1},"
                + "\"sa\":[{\"u\":\"" + _server.url(artifactPath) + "\",\"f\":3,\"c\":0,\"k\":1}],\"dl\":[]}";
    }

    private void awaitMember() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!_storage.contains("segment", "a").isMember()) {
            if (System.nanoTime() >= deadline) {
                Assert.fail("SQLite generation was not committed");
            }
            Thread.sleep(10);
        }
        Assert.assertEquals(LargeSegmentConsumerStorage.State.VALID,
                _storage.contains("segment", "a").state());
    }

    private static void awaitLog(StringWriter output) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!output.toString().contains("Large segment segment loaded at cn=1 with 1 keys from sqlite")) {
            if (System.nanoTime() >= deadline) {
                Assert.fail("SQLite load was not logged");
            }
            Thread.sleep(10);
        }
    }

    private Set<String> requestPaths() throws InterruptedException {
        Set<String> paths = new HashSet<>();
        for (RecordedRequest request = _server.takeRequest(10, TimeUnit.MILLISECONDS);
             request != null; request = _server.takeRequest(10, TimeUnit.MILLISECONDS)) {
            paths.add(request.getPath());
        }
        return paths;
    }

    private static void createValidDatabase(Path file) throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + file.toUri());
             Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA page_size = 4096");
            statement.execute("PRAGMA application_id = " + 0x464D4531);
            statement.execute("PRAGMA user_version = 1");
            statement.execute("CREATE TABLE keys (key TEXT NOT NULL PRIMARY KEY) WITHOUT ROWID");
            statement.execute("INSERT INTO keys (key) VALUES ('a')");
        }
    }

    private static void createMissingSchemaDatabase(Path file) throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + file.toUri());
             Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA application_id = " + 0x464D4531);
            statement.execute("PRAGMA user_version = 1");
            statement.execute("CREATE TABLE other (value TEXT)");
        }
    }
}
