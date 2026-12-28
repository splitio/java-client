package io.split.client;

import io.split.auth.Grant;
import io.split.auth.TokenSource;
import io.split.client.dtos.LargeSegmentDefinitionV2;
import io.split.client.utils.Json;
import io.split.storages.LargeSegmentConsumerStorage;
import io.split.storages.LargeSegmentProducerStorage;
import org.junit.After;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.Mockito;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Tests the SQLite large-segment engine. */
public class SqliteLargeSegmentStorageTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-23T00:00:00Z"), ZoneOffset.UTC);

    /** Temporary SQLite roots. */
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private LocalLargeSegmentStorageRoot _root;
    private SqliteLargeSegmentStorage _storage;

    /** Closes storage generations and the root lock. */
    @After
    public void closeStorage() {
        if (_storage != null) {
            _storage.close();
        }
        if (_root != null) {
            _root.close();
        }
    }

    /** Verifies storage lifecycle, legacy methods, state transitions, and close behavior. */
    @Test
    public void storageLifecycleAndContracts() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        Assert.assertEquals(java.util.Arrays.asList(1, 3), _storage.acceptedFormats());
        Assert.assertTrue(_storage.canAdmit("segment", 1));
        Assert.assertFalse(_storage.canAdmit("segment", -1));
        Assert.assertTrue(_storage.applySnapshot("segment", -1, 1, 1, stream("a\n"))
                instanceof LargeSegmentProducerStorage.Committed);
        commitSnapshot("other", -1, 1, "x");
        Assert.assertTrue(_storage.segmentNames().contains("segment"));

        Assert.assertTrue(_storage.setEmpty("segment", 1, 2) instanceof LargeSegmentProducerStorage.Committed);
        Assert.assertEquals(LargeSegmentConsumerStorage.State.EMPTY,
                _storage.contains("segment", "a").state());
        LargeSegmentProducerStorage.CommitToken stale = _storage.commitToken("segment");
        Assert.assertTrue(_storage.setEmpty(stale, "segment", 0, 3)
                instanceof LargeSegmentProducerStorage.StaleCommit);

        _storage.remove("segment");
        Assert.assertFalse(_storage.segmentNames().contains("segment"));
        Assert.assertEquals(LargeSegmentConsumerStorage.State.NOT_READY,
                _storage.contains("segment", "a").state());
        commitSnapshot("segment", -1, 3, "a");
        _storage.markCorrupt("segment");
        Assert.assertEquals(LargeSegmentConsumerStorage.State.CORRUPT,
                _storage.contains("segment", "a").state());
        _storage.markCorrupt("missing");
        _storage.remove("missing");

        _storage.close();
        Assert.assertFalse(_storage.canAdmit("segment", 1));
        Assert.assertEquals(LargeSegmentConsumerStorage.State.NOT_READY,
                _storage.contains("segment", "a").state());
        _storage.close();
    }

    /** Verifies a build that outlives close cannot commit a new generation. */
    @Test
    public void commitAfterCloseIsRejected() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        commitSnapshot("segment", -1, 1, "a");
        LargeSegmentProducerStorage.CommitToken token = _storage.commitToken("segment");
        _storage.close();

        LargeSegmentProducerStorage.ApplyResult result = _storage.applySnapshot(token, "segment", 1, 2, 1,
                stream("b\n"));

        Assert.assertTrue(result instanceof LargeSegmentProducerStorage.StaleCommit);
        Assert.assertTrue(_root.readState(CLOCK).segments.containsKey("segment"));
    }

    /** Verifies aggregate telemetry counts include valid and empty stores but exclude corruption. */
    @Test
    public void aggregateCountsExcludeCorruptGenerations() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        commitSnapshot("segment", -1, 1, "a", "b");
        Assert.assertTrue(_storage.setEmpty("empty", -1, 2) instanceof LargeSegmentProducerStorage.Committed);
        Assert.assertEquals(2, _storage.getSegmentCount());
        Assert.assertEquals(2, _storage.getKeyCount());

        _storage.markCorrupt("segment");

        Assert.assertEquals(1, _storage.getSegmentCount());
        Assert.assertEquals(0, _storage.getKeyCount());
    }

    /** Verifies invalid snapshot, adoption, delta, and foreign-token inputs are contained. */
    @Test
    public void invalidInputsAreContained() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        LargeSegmentProducerStorage.CommitToken foreign = new LargeSegmentProducerStorage.CommitToken() { };
        Assert.assertTrue(_storage.applySnapshot(foreign, "segment", -1, 1, 1, stream("a\n"))
                instanceof LargeSegmentProducerStorage.StaleCommit);
        Assert.assertTrue(_storage.applySnapshot(_storage.commitToken("segment"), "segment", -1, 1, -1,
                stream("a\n")) instanceof LargeSegmentProducerStorage.Invalid);
        Assert.assertTrue(_storage.adoptFile(_storage.commitToken("segment"), "segment", -1, 1, -1,
                stream("a\n")) instanceof LargeSegmentProducerStorage.Invalid);
        Assert.assertTrue(_storage.adoptFile(foreign, "segment", -1, 1, 1, stream("a\n"))
                instanceof LargeSegmentProducerStorage.StaleCommit);
        Assert.assertTrue(_storage.setEmpty(foreign, "segment", -1, 1)
                instanceof LargeSegmentProducerStorage.StaleCommit);
        byte[] oversized = new byte[251];
        java.util.Arrays.fill(oversized, (byte) 'a');
        Assert.assertTrue(_storage.applySnapshot(_storage.commitToken("segment"), "segment", -1, 1, 1,
                stream(new String(oversized, StandardCharsets.UTF_8) + "\n"))
                instanceof LargeSegmentProducerStorage.Invalid);
        Assert.assertTrue(_storage.applySnapshot(_storage.commitToken("segment"), "segment", -1, 1, 1,
                stream("a\nb\n")) instanceof LargeSegmentProducerStorage.Invalid);

        Assert.assertTrue(_storage.applyDeltaChain("segment", -1, 1, Collections.singletonList(
                new LargeSegmentProducerStorage.DeltaHop(-1, 1, stream("+a\n"))))
                instanceof LargeSegmentProducerStorage.Invalid);
        commitSnapshot("segment", -1, 1, "a");
        Assert.assertTrue(_storage.applyDeltaChain("segment", 1, 2, Collections.singletonList(
                new LargeSegmentProducerStorage.DeltaHop(1, 2, stream("invalid\n"))))
                instanceof LargeSegmentProducerStorage.Invalid);
        Assert.assertTrue(_storage.applyDeltaChain("segment", 1, 2, Collections.singletonList(
                new LargeSegmentProducerStorage.DeltaHop(99, 2, stream("+b\n"))))
                instanceof LargeSegmentProducerStorage.Invalid);
        Assert.assertTrue(_storage.applyDeltaChain("segment", 1, 2, Collections.singletonList(
                new LargeSegmentProducerStorage.DeltaHop(1, 2, stream("+b\n+a\n"))))
                instanceof LargeSegmentProducerStorage.Invalid);
        Assert.assertTrue(_storage.applyDeltaChain("segment", 1, 2, Collections.singletonList(
                new LargeSegmentProducerStorage.DeltaHop(1, 2,
                        new ByteArrayInputStream(new byte[] {'+', (byte) 0xC3, '\n'}))))
                instanceof LargeSegmentProducerStorage.Invalid);
        Assert.assertTrue(_storage.applyDeltaChain("segment", 1, 2, Collections.singletonList(
                new LargeSegmentProducerStorage.DeltaHop(1, 2, stream("+aa\n"))))
                instanceof LargeSegmentProducerStorage.Committed);
        Assert.assertTrue(_storage.contains("segment", "aa").isMember());
    }

    /** Verifies initialization failures and closed storage degrade without exceptions. */
    @Test
    public void initializationFailureIsNotReady() throws Exception {
        _root = LocalLargeSegmentStorageRoot.open(folder.getRoot().toPath().resolve("storage"), "ext4");
        TokenSource tokens = Mockito.mock(TokenSource.class);
        Mockito.when(tokens.current()).thenThrow(new io.split.auth.AuthError("test", false));
        _storage = new SqliteLargeSegmentStorage(() -> _root, tokens, CLOCK, LargeSegmentsConfig.Verification.QUICK, 10, true);

        Assert.assertEquals(LargeSegmentConsumerStorage.State.NOT_READY,
                _storage.contains("segment", "a").state());
        Assert.assertNull(_storage.commitToken("segment"));
    }

    /** Verifies WAL-backed artifacts are rejected instead of opened. */
    @Test
    public void adoptFileRejectsWalJournalMode() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        commitSnapshot("segment", -1, 1, "a");
        Path database = onlyDatabase();
        execute(database, "PRAGMA journal_mode = WAL");

        LargeSegmentProducerStorage.ApplyResult result = _storage.adoptFile(_storage.commitToken("segment"),
                "segment", 1, 2, 1, Files.newInputStream(database));

        assertInvalid(result, "sqlite_journal_mode");
    }

    /** Verifies non-ASCII lookups always bind TEXT, while a BLOB lookup misses. */
    @Test
    public void nonAsciiLookupsUseTextBinding() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        commitSnapshot("segment", -1, 1, "a", "é", "😀");

        Assert.assertTrue(_storage.contains("segment", "é").isMember());
        Assert.assertTrue(_storage.contains("segment", "😀").isMember());
        Assert.assertFalse(_storage.contains("segment", "missing").isMember());

        Path database = onlyDatabase();
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database.toUri()
                + "?immutable=1&mode=ro");
             PreparedStatement blob = connection.prepareStatement("SELECT 1 FROM keys WHERE key = ?")) {
            blob.setBytes(1, "é".getBytes(StandardCharsets.UTF_8));
            try (ResultSet result = blob.executeQuery()) {
                Assert.assertFalse(result.next());
            }
        }
    }

    /** Verifies a valid SQLite artifact is adopted and version() reports the schema version. */
    @Test
    public void adoptFileAcceptsValidArtifact() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.FULL, 1, true);
        commitSnapshot("segment", -1, 1, "a", "b");
        Path valid = onlyDatabase();

        LargeSegmentProducerStorage.ApplyResult result = _storage.adoptFile(_storage.commitToken("segment"),
                "segment", 1, 2, 2, Files.newInputStream(valid));

        Assert.assertTrue(result instanceof LargeSegmentProducerStorage.Committed);
        Assert.assertEquals(2, _storage.changeNumber("segment"));
        Assert.assertTrue(_storage.contains("segment", "a").isMember());
        Assert.assertEquals(expectedDriverVersion(), _storage.version());
    }

    /** Verifies a non-SQLite header is rejected. */
    @Test
    public void adoptFileRejectsWrongHeader() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        commitSnapshot("segment", -1, 1, "a");
        Path invalid = folder.newFile("invalid.sqlite").toPath();
        Files.write(invalid, "not-a-sqlite-file".getBytes(StandardCharsets.UTF_8));

        LargeSegmentProducerStorage.ApplyResult result = _storage.adoptFile(_storage.commitToken("segment"),
                "segment", 1, 2, 1, Files.newInputStream(invalid));

        assertInvalid(result, "sqlite_header");
        Assert.assertEquals(1, _storage.changeNumber("segment"));
    }

    /** Verifies a foreign application_id is rejected. */
    @Test
    public void adoptFileRejectsWrongApplicationId() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        commitSnapshot("segment", -1, 1, "a");
        Path database = onlyDatabase();
        execute(database, "PRAGMA application_id = 123");

        LargeSegmentProducerStorage.ApplyResult result = _storage.adoptFile(_storage.commitToken("segment"),
                "segment", 1, 2, 1, Files.newInputStream(database));

        assertInvalid(result, "sqlite_application_id");
    }

    /** Verifies an unsupported user_version is rejected. */
    @Test
    public void adoptFileRejectsUnsupportedUserVersion() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        commitSnapshot("segment", -1, 1, "a");
        Path database = onlyDatabase();
        execute(database, "PRAGMA user_version = 2");

        LargeSegmentProducerStorage.ApplyResult result = _storage.adoptFile(_storage.commitToken("segment"),
                "segment", 1, 2, 1, Files.newInputStream(database));

        assertInvalid(result, "sqlite_user_version");
    }

    /** Verifies insert-or-ignore and delete-if-present are idempotent and stale re-apply is inert. */
    @Test
    public void deltaReapplyIsIdempotent() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        commitSnapshot("segment", -1, 1, "a", "b");
        LargeSegmentProducerStorage.CommitToken token = _storage.commitToken("segment");
        List<LargeSegmentProducerStorage.DeltaHop> hop = Collections.singletonList(
                new LargeSegmentProducerStorage.DeltaHop(1, 2,
                        stream("-a\n+b\n+c\n-missing\n")));

        Assert.assertTrue(_storage.applyDeltaChain(token, "segment", 1, 2, hop)
                instanceof LargeSegmentProducerStorage.Committed);
        Assert.assertFalse(_storage.contains("segment", "a").isMember());
        Assert.assertTrue(_storage.contains("segment", "b").isMember());
        Assert.assertTrue(_storage.contains("segment", "c").isMember());

        Assert.assertTrue(_storage.applyDeltaChain(token, "segment", 1, 2, hop)
                instanceof LargeSegmentProducerStorage.StaleCommit);
        Assert.assertTrue(_storage.contains("segment", "b").isMember());
        Assert.assertTrue(_storage.contains("segment", "c").isMember());
    }

    /** Verifies the previous database is removed after a successful generation swap. */
    @Test
    public void snapshotSwapDeletesOldDatabase() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        commitSnapshot("segment", -1, 1, "a");
        Path oldDatabase = onlyDatabase();

        commitSnapshot("segment", 1, 2, "b");

        Assert.assertFalse(Files.exists(oldDatabase));
        Assert.assertFalse(Files.exists(oldDatabase.getParent()));
        Assert.assertTrue(_storage.contains("segment", "b").isMember());
    }

    /** Verifies strict ordering and declared-count enforcement during a snapshot build. */
    @Test
    public void snapshotOrderAndCountAreEnforced() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        LargeSegmentProducerStorage.CommitToken token = _storage.commitToken("segment");
        Assert.assertTrue(_storage.applySnapshot(token, "segment", -1, 1, 2, stream("b\na\n"))
                instanceof LargeSegmentProducerStorage.Invalid);

        token = _storage.commitToken("segment");
        Assert.assertTrue(_storage.applySnapshot(token, "segment", -1, 1, 2, stream("a\n"))
                instanceof LargeSegmentProducerStorage.Invalid);

        token = _storage.commitToken("segment");
        Assert.assertTrue(_storage.applySnapshot(token, "segment", -1, 1, 1,
                stream("a\rb\n")) instanceof LargeSegmentProducerStorage.Invalid);
    }

    /** Verifies readers see complete old or new generations during repeated builds. */
    @Test
    public void concurrentLookupsDuringAnotherBuild() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        commitSnapshot("segment", -1, 1, "a");
        ExecutorService executor = Executors.newFixedThreadPool(4, runnable -> {
            Thread thread = new Thread(runnable, "sqlite-lookup-test");
            thread.setDaemon(true);
            return thread;
        });
        try {
            for (int build = 0; build < 10; build++) {
                CountDownLatch start = new CountDownLatch(1);
                List<Future<Boolean>> readers = new ArrayList<>();
                for (int i = 0; i < 4; i++) {
                    readers.add(executor.submit(() -> {
                        start.await();
                        for (int j = 0; j < 100; j++) {
                            for (int generation = 0; generation < 10; generation++) {
                                LargeSegmentConsumerStorage.LookupResult result =
                                        _storage.contains("segment", generationKey(generation));
                                if (result.state() != LargeSegmentConsumerStorage.State.VALID) {
                                    return false;
                                }
                                if (result.isMember() && result.changeNumber() != generation + 2) {
                                    return false;
                                }
                            }
                        }
                        return true;
                    }));
                }
                start.countDown();
                commitSnapshot("segment", build + 1, build + 2, snapshotKeys(build));
                for (Future<Boolean> reader : readers) {
                    Assert.assertTrue(reader.get(5, TimeUnit.SECONDS));
                }
            }
        } finally {
            executor.shutdownNow();
        }
    }

    /** Verifies persisted generations are recovered with their engine version. */
    @Test
    public void persistedGenerationIsRecovered() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        commitSnapshot("segment", -1, 7, "a", "b");
        Assert.assertEquals(1, _root.readState(CLOCK).segments.size());
        LocalLargeSegmentStorageRoot.SegmentState saved = _root.readState(CLOCK).segments.get("segment");
        Assert.assertEquals(7, saved.cn);
        Assert.assertEquals(2, saved.keys);
        Assert.assertEquals(1, saved.store.build);
        Assert.assertTrue(Files.exists(_root.path().resolve("segments")
                .resolve(LocalLargeSegmentStorageRoot.segmentDirectoryName("segment"))
                .resolve("7-1").resolve("keys.sqlite")));
        Path orphan = _root.path().resolve("segments")
                .resolve(LocalLargeSegmentStorageRoot.segmentDirectoryName("segment")).resolve("999-99");
        Files.createDirectories(orphan);
        Files.write(orphan.resolve("keys.sqlite"), new byte[] {1});
        _storage.close();
        _root.close();

        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        Assert.assertNotNull(_storage.commitToken("segment"));
        Assert.assertEquals(1, _root.readState(CLOCK).segments.size());
        Assert.assertTrue(Files.exists(_root.path().resolve("segments")
                .resolve(LocalLargeSegmentStorageRoot.segmentDirectoryName("segment"))
                .resolve("7-1").resolve("keys.sqlite")));
        Assert.assertTrue(_storage.contains("segment", "a").isMember());
        Assert.assertFalse(Files.exists(orphan));
        Assert.assertEquals(7, _storage.changeNumber("segment"));
        Assert.assertTrue(_storage.contains("segment", "a").isMember());
        Assert.assertEquals(expectedDriverVersion(), _storage.version());
    }

    /** Verifies corrupt generations are not restored as empty or valid after restart. */
    @Test
    public void corruptGenerationIsNotRecovered() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        commitSnapshot("segment", -1, 7, "a");
        _storage.markCorrupt("segment");
        Assert.assertTrue(_root.readState(CLOCK).segments.isEmpty());
        _storage.close();
        _root.close();

        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);

        Assert.assertEquals(LargeSegmentConsumerStorage.State.NOT_READY,
                _storage.contains("segment", "a").state());
        Assert.assertEquals(-1, _storage.changeNumber("segment"));
    }

    /** Verifies a failed metadata handoff keeps the previous database and generation live. */
    @Test
    public void metadataFailureKeepsPreviousGeneration() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        commitSnapshot("segment", -1, 1, "a");
        Path previous = onlyDatabase();
        Files.createDirectory(_root.path().resolve("state.json.tmp"));

        LargeSegmentProducerStorage.ApplyResult result = _storage.applySnapshot(
                _storage.commitToken("segment"), "segment", 1, 2, 1, stream("b\n"));

        Assert.assertTrue(result instanceof LargeSegmentProducerStorage.Error);
        Assert.assertEquals("state_error", ((LargeSegmentProducerStorage.Error) result).reason());
        Assert.assertTrue(Files.exists(previous));
        Assert.assertTrue(_storage.contains("segment", "a").isMember());
        Assert.assertFalse(_storage.contains("segment", "b").isMember());
        Assert.assertEquals(previous, onlyDatabase());
    }

    /** Verifies key-count and read-pool index arithmetic at integer boundaries. */
    @Test
    public void numericBoundariesAreContained() throws Exception {
        Assert.assertEquals(Integer.MAX_VALUE, SqliteLargeSegmentStorage.checkedKeyCount(Integer.MAX_VALUE));
        try {
            SqliteLargeSegmentStorage.checkedKeyCount((long) Integer.MAX_VALUE + 1);
            Assert.fail("Expected an invalid key count");
        } catch (SqliteLargeSegmentStorage.InvalidContentException expected) {
            Assert.assertNotNull(expected);
        }
        Assert.assertEquals(0, SqliteLargeSegmentStorage.poolIndex(Integer.MIN_VALUE, 2));
        Assert.assertEquals(1, SqliteLargeSegmentStorage.poolIndex(Integer.MIN_VALUE, 3));
    }

    /** Verifies failed writes roll back empty/remove while corrupt remains effective with deferred cleanup. */
    @Test
    public void metadataFailurePreservesLifecycleContracts() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        commitSnapshot("segment", -1, 1, "a");
        Files.createDirectory(_root.path().resolve("state.json.tmp"));

        Assert.assertTrue(_storage.setEmpty("segment", 1, 2) instanceof LargeSegmentProducerStorage.Error);
        Assert.assertTrue(_storage.contains("segment", "a").isMember());
        _storage.remove("segment");
        Assert.assertTrue(_storage.contains("segment", "a").isMember());
        _storage.markCorrupt("segment");
        _storage.markCorrupt("segment");
        Assert.assertEquals(LargeSegmentConsumerStorage.State.CORRUPT,
                _storage.contains("segment", "a").state());
    }

    /** Verifies read failures retain their causes and close failures are contained. */
    @Test
    public void ioAndCleanupFailuresAreContained() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        Assert.assertTrue(_storage.applySnapshot(_storage.commitToken("segment"), "segment", -1, 1, -1,
                failingInput(true)) instanceof LargeSegmentProducerStorage.Invalid);
        Assert.assertTrue(_storage.applyDeltaChain("segment", -1, 1, java.util.Arrays.asList(
                new LargeSegmentProducerStorage.DeltaHop(-1, 1, failingInput(true)),
                new LargeSegmentProducerStorage.DeltaHop(-1, 1, null), null))
                instanceof LargeSegmentProducerStorage.Invalid);
        Assert.assertTrue(_storage.applySnapshot(_storage.commitToken("segment"), "segment", -1, 1, 1,
                failingInput(false)) instanceof LargeSegmentProducerStorage.Error);
        Assert.assertTrue(_storage.adoptFile(_storage.commitToken("segment"), "segment", -1, 1, 1,
                failingInput(false)) instanceof LargeSegmentProducerStorage.Error);

        commitSnapshot("segment", -1, 1, "a");
        Assert.assertTrue(_storage.applyDeltaChain("segment", 1, 2, Collections.singletonList(
                new LargeSegmentProducerStorage.DeltaHop(1, 2, failingInput(false))))
                instanceof LargeSegmentProducerStorage.Error);
    }

    /** Verifies full verification is also applied to delta-built databases. */
    @Test
    public void fullVerificationAppliesToDeltas() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.FULL, 1, true);
        commitSnapshot("segment", -1, 1, "a");
        Assert.assertTrue(_storage.applyDeltaChain("segment", 1, 2, Collections.singletonList(
                new LargeSegmentProducerStorage.DeltaHop(1, 2, stream("+b\n"))))
                instanceof LargeSegmentProducerStorage.Committed);
        Assert.assertTrue(_storage.contains("segment", "b").isMember());
    }

    /** Verifies quick artifact validation still requires the keys table and key column. */
    @Test
    public void adoptFileRejectsMissingKeysSchema() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        Path database = folder.newFile("missing-schema.sqlite").toPath();
        execute(database, "PRAGMA application_id = 1179469105");
        execute(database, "PRAGMA user_version = 1");
        execute(database, "CREATE TABLE other (value TEXT)");

        LargeSegmentProducerStorage.ApplyResult result = _storage.adoptFile(_storage.commitToken("segment"),
                "segment", -1, 1, 0, Files.newInputStream(database));

        assertInvalid(result, "sqlite_schema");
    }

    /** Verifies startup quick-classifies persisted generations and removes unexpected artifacts only. */
    @Test
    public void startupClassificationAndGarbageCollection() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        commitSnapshot("segment", -1, 7, "a");
        Assert.assertTrue(_storage.setEmpty("empty", -1, 3) instanceof LargeSegmentProducerStorage.Committed);
        Path generation = onlyDatabase().getParent();
        Path orphanGeneration = generation.getParent().resolve("999-999");
        Files.createDirectories(orphanGeneration);
        Files.write(orphanGeneration.resolve("keys.sqlite"), new byte[] {1});
        Path unexpectedFile = generation.getParent().resolve("unexpected");
        Files.write(unexpectedFile, new byte[] {1});
        Path orphanSegment = _root.path().resolve("segments").resolve("orphan");
        Files.createDirectories(orphanSegment);
        Files.write(orphanSegment.resolve("keys.sqlite"), new byte[] {1});
        Files.createDirectories(_root.path().resolve("tmp").resolve("abandoned"));
        reopenStorage(LargeSegmentsConfig.Verification.QUICK, 10, CLOCK, SqliteLargeSegmentStorage.WriteHooks.NONE);
        Assert.assertNotNull(_storage.commitToken("segment"));

        Assert.assertTrue(_storage.contains("segment", "a").isMember());
        Assert.assertEquals(7, _storage.changeNumber("segment"));
        Assert.assertEquals(LargeSegmentConsumerStorage.State.EMPTY, _storage.contains("empty", "a").state());
        Assert.assertFalse(Files.exists(orphanGeneration));
        Assert.assertFalse(Files.exists(unexpectedFile));
        Assert.assertFalse(Files.exists(orphanSegment));
        Assert.assertFalse(Files.exists(_root.path().resolve("tmp")));
        Assert.assertTrue(Files.exists(_root.path().resolve("LOCK")));
        Assert.assertTrue(Files.exists(_root.path().resolve("layout.json")));
        Assert.assertEquals(2, _root.readState(CLOCK).segments.size());
    }

    /** Verifies a corrupt persisted database is removed and replaced by a fresh valid generation. */
    @Test
    public void corruptStartupGenerationIsDeletedAndRebuilt() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        commitSnapshot("segment", -1, 7, "a");
        Path generation = onlyDatabase().getParent();
        commitSnapshot("missing", -1, 4, "c");
        Path missingGeneration = _root.path().resolve("segments")
                .resolve(LocalLargeSegmentStorageRoot.segmentDirectoryName("missing"))
                .resolve(LocalLargeSegmentStorageRoot.generationDirectoryName(4, 2));
        _storage.close();
        Files.write(generation.resolve("keys.sqlite"), new byte[] {1, 2, 3});
        Files.delete(missingGeneration.resolve("keys.sqlite"));
        reopenStorage(LargeSegmentsConfig.Verification.QUICK, 10, CLOCK, SqliteLargeSegmentStorage.WriteHooks.NONE);
        Assert.assertNotNull(_storage.commitToken("segment"));

        Assert.assertEquals(LargeSegmentConsumerStorage.State.NOT_READY,
                _storage.contains("segment", "a").state());
        Assert.assertEquals(LargeSegmentConsumerStorage.State.NOT_READY,
                _storage.contains("missing", "c").state());
        Assert.assertFalse(Files.exists(generation));
        Assert.assertFalse(Files.exists(missingGeneration));
        Assert.assertTrue(_root.readState(CLOCK).segments.isEmpty());
        commitSnapshot("segment", -1, 8, "b");
        Assert.assertTrue(_storage.contains("segment", "b").isMember());
    }

    /** Verifies stale full checks are single-flight and cached by the verification timestamp. */
    @Test
    public void ensureFreshIsSingleFlightAndCached() throws Exception {
        MutableClock clock = new MutableClock();
        AtomicInteger checks = new AtomicInteger();
        AtomicBoolean block = new AtomicBoolean();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        newStorage(LargeSegmentsConfig.Verification.FULL, 60_000, true, clock,
                verificationHooks(checks, block, entered, release));
        commitSnapshot("segment", -1, 1, "a");
        Assert.assertEquals(1, checks.get());
        clock.advance(3_600_000);
        block.set(true);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> first = executor.submit(() -> _storage.ensureFresh("segment"));
            AtomicBoolean secondResult = new AtomicBoolean(true);
            CountDownLatch secondStarted = new CountDownLatch(1);
            Future<?> second = executor.submit(() -> {
                secondStarted.countDown();
                secondResult.set(_storage.ensureFresh("segment"));
            });
            Assert.assertTrue(entered.await(5, TimeUnit.SECONDS));
            Assert.assertEquals(2, checks.get());
            Assert.assertTrue(secondStarted.await(5, TimeUnit.SECONDS));
            second.cancel(true);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (secondResult.get() && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            Assert.assertFalse(secondResult.get());
            release.countDown();
            Assert.assertTrue(first.get(5, TimeUnit.SECONDS));
            Assert.assertTrue(_storage.ensureFresh("segment"));
            Assert.assertEquals(2, checks.get());
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    /** Verifies a failed freshness check drops the corrupt generation and permits a valid rebuild. */
    @Test
    public void failedFreshnessCheckDropsCorruptGeneration() throws Exception {
        MutableClock clock = new MutableClock();
        newStorage(LargeSegmentsConfig.Verification.FULL, 60_000, true, clock,
                SqliteLargeSegmentStorage.WriteHooks.NONE);
        commitSnapshot("segment", -1, 1, "a");
        Path generation = onlyDatabase().getParent();
        execute(onlyDatabase(), "DROP TABLE keys");
        clock.advance(3_600_000);

        Assert.assertFalse(_storage.ensureFresh("segment"));
        Assert.assertEquals(LargeSegmentConsumerStorage.State.CORRUPT,
                _storage.contains("segment", "a").state());
        Assert.assertFalse(Files.exists(generation));
        Assert.assertTrue(_root.readState(clock).segments.isEmpty());
        commitSnapshot("segment", -1, 2, "b");
        Assert.assertTrue(_storage.contains("segment", "b").isMember());
    }

    /** Verifies local verification I/O failures are contained and mark the generation corrupt. */
    @Test
    public void freshnessCheckIoFailureIsContained() throws Exception {
        MutableClock clock = new MutableClock();
        AtomicBoolean fail = new AtomicBoolean();
        newStorage(LargeSegmentsConfig.Verification.FULL, 60_000, true, clock, failingVerificationHook(fail));
        commitSnapshot("segment", -1, 1, "a");
        clock.advance(3_600_000);
        fail.set(true);

        Assert.assertFalse(_storage.ensureFresh("segment"));
        Assert.assertEquals(LargeSegmentConsumerStorage.State.CORRUPT,
                _storage.contains("segment", "a").state());
    }

    /** Verifies freshness checks handle null, missing, empty, and closed storage inputs. */
    @Test
    public void ensureFreshBoundaryInputsAreContained() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.FULL, 60_000, true);
        Assert.assertFalse(_storage.ensureFresh(null));
        Assert.assertFalse(_storage.ensureFresh("missing"));
        Assert.assertTrue(_storage.setEmpty("empty", -1, 1) instanceof LargeSegmentProducerStorage.Committed);
        Assert.assertTrue(_storage.ensureFresh("empty"));
    }

    /** Verifies verification handles generation changes, failed futures, and thread interruption. */
    @Test
    public void freshnessFailuresAndSlotChangesAreContained() throws Exception {
        MutableClock clock = new MutableClock();
        newStorage(LargeSegmentsConfig.Verification.FULL, 60_000, true, clock,
                SqliteLargeSegmentStorage.WriteHooks.NONE);
        commitSnapshot("segment", -1, 1, "a");
        java.lang.reflect.Field segmentsField = SqliteLargeSegmentStorage.class.getDeclaredField("_segments");
        segmentsField.setAccessible(true);
        java.util.Map<?, ?> slots = (java.util.Map<?, ?>) segmentsField.get(_storage);
        Object slot = slots.get("segment");
        Object generation = ((java.util.concurrent.atomic.AtomicReference<?>) slot).get();
        java.lang.reflect.Method verifyFresh = SqliteLargeSegmentStorage.class.getDeclaredMethod("verifyFresh",
                String.class, java.util.concurrent.atomic.AtomicReference.class, generation.getClass());
        verifyFresh.setAccessible(true);
        Assert.assertTrue((Boolean) verifyFresh.invoke(_storage, "segment", slot, generation));
        commitSnapshot("segment", 1, 2, "b");
        Assert.assertFalse((Boolean) verifyFresh.invoke(_storage, "segment", slot, generation));
        java.lang.reflect.Field executorField = SqliteLargeSegmentStorage.class.getDeclaredField("_verificationExecutor");
        executorField.setAccessible(true);
        ExecutorService verifier = (ExecutorService) executorField.get(_storage);
        verifier.shutdownNow();
        Assert.assertTrue(verifier.awaitTermination(5, TimeUnit.SECONDS));
        clock.advance(3_600_000);
        java.lang.reflect.Field checksField = SqliteLargeSegmentStorage.class.getDeclaredField("_freshChecks");
        checksField.setAccessible(true);
        @SuppressWarnings("unchecked")
        java.util.Map<String, java.util.concurrent.CompletableFuture<Boolean>> checks =
                (java.util.Map<String, java.util.concurrent.CompletableFuture<Boolean>>) checksField.get(_storage);
        java.util.concurrent.CompletableFuture<Boolean> failed = new java.util.concurrent.CompletableFuture<>();
        failed.completeExceptionally(new IOException("injected verification failure"));
        checks.put("segment", failed);
        Assert.assertFalse(_storage.ensureFresh("segment"));
        checks.clear();
    }

    /** Verifies close preserves interruption while stopping the background verifier. */
    @Test
    public void closeDuringVerificationPreservesInterruption() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.FULL, 60_000, true);
        commitSnapshot("segment", -1, 1, "a");
        Thread.currentThread().interrupt();
        try {
            _storage.close();
        } finally {
            Assert.assertTrue(Thread.interrupted());
        }
        Assert.assertFalse(_storage.verifyNextSegment());
    }

    /** Verifies the background verifier checks a stale segment and quick mode disables it. */
    @Test
    public void backgroundVerificationHonorsModeAndInterval() throws Exception {
        MutableClock clock = new MutableClock();
        AtomicInteger checks = new AtomicInteger();
        newStorage(LargeSegmentsConfig.Verification.FULL, 60_000, true, clock,
                verificationHooks(checks, new AtomicBoolean(), new CountDownLatch(0), new CountDownLatch(0)));
        commitSnapshot("segment", -1, 1, "a");
        clock.advance(3_600_000);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (checks.get() < 2 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        Assert.assertEquals(2, checks.get());
        _storage.close();
        _root.close();

        newStorage(LargeSegmentsConfig.Verification.QUICK, 60_000, true, clock,
                verificationHooks(checks, new AtomicBoolean(), new CountDownLatch(0), new CountDownLatch(0)));
        commitSnapshot("quick", -1, 1, "a");
        clock.advance(3_600_000);
        Assert.assertTrue(_storage.ensureFresh("quick"));
        Assert.assertFalse(_storage.verifyNextSegment());
        Assert.assertEquals(2, checks.get());
    }

    /** Verifies JDBC initialization failures close resources and mark only the failed generation corrupt. */
    @Test
    public void lookupInitializationFailureIsContained() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        commitSnapshot("segment", -1, 1, "a");
        Path generation = onlyDatabase().getParent();
        execute(onlyDatabase(), "DROP TABLE keys");

        LargeSegmentConsumerStorage.LookupResult result = _storage.contains("segment", "a");

        Assert.assertEquals(LargeSegmentConsumerStorage.State.CORRUPT, result.state());
        Assert.assertEquals(1, result.changeNumber());
        Assert.assertFalse(Files.exists(generation));
        Assert.assertTrue(_root.readState(CLOCK).segments.isEmpty());
        commitSnapshot("segment", -1, 2, "b");
        Assert.assertTrue(_storage.contains("segment", "b").isMember());
    }

    /** Verifies a post-publish retirement failure cannot delete the committed generation. */
    @Test
    public void publishFailureKeepsCommittedGeneration() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        commitSnapshot("segment", -1, 1, "a");
        replaceStorage(hooksAfterPublishFailure());

        LargeSegmentProducerStorage.ApplyResult result = _storage.applySnapshot(_storage.commitToken("segment"),
                "segment", 1, 2, 1, stream("b\n"));

        Assert.assertTrue(result instanceof LargeSegmentProducerStorage.Committed);
        Assert.assertTrue(_storage.contains("segment", "b").isMember());
        Assert.assertEquals(2, _storage.changeNumber("segment"));
        Assert.assertTrue(Files.exists(onlyDatabase()));
        assertTemporaryDirectoryEmpty();
    }

    /** Verifies stale commit tokens cannot publish a temporary generation. */
    @Test
    public void staleCommitCleansTemporaryBuild() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        LargeSegmentProducerStorage.CommitToken token = _storage.commitToken("segment");
        commitSnapshot("segment", -1, 1, "a");

        LargeSegmentProducerStorage.ApplyResult result = _storage.applySnapshot(token, "segment", -1, 2, 1,
                stream("b\n"));

        Assert.assertTrue(result instanceof LargeSegmentProducerStorage.StaleCommit);
        Assert.assertTrue(_storage.contains("segment", "a").isMember());
        assertTemporaryDirectoryEmpty();
    }

    /** Verifies retirement cleanup failures are contained and the new generation remains live. */
    @Test
    public void retirementCleanupFailureIsContained() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        commitSnapshot("segment", -1, 1, "a");
        Path previousDirectory = onlyDatabase().getParent();
        replaceStorage(hooksDeleteFailure(previousDirectory));

        LargeSegmentProducerStorage.ApplyResult result = _storage.applySnapshot(_storage.commitToken("segment"),
                "segment", 1, 2, 1, stream("b\n"));

        Assert.assertTrue(result instanceof LargeSegmentProducerStorage.Committed);
        Assert.assertTrue(_storage.contains("segment", "b").isMember());
        Assert.assertTrue(Files.exists(previousDirectory));
    }

    /** Verifies a post-rename directory-sync failure cleans the unpublished generation. */
    @Test
    public void directoryFsyncFailureKeepsPreviousGeneration() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        commitSnapshot("segment", -1, 1, "a");
        Path previous = onlyDatabase();
        replaceStorage(hooksAfterRenameFailure());

        LargeSegmentProducerStorage.ApplyResult result = _storage.applySnapshot(_storage.commitToken("segment"),
                "segment", 1, 2, 1, stream("b\n"));

        Assert.assertTrue(result instanceof LargeSegmentProducerStorage.Error);
        Assert.assertTrue(Files.exists(previous));
        Assert.assertTrue(_storage.contains("segment", "a").isMember());
        Assert.assertEquals(previous, onlyDatabase());
        assertTemporaryDirectoryEmpty();
    }

    /** Verifies an fsync failure leaves the previous generation and root metadata intact. */
    @Test
    public void fsyncFailureKeepsPreviousGeneration() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        commitSnapshot("segment", -1, 1, "a");
        Path previous = onlyDatabase();
        replaceStorage(hooks(true, false));

        LargeSegmentProducerStorage.ApplyResult result = _storage.applySnapshot(_storage.commitToken("segment"),
                "segment", 1, 2, 1, stream("b\n"));

        Assert.assertTrue(result instanceof LargeSegmentProducerStorage.Error);
        Assert.assertTrue(Files.exists(previous));
        Assert.assertTrue(_storage.contains("segment", "a").isMember());
        Assert.assertEquals(previous, onlyDatabase());
        assertTemporaryDirectoryEmpty();
    }

    /** Verifies a rename failure leaves the previous generation and root metadata intact. */
    @Test
    public void renameFailureKeepsPreviousGeneration() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        commitSnapshot("segment", -1, 1, "a");
        Path previous = onlyDatabase();
        replaceStorage(hooks(false, true));

        LargeSegmentProducerStorage.ApplyResult result = _storage.applySnapshot(_storage.commitToken("segment"),
                "segment", 1, 2, 1, stream("b\n"));

        Assert.assertTrue(result instanceof LargeSegmentProducerStorage.Error);
        Assert.assertTrue(Files.exists(previous));
        Assert.assertTrue(_storage.contains("segment", "a").isMember());
        Assert.assertEquals(previous, onlyDatabase());
        assertTemporaryDirectoryEmpty();
    }

    /** Verifies stream close failures cannot delete a newly committed or previous live generation. */
    @Test
    public void closeFailureDoesNotDeleteLiveGeneration() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        commitSnapshot("segment", -1, 1, "a");
        Path previous = onlyDatabase();

        LargeSegmentProducerStorage.ApplyResult snapshot = _storage.applySnapshot(_storage.commitToken("segment"),
                "segment", 1, 2, 1, failingClose(stream("b\n")));
        Assert.assertTrue(snapshot instanceof LargeSegmentProducerStorage.Error);
        Assert.assertTrue(Files.exists(previous));
        Assert.assertTrue(_storage.contains("segment", "a").isMember());

        LargeSegmentProducerStorage.ApplyResult adopted = _storage.adoptFile(_storage.commitToken("segment"),
                "segment", 1, 2, 1, failingClose(Files.newInputStream(previous)));
        Assert.assertTrue(adopted instanceof LargeSegmentProducerStorage.Error);
        Assert.assertTrue(Files.exists(previous));
        Assert.assertTrue(_storage.contains("segment", "a").isMember());
        Assert.assertEquals(previous, onlyDatabase());
    }

    /** Verifies artifacts with non-BINARY key collation are rejected in quick mode. */
    @Test
    public void adoptFileRejectsNoCaseCollation() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        Path database = folder.newFile("nocase.sqlite").toPath();
        execute(database, "PRAGMA application_id = 1179469105");
        execute(database, "PRAGMA user_version = 1");
        execute(database, "CREATE TABLE keys (key TEXT NOT NULL PRIMARY KEY COLLATE NOCASE, note TEXT COLLATE BINARY) WITHOUT ROWID");
        execute(database, "CREATE INDEX binary_key_index ON keys(key)");

        LargeSegmentProducerStorage.ApplyResult result = _storage.adoptFile(_storage.commitToken("segment"),
                "segment", -1, 1, 0, Files.newInputStream(database));

        assertInvalid(result, "sqlite_schema");
    }

    /** Verifies additional non-key indexes do not interfere with schema validation. */
    @Test
    public void adoptFileAllowsAdditionalIndexes() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        Path database = folder.newFile("additional-index.sqlite").toPath();
        execute(database, "PRAGMA application_id = 1179469105");
        execute(database, "PRAGMA user_version = 1");
        execute(database, "CREATE TABLE keys (key TEXT NOT NULL PRIMARY KEY, note TEXT) WITHOUT ROWID");
        execute(database, "CREATE INDEX note_index ON keys(note)");
        execute(database, "INSERT INTO keys (key, note) VALUES ('a', 'note')");

        LargeSegmentProducerStorage.ApplyResult result = _storage.adoptFile(_storage.commitToken("segment"),
                "segment", -1, 1, 1, Files.newInputStream(database));

        Assert.assertTrue(result instanceof LargeSegmentProducerStorage.Committed);
        Assert.assertTrue(_storage.contains("segment", "a").isMember());
    }

    /** Verifies oversized persisted counts are rejected with a recoverable not-ready state. */
    @Test
    public void oversizedPersistedCountIsNotRecovered() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        commitSnapshot("segment", -1, 1, "a");
        Path state = _root.path().resolve("state.json");
        String json = new String(Files.readAllBytes(state), StandardCharsets.UTF_8);
        Files.write(state, json.replace("\"keys\":1", "\"keys\":2147483648")
                .getBytes(StandardCharsets.UTF_8));
        _storage.close();
        _root.close();

        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);

        Assert.assertEquals(LargeSegmentConsumerStorage.State.NOT_READY,
                _storage.contains("segment", "a").state());
    }

    /** Verifies negative persisted counts are rejected instead of restoring an empty segment. */
    @Test
    public void negativePersistedCountIsNotRecovered() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        commitSnapshot("segment", -1, 1, "a");
        Path state = _root.path().resolve("state.json");
        String json = new String(Files.readAllBytes(state), StandardCharsets.UTF_8);
        Files.write(state, json.replace("\"keys\":1", "\"keys\":-1").getBytes(StandardCharsets.UTF_8));
        _storage.close();
        _root.close();

        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);

        Assert.assertEquals(LargeSegmentConsumerStorage.State.NOT_READY,
                _storage.contains("segment", "a").state());
    }

    /** Verifies failed validation attempts do not consume full-verification intervals. */
    @Test
    public void verificationCounterAdvancesOnlyAfterCommit() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 2, true);
        Assert.assertEquals(0, _storage.completedBuildCount());
        Assert.assertTrue(_storage.applySnapshot(_storage.commitToken("segment"), "segment", -1, 1, 2,
                stream("a\n")) instanceof LargeSegmentProducerStorage.Invalid);
        Assert.assertEquals(0, _storage.completedBuildCount());

        commitSnapshot("segment", -1, 1, "a");
        Assert.assertEquals(1, _storage.completedBuildCount());
        Assert.assertTrue(_storage.adoptFile(_storage.commitToken("segment"), "segment", 1, 2, 1,
                stream("not-sqlite")) instanceof LargeSegmentProducerStorage.Invalid);
        Assert.assertEquals(1, _storage.completedBuildCount());
        Assert.assertTrue(_storage.applyDeltaChain("segment", 1, 2, Collections.singletonList(
                new LargeSegmentProducerStorage.DeltaHop(1, 2, stream("+b\n"))))
                instanceof LargeSegmentProducerStorage.Committed);
        Assert.assertEquals(2, _storage.completedBuildCount());
    }

    /** Verifies metadata-poor custom loaders report unknown rather than a truncated package version. */
    @Test
    public void metadataPoorDriverVersionIsUnknown() {
        ClassLoader metadataFree = new ClassLoader(ClassLoader.getSystemClassLoader()) {
            @Override
            public InputStream getResourceAsStream(String name) {
                return null;
            }
        };
        java.sql.Driver driver = (java.sql.Driver) java.lang.reflect.Proxy.newProxyInstance(metadataFree,
                new Class<?>[] {java.sql.Driver.class}, (proxy, method, args) -> null);

        Assert.assertEquals("unknown", SqliteLargeSegmentStorage.sqliteDriverVersion(driver));
    }

    /** Verifies disk estimation includes the committed delta base and ENOSPC leaves the old store live. */
    @Test
    public void diskSpaceCheckIncludesCommittedDeltaBase() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        commitSnapshot("segment", -1, 1, "a");
        LargeSegmentDefinitionV2.File delta = new LargeSegmentDefinitionV2.File();
        delta.format = 2;
        delta.size = 1;
        Assert.assertTrue(_storage.hasDiskSpace("segment", delta));

        delta.size = Long.MAX_VALUE;
        Assert.assertFalse(_storage.hasDiskSpace("segment", delta));
        Assert.assertTrue(_storage.contains("segment", "a").isMember());
        Assert.assertFalse(_storage.hasDiskSpace("segment", null));
        Assert.assertFalse(_storage.hasDiskSpace(null, null));
        LargeSegmentDefinitionV2.File absentSize = Json.fromJson("{\"f\":0}", LargeSegmentDefinitionV2.File.class);
        Assert.assertEquals(io.split.client.largesegments.LargeSegmentContentClient.DEFAULT_MAX_CONTENT_BYTES,
                SqliteLargeSegmentStorage.estimatedDownloadBytes(absentSize));
    }

    /** Verifies disk diagnostics remain bounded by the segment cap. */
    @Test
    public void diskSpaceDiagnosticsAreBounded() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        LargeSegmentDefinitionV2.File oversized = new LargeSegmentDefinitionV2.File();
        oversized.size = Long.MAX_VALUE;
        for (int i = 0; i < 10_000; i++) {
            String name = "segment-" + i;
            Assert.assertNotNull(_storage.commitToken(name));
            Assert.assertFalse(_storage.hasDiskSpace(name, oversized));
        }
        Assert.assertEquals(10_000, _storage.diskSpaceDiagnosticCount());
        Assert.assertFalse(_storage.hasDiskSpace("segment-0", null));
        Assert.assertEquals(10_000, _storage.diskSpaceDiagnosticCount());
        Assert.assertFalse(_storage.hasDiskSpace("segment-overflow", oversized));
        Assert.assertEquals(10_000, _storage.diskSpaceDiagnosticCount());
    }

    /** Verifies disk diagnostics cannot cross a removed and recreated slot identity. */
    @Test
    public void diskDiagnosticsRequireTheSameSlotIdentity() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        Assert.assertNotNull(_storage.commitToken("segment"));
        java.lang.reflect.Field segmentsField = SqliteLargeSegmentStorage.class.getDeclaredField("_segments");
        segmentsField.setAccessible(true);
        java.util.Map<?, ?> slots = (java.util.Map<?, ?>) segmentsField.get(_storage);
        java.util.concurrent.atomic.AtomicReference<?> oldSlot =
                (java.util.concurrent.atomic.AtomicReference<?>) slots.get("segment");
        java.lang.reflect.Method rejected = SqliteLargeSegmentStorage.class.getDeclaredMethod("diskSpaceRejected",
                String.class, java.util.concurrent.atomic.AtomicReference.class, Throwable.class);
        rejected.setAccessible(true);
        _storage.remove("segment");
        Assert.assertNotNull(_storage.commitToken("segment"));
        rejected.invoke(_storage, "segment", oldSlot, new IOException("stale"));
        Assert.assertEquals(0, _storage.diskSpaceDiagnosticCount());
        rejected.invoke(_storage, "segment", slots.get("segment"), new IOException("current"));
        Assert.assertEquals(1, _storage.diskSpaceDiagnosticCount());
        java.lang.reflect.Method cleared = SqliteLargeSegmentStorage.class.getDeclaredMethod("clearDiskSpaceDiagnostic",
                String.class, java.util.concurrent.atomic.AtomicReference.class);
        cleared.setAccessible(true);
        cleared.invoke(_storage, "segment", oldSlot);
        Assert.assertEquals(1, _storage.diskSpaceDiagnosticCount());
        cleared.invoke(_storage, "segment", slots.get("segment"));
        Assert.assertEquals(0, _storage.diskSpaceDiagnosticCount());
    }

    /** Verifies removal clears disk diagnostics and obsolete checks cannot reinsert them. */
    @Test
    public void removeClearsDiskSpaceDiagnostics() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        commitSnapshot("segment", -1, 1, "a");
        LargeSegmentDefinitionV2.File oversized = new LargeSegmentDefinitionV2.File();
        oversized.size = Long.MAX_VALUE;
        Assert.assertFalse(_storage.hasDiskSpace("segment", oversized));
        Assert.assertEquals(1, _storage.diskSpaceDiagnosticCount());
        Assert.assertFalse(_storage.hasDiskSpace("segment", null));
        Assert.assertEquals(1, _storage.diskSpaceDiagnosticCount());

        _storage.remove("segment");
        Assert.assertEquals(0, _storage.diskSpaceDiagnosticCount());
        Assert.assertFalse(_storage.hasDiskSpace("segment", oversized));
        Assert.assertEquals(0, _storage.diskSpaceDiagnosticCount());
    }

    /** Verifies closed storage rejects creation of temporary download directories. */
    @Test
    public void closedStorageRejectsTemporaryDownloadDirectory() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        Assert.assertTrue(_storage.contains("segment", "a").state()
                == LargeSegmentConsumerStorage.State.NOT_READY);
        _storage.close();
        Assert.assertFalse(_storage.hasDiskSpace("segment", new LargeSegmentDefinitionV2.File()));
        try {
            _storage.createDownloadDirectory("segment");
            Assert.fail("Expected storage_unavailable");
        } catch (IOException expected) {
            Assert.assertEquals("storage_unavailable", expected.getMessage());
        }
    }

    /** Verifies null segment names never escape as unchecked host exceptions. */
    @Test
    public void nullNamesAreContained() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        Assert.assertEquals(LargeSegmentConsumerStorage.State.NOT_READY, _storage.contains(null, "a").state());
        Assert.assertEquals(-1, _storage.changeNumber(null));
        Assert.assertNull(_storage.commitToken(null));
        Assert.assertFalse(_storage.canAdmit(null, 1));
        Assert.assertTrue(_storage.applySnapshot(null, -1, 1, 1, stream("a\n"))
                instanceof LargeSegmentProducerStorage.Invalid);
        Assert.assertTrue(_storage.adoptFile(null, null, -1, 1, 1, stream("a\n"))
                instanceof LargeSegmentProducerStorage.Invalid);
        Assert.assertTrue(_storage.applyDeltaChain(null, -1, 1, Collections.emptyList())
                instanceof LargeSegmentProducerStorage.Invalid);
        Assert.assertTrue(_storage.applyDeltaChain("segment", -1, 1, null)
                instanceof LargeSegmentProducerStorage.Invalid);
        Assert.assertTrue(_storage.setEmpty(null, -1, 1) instanceof LargeSegmentProducerStorage.StaleCommit);
        _storage.remove(null);
        _storage.markCorrupt(null);
    }

    /** Verifies storage slots are capped and existing names remain usable at the cap. */
    @Test
    public void segmentSlotsAreBounded() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        for (int i = 0; i < 10_000; i++) {
            Assert.assertNotNull(_storage.commitToken("segment-" + i));
        }
        Assert.assertNotNull(_storage.commitToken("segment-0"));
        Assert.assertNull(_storage.commitToken("segment-overflow"));
        Assert.assertTrue(_storage.isCapacityExceeded(null, "segment-overflow"));
        Assert.assertFalse(_storage.isCapacityExceeded(_storage.commitToken("segment-0"), "segment-overflow"));
    }

    /** Verifies default storage capabilities preserve existing implementations. */
    @Test
    public void defaultStorageCapabilitiesAreSafe() throws Exception {
        LargeSegmentConsumerStorage consumer = (name, key) -> null;
        Assert.assertFalse(consumer.isEngineMissing());
        io.split.client.largesegments.SqliteArtifactStorage artifacts =
                new io.split.client.largesegments.SqliteArtifactStorage() {
                    @Override
                    public boolean preferSqliteArtifact() {
                        return false;
                    }

                    @Override
                    public LargeSegmentProducerStorage.ApplyResult adoptFile(
                            LargeSegmentProducerStorage.CommitToken token, String name, long expectedStartCn,
                            long targetCn, long k, InputStream stream) {
                        return null;
                    }
                };
        Assert.assertFalse(artifacts.isCapacityExceeded(null, null));
        Assert.assertTrue(artifacts.hasDiskSpace(null, null));
        try {
            artifacts.createDownloadDirectory("segment");
            Assert.fail("Expected unsupported temporary downloads");
        } catch (IOException expected) {
            Assert.assertEquals("temporary_downloads_unsupported", expected.getMessage());
        }
    }

    /** Verifies keys with a strict prefix are ordered by unsigned length after the common bytes. */
    @Test
    public void prefixKeysUseUnsignedLengthOrder() throws Exception {
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        commitSnapshot("prefix", -1, 1, "a", "aa");
        Assert.assertTrue(_storage.contains("prefix", "aa").isMember());
    }

    /** Runs the optional 1M-key smoke benchmark when explicitly enabled. */
    @Test
    public void smokeBenchmarkOneMillionKeys() throws Exception {
        Assume.assumeTrue("true".equals(System.getProperty("largeSegments.sqlite.benchmark")));
        newStorage(LargeSegmentsConfig.Verification.QUICK, 10, true);
        StringBuilder input = new StringBuilder(8_000_000);
        for (int i = 0; i < 1_000_000; i++) {
            input.append(String.format("k%07d\n", i));
        }
        long start = System.nanoTime();
        LargeSegmentProducerStorage.CommitToken token = _storage.commitToken("segment");
        Assert.assertTrue(_storage.applySnapshot(token, "segment", -1, 1, 1_000_000,
                stream(input.toString())) instanceof LargeSegmentProducerStorage.Committed);
        long buildMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        Assert.assertTrue(_storage.contains("segment", "k0000000").isMember());
        Assert.assertTrue(_storage.contains("segment", "k0999999").isMember());
        Assert.assertFalse(_storage.contains("segment", "missing").isMember());
        LoggerFactory.getLogger(SqliteLargeSegmentStorageTest.class)
                .info("SQLite 1M-key smoke benchmark: buildMs={}, dbBytes={}", buildMs, onlyDatabaseSize());
    }

    private long onlyDatabaseSize() throws IOException {
        return Files.size(onlyDatabase());
    }

    private void newStorage(LargeSegmentsConfig.Verification verification, int fullCheckInterval,
                            boolean preferArtifact) throws Exception {
        newStorage(verification, fullCheckInterval, preferArtifact, CLOCK, SqliteLargeSegmentStorage.WriteHooks.NONE);
    }

    private void newStorage(LargeSegmentsConfig.Verification verification, int fullCheckInterval, boolean preferArtifact,
                            Clock clock, SqliteLargeSegmentStorage.WriteHooks hooks) throws Exception {
        _root = LocalLargeSegmentStorageRoot.open(folder.getRoot().toPath().resolve("storage"), "ext4");
        TokenSource tokens = Mockito.mock(TokenSource.class);
        Mockito.when(tokens.current()).thenReturn(new Grant("jwt", Long.MAX_VALUE, null, "env-one"));
        _storage = new SqliteLargeSegmentStorage(() -> _root, tokens, clock, verification, fullCheckInterval,
                preferArtifact, LargeSegmentsConfig.DEFAULT_MIN_FREE_DISK_BYTES, hooks);
    }

    private void reopenStorage(LargeSegmentsConfig.Verification verification, int fullCheckInterval, Clock clock,
                               SqliteLargeSegmentStorage.WriteHooks writeHooks) throws Exception {
        _storage.close();
        TokenSource tokens = Mockito.mock(TokenSource.class);
        Mockito.when(tokens.current()).thenReturn(new Grant("jwt", Long.MAX_VALUE, null, "env-one"));
        _storage = new SqliteLargeSegmentStorage(() -> _root, tokens, clock, verification, fullCheckInterval,
                true, LargeSegmentsConfig.DEFAULT_MIN_FREE_DISK_BYTES, writeHooks);
    }

    private static SqliteLargeSegmentStorage.WriteHooks failingVerificationHook(AtomicBoolean fail) {
        return new SqliteLargeSegmentStorage.WriteHooks() {
            @Override
            public void beforeFsync(Path temporaryDirectory) { }

            @Override
            public void beforeRename(Path temporaryDirectory, Path finalDirectory) { }

            @Override
            public void afterRename(Path finalDirectory) { }

            @Override
            public void afterPublish(Path finalDirectory) { }

            @Override
            public void beforeFullCheck(Path file) throws IOException {
                if (fail.get()) {
                    throw new IOException("injected verification I/O failure");
                }
            }
        };
    }

    private static SqliteLargeSegmentStorage.WriteHooks verificationHooks(
            AtomicInteger checks, AtomicBoolean block, CountDownLatch entered, CountDownLatch release) {
        return new SqliteLargeSegmentStorage.WriteHooks() {
            @Override
            public void beforeFsync(Path temporaryDirectory) { }

            @Override
            public void beforeRename(Path temporaryDirectory, Path finalDirectory) { }

            @Override
            public void afterRename(Path finalDirectory) { }

            @Override
            public void afterPublish(Path finalDirectory) { }

            @Override
            public void beforeFullCheck(Path file) throws IOException {
                checks.incrementAndGet();
                if (block.get()) {
                    entered.countDown();
                    try {
                        if (!release.await(5, TimeUnit.SECONDS)) {
                            throw new IOException("verification release timed out");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException(e);
                    }
                }
            }
        };
    }

    private static final class MutableClock extends Clock {
        private volatile Instant _instant = Instant.parse("2026-12-23T00:00:00Z");

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return _instant;
        }

        private void advance(long millis) {
            _instant = _instant.plusMillis(millis);
        }
    }

    private void commitSnapshot(String name, long expectedStartCn, long targetCn, String... keys) {
        commitSnapshot(name, expectedStartCn, targetCn, String.join("\n", keys) + "\n");
    }

    private void commitSnapshot(String name, long expectedStartCn, long targetCn, String input) {
        if (!input.endsWith("\n")) {
            input += "\n";
        }
        LargeSegmentProducerStorage.CommitToken token = _storage.commitToken(name);
        LargeSegmentProducerStorage.ApplyResult result = _storage.applySnapshot(token, name, expectedStartCn, targetCn,
                countLines(input), stream(input));
        if (result instanceof LargeSegmentProducerStorage.Error) {
            LargeSegmentProducerStorage.Error error = (LargeSegmentProducerStorage.Error) result;
            throw new AssertionError(error.reason(), error.cause());
        }
        if (result instanceof LargeSegmentProducerStorage.Invalid) {
            throw new AssertionError(((LargeSegmentProducerStorage.Invalid) result).reason());
        }
        Assert.assertTrue(String.valueOf(result), result instanceof LargeSegmentProducerStorage.Committed);
        assertTemporaryDirectoryEmpty();
    }

    private static int countLines(String input) {
        return input.isEmpty() ? 0 : input.split("\n", -1).length - 1;
    }

    private static String snapshotKeys(int build) {
        StringBuilder input = new StringBuilder();
        for (int i = 0; i < 200; i++) {
            input.append(String.format("k%03d-g%d\n", i, build));
        }
        return input.toString();
    }

    private static String generationKey(int build) {
        return String.format("k000-g%d", build);
    }

    private Path onlyDatabase() throws IOException {
        try (java.util.stream.Stream<Path> paths = Files.walk(_root.path().resolve("segments"))) {
            return paths.filter(path -> path.getFileName().toString().equals("keys.sqlite"))
                    .findFirst().orElseThrow(() -> new AssertionError("No SQLite database found"));
        }
    }

    private static String expectedDriverVersion() {
        return "3.55.0.0";
    }

    private static void execute(Path database, String sql) throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database.toUri());
             Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static void assertInvalid(LargeSegmentProducerStorage.ApplyResult result, String reason) {
        Assert.assertTrue(result instanceof LargeSegmentProducerStorage.Invalid);
        Assert.assertEquals(reason, ((LargeSegmentProducerStorage.Invalid) result).reason());
    }

    private void replaceStorage(SqliteLargeSegmentStorage.WriteHooks hooks) throws Exception {
        _storage.close();
        TokenSource tokens = Mockito.mock(TokenSource.class);
        Mockito.when(tokens.current()).thenReturn(new Grant("jwt", Long.MAX_VALUE, null, "env-one"));
        _storage = new SqliteLargeSegmentStorage(() -> _root, tokens, CLOCK, LargeSegmentsConfig.Verification.QUICK,
                10, true, LargeSegmentsConfig.DEFAULT_MIN_FREE_DISK_BYTES, hooks);
    }

    private static SqliteLargeSegmentStorage.WriteHooks hooksDeleteFailure(Path previousDirectory) {
        return new SqliteLargeSegmentStorage.WriteHooks() {
            @Override
            public void beforeFsync(Path temporaryDirectory) { }

            @Override
            public void beforeRename(Path temporaryDirectory, Path finalDirectory) { }

            @Override
            public void afterRename(Path finalDirectory) { }

            @Override
            public void afterPublish(Path finalDirectory) { }

            @Override
            public void beforeDelete(Path directory) throws IOException {
                if (directory.equals(previousDirectory)) {
                    throw new java.nio.file.AccessDeniedException(directory.toString());
                }
            }
        };
    }

    private static SqliteLargeSegmentStorage.WriteHooks hooksAfterRenameFailure() {
        return new SqliteLargeSegmentStorage.WriteHooks() {
            @Override
            public void beforeFsync(Path temporaryDirectory) { }

            @Override
            public void beforeRename(Path temporaryDirectory, Path finalDirectory) { }

            @Override
            public void afterRename(Path finalDirectory) throws IOException {
                Files.delete(finalDirectory.resolve("keys.sqlite"));
                Files.delete(finalDirectory);
                Files.delete(finalDirectory.getParent());
            }

            @Override
            public void afterPublish(Path finalDirectory) { }
        };
    }

    private static SqliteLargeSegmentStorage.WriteHooks hooksAfterPublishFailure() {
        return new SqliteLargeSegmentStorage.WriteHooks() {
            @Override
            public void beforeFsync(Path temporaryDirectory) { }

            @Override
            public void beforeRename(Path temporaryDirectory, Path finalDirectory) { }

            @Override
            public void afterRename(Path finalDirectory) { }

            @Override
            public void afterPublish(Path finalDirectory) {
                throw new RuntimeException("injected retirement failure");
            }
        };
    }

    private static SqliteLargeSegmentStorage.WriteHooks hooks(boolean failFsync, boolean failRename) {
        return new SqliteLargeSegmentStorage.WriteHooks() {
            @Override
            public void beforeFsync(Path temporaryDirectory) throws IOException {
                if (failFsync) {
                    throw new IOException("injected fsync failure");
                }
            }

            @Override
            public void beforeRename(Path temporaryDirectory, Path finalDirectory) throws IOException {
                if (failRename) {
                    throw new IOException("injected rename failure");
                }
            }

            @Override
            public void afterRename(Path finalDirectory) { }

            @Override
            public void afterPublish(Path finalDirectory) { }
        };
    }

    private void assertTemporaryDirectoryEmpty() {
        Path temporary = _root.path().resolve("tmp");
        if (!Files.exists(temporary)) {
            return;
        }
        try (java.util.stream.Stream<Path> entries = Files.list(temporary)) {
            Assert.assertFalse(entries.findAny().isPresent());
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static InputStream failingClose(InputStream input) {
        return new java.io.FilterInputStream(input) {
            @Override
            public void close() throws IOException {
                super.close();
                throw new IOException("test close failure");
            }
        };
    }

    private static InputStream failingInput(boolean failOnClose) {
        return new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("test read failure");
            }

            @Override
            public void close() throws IOException {
                if (failOnClose) {
                    throw new IOException("test close failure");
                }
            }
        };
    }

    private static InputStream stream(String value) {
        return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
    }
}
