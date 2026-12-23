package io.split.storages.memory;

import io.split.storages.LargeSegmentConsumerStorage;
import io.split.storages.LargeSegmentProducerStorage;
import org.apache.log4j.Level;
import org.apache.log4j.Logger;
import org.apache.log4j.SimpleLayout;
import org.apache.log4j.WriterAppender;
import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

public class InMemoryLargeSegmentStorageTest {
    private static final String SEGMENT = "segment";

    @Test
    public void consumerAndProducerContractsAreIndependent() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(10);
        LargeSegmentProducerStorage producer = storage;
        LargeSegmentConsumerStorage consumer = storage;

        assertCommitted(producer.applySnapshot(SEGMENT, -1, 1, 1, stream(bytes("key\n"))), 1, 1);
        LargeSegmentConsumerStorage.LookupResult result = consumer.contains(SEGMENT, "key");
        Assert.assertEquals(LargeSegmentConsumerStorage.State.VALID, result.state());
        Assert.assertTrue(result.isMember());
        Assert.assertEquals(1, producer.changeNumber(SEGMENT));
        Assert.assertEquals(Collections.singletonList(1), producer.acceptedFormats());
    }

    @Test
    public void lookupUsesUnsignedUtf8OrderingAndExactBytes() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(20);
        String privateUse = "\uE000";
        String supplementary = "\uD800\uDC00";
        commitSnapshot(storage, SEGMENT, -1, 1, privateUse, supplementary);
        Assert.assertTrue(storage.contains(SEGMENT, privateUse).isMember());
        Assert.assertTrue(storage.contains(SEGMENT, supplementary).isMember());
        assertInvalid(storage.applySnapshot(SEGMENT, 1, 2, 2, stream(bytes(supplementary + "\n" + privateUse + "\n"))),
                LargeSegmentProducerStorage.SNAPSHOT_INVALID);

        commitSnapshot(storage, "exact", -1, 1, " key", "+key", "-key", "a", "aa", "key", "key ", "\u00E9");
        Assert.assertTrue(storage.contains("exact", " key").isMember());
        Assert.assertTrue(storage.contains("exact", "key ").isMember());
        Assert.assertTrue(storage.contains("exact", "+key").isMember());
        Assert.assertTrue(storage.contains("exact", "-key").isMember());
        Assert.assertTrue(storage.contains("exact", "a").isMember());
        Assert.assertTrue(storage.contains("exact", "aa").isMember());
        Assert.assertFalse(storage.contains("exact", "e\u0301").isMember());
        Assert.assertFalse(storage.contains("exact", "Key").isMember());
        Assert.assertFalse(storage.contains("exact", "key  ").isMember());
    }

    @Test
    public void lookupEnforcesByteLimitsAndStatePrecedence() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(20);
        String key250 = repeat('a', 250);
        String key251 = repeat('a', 251);
        String multibyte250 = repeat("\u00E9", 125);
        String multibyte252 = repeat("\u00E9", 126);
        commitSnapshot(storage, SEGMENT, -1, 1, key250);
        Assert.assertTrue(storage.contains(SEGMENT, key250).isMember());
        Assert.assertFalse(storage.contains(SEGMENT, key251).isMember());
        Assert.assertFalse(storage.contains(SEGMENT, "\uD800").isMember());
        Assert.assertFalse(storage.contains(SEGMENT, "").isMember());
        assertInvalid(storage.applySnapshot(SEGMENT, 1, 2, 1, stream(bytes(key251))), LargeSegmentProducerStorage.SNAPSHOT_INVALID);
        assertInvalid(storage.applySnapshot(SEGMENT, 1, 2, 1, stream(bytes(multibyte252))), LargeSegmentProducerStorage.SNAPSHOT_INVALID);
        commitSnapshot(storage, "multibyte", -1, 1, multibyte250);
        Assert.assertTrue(storage.contains("multibyte", multibyte250).isMember());

        Assert.assertEquals(LargeSegmentConsumerStorage.State.NOT_READY, storage.contains("absent", "\uD800").state());
        storage.markCorrupt("corrupt");
        Assert.assertEquals(LargeSegmentConsumerStorage.State.CORRUPT, storage.contains("corrupt", "\uD800").state());
        storage = new InMemoryLargeSegmentStorage(0);
        Assert.assertFalse(storage.canAdmit("capacity", 1));
        Assert.assertEquals(LargeSegmentConsumerStorage.State.CAPACITY_EXCEEDED, storage.contains("capacity", "\uD800").state());
    }

    @Test
    public void statesExposeDiagnosticAndSyncableChangeNumbers() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(2);
        Assert.assertEquals(LargeSegmentConsumerStorage.State.NOT_READY, storage.contains(SEGMENT, "a").state());
        Assert.assertEquals(-1, storage.changeNumber(SEGMENT));
        commitSnapshot(storage, SEGMENT, -1, 10, "a");
        assertLookup(storage, SEGMENT, "a", LargeSegmentConsumerStorage.State.VALID, 10, true);
        Assert.assertEquals(10, storage.changeNumber(SEGMENT));

        Assert.assertTrue(storage.setEmpty(SEGMENT, 10, 11) instanceof LargeSegmentProducerStorage.Committed);
        assertLookup(storage, SEGMENT, "a", LargeSegmentConsumerStorage.State.EMPTY, 11, false);
        Assert.assertEquals(11, storage.changeNumber(SEGMENT));
        storage.markCorrupt(SEGMENT);
        assertLookup(storage, SEGMENT, "a", LargeSegmentConsumerStorage.State.CORRUPT, 11, false);
        Assert.assertEquals(-1, storage.changeNumber(SEGMENT));

        Assert.assertFalse(storage.canAdmit(SEGMENT, 3));
        assertLookup(storage, SEGMENT, "a", LargeSegmentConsumerStorage.State.CAPACITY_EXCEEDED, 11, false);
        Assert.assertEquals(-1, storage.changeNumber(SEGMENT));
        storage.remove(SEGMENT);
        Assert.assertEquals(LargeSegmentConsumerStorage.State.NOT_READY, storage.contains(SEGMENT, "a").state());
        Assert.assertEquals(-1, storage.changeNumber(SEGMENT));

        commitSnapshot(storage, SEGMENT, -1, 12, "b");
        Set<String> expectedNames = new HashSet<>(Collections.singletonList(SEGMENT));
        Assert.assertEquals(expectedNames, storage.segmentNames());
        Assert.assertEquals(Collections.singletonList(1), storage.acceptedFormats());
    }

    @Test
    public void snapshotRejectsMalformedContentAtomically() throws Exception {
        List<ContentCase> cases = new ArrayList<>();
        cases.add(new ContentCase(new byte[] {'\n'}, 1));
        cases.add(new ContentCase(bytes(repeat('a', 251)), 1));
        cases.add(new ContentCase(new byte[] {(byte) 0xc3, 0x28}, 1));
        cases.add(new ContentCase(new byte[] {(byte) 0xc3}, 1));
        cases.add(new ContentCase(new byte[] {(byte) 0xed, (byte) 0xa0, (byte) 0x80}, 1));
        cases.add(new ContentCase(new byte[] {(byte) 0xc0, (byte) 0xaf}, 1));
        cases.add(new ContentCase(bytes("a\rb"), 1));
        cases.add(new ContentCase(bytes("a\r\n"), 1));
        cases.add(new ContentCase(bytes("a\na\n"), 2));
        cases.add(new ContentCase(bytes("b\na\n"), 2));
        cases.add(new ContentCase(bytes("a\n\n"), 2));
        for (ContentCase content : cases) {
            InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(10);
            commitSnapshot(storage, SEGMENT, -1, 7, "old");
            assertInvalid(storage.applySnapshot(SEGMENT, 7, 8, content._declaredKeys, stream(content._bytes)),
                    LargeSegmentProducerStorage.SNAPSHOT_INVALID);
            assertLookup(storage, SEGMENT, "old", LargeSegmentConsumerStorage.State.VALID, 7, true);
            Assert.assertFalse(storage.contains(SEGMENT, "new").isMember());
        }
    }

    @Test
    public void snapshotValidatesDeclaredCountAndAbsentFailure() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(10);
        commitSnapshot(storage, SEGMENT, -1, 7, "old");
        assertInvalid(storage.applySnapshot(SEGMENT, 7, 8, 1, stream(bytes("a\nb\n"))), LargeSegmentProducerStorage.SNAPSHOT_INVALID);
        assertInvalid(storage.applySnapshot(SEGMENT, 7, 8, 3, stream(bytes("a\nb\n"))), LargeSegmentProducerStorage.SNAPSHOT_INVALID);
        assertLookup(storage, SEGMENT, "old", LargeSegmentConsumerStorage.State.VALID, 7, true);

        assertInvalid(storage.applySnapshot("absent", -1, 1, 1, stream(bytes("b\na\n"))), LargeSegmentProducerStorage.SNAPSHOT_INVALID);
        Assert.assertEquals(LargeSegmentConsumerStorage.State.NOT_READY, storage.contains("absent", "a").state());
        Assert.assertFalse(storage.segmentNames().contains("absent"));
    }

    @Test
    public void snapshotAcceptsPlainGzipEofAndTerminalNewline() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(10);
        commitSnapshot(storage, "plain", -1, 1, "a", "b");
        Assert.assertTrue(storage.contains("plain", "a").isMember());
        Assert.assertTrue(storage.contains("plain", "b").isMember());

        LargeSegmentProducerStorage.ApplyResult gzip = storage.applySnapshot("gzip", -1, 2, 1,
                new GZIPInputStream(stream(gzip(bytes("compressed\n")))));
        assertCommitted(gzip, 2, 1);
        Assert.assertTrue(storage.contains("gzip", "compressed").isMember());

        assertCommitted(storage.applySnapshot("eof", -1, 3, 1, stream(bytes("last"))), 3, 1);
        Assert.assertTrue(storage.contains("eof", "last").isMember());
        assertCommitted(storage.applySnapshot("newline", -1, 4, 1, stream(bytes("last\n"))), 4, 1);
        Assert.assertTrue(storage.contains("newline", "last").isMember());
    }

    @Test
    public void snapshotStreamFailuresPreservePriorGeneration() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(10);
        commitSnapshot(storage, SEGMENT, -1, 7, "old");
        byte[] truncated = gzip(bytes("new\n"));
        truncated = Arrays.copyOf(truncated, truncated.length - 5);
        LargeSegmentProducerStorage.ApplyResult gzipResult = storage.applySnapshot(SEGMENT, 7, 8, 1,
                new GZIPInputStream(stream(truncated)));
        assertStreamError(gzipResult);
        assertLookup(storage, SEGMENT, "old", LargeSegmentConsumerStorage.State.VALID, 7, true);

        FailingInputStream failing = new FailingInputStream();
        LargeSegmentProducerStorage.ApplyResult readResult = storage.applySnapshot(SEGMENT, 7, 8, 1, failing);
        assertStreamError(readResult);
        Assert.assertSame(failing._failure, ((LargeSegmentProducerStorage.Error) readResult).cause());
        assertLookup(storage, SEGMENT, "old", LargeSegmentConsumerStorage.State.VALID, 7, true);
    }

    @Test
    public void deltaSupportsOperationsMultipleHopsAndEmptyBase() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(20);
        commitSnapshot(storage, SEGMENT, -1, 10, "a", "c");
        LargeSegmentProducerStorage.DeltaHop first = hop(10, 11, "+b\n-c\n");
        Assert.assertEquals(10, first.sc());
        Assert.assertEquals(11, first.tc());
        assertCommitted(storage.applyDeltaChain(SEGMENT, 10, 11, Collections.singletonList(first)), 11, 2);
        Assert.assertTrue(storage.contains(SEGMENT, "a").isMember());
        Assert.assertTrue(storage.contains(SEGMENT, "b").isMember());
        Assert.assertFalse(storage.contains(SEGMENT, "c").isMember());

        assertCommitted(storage.applyDeltaChain(SEGMENT, 11, 12, Collections.singletonList(hop(11, 12, "+a\n-z\n"))), 12, 2);
        Assert.assertTrue(storage.contains(SEGMENT, "a").isMember());
        Assert.assertTrue(storage.contains(SEGMENT, "b").isMember());

        assertCommitted(storage.applyDeltaChain(SEGMENT, 12, 14, Arrays.asList(
                hop(12, 13, "+c\n"), hop(13, 14, "-b\n+d\n"))), 14, 3);
        Assert.assertTrue(storage.contains(SEGMENT, "a").isMember());
        Assert.assertTrue(storage.contains(SEGMENT, "c").isMember());
        Assert.assertTrue(storage.contains(SEGMENT, "d").isMember());
        Assert.assertFalse(storage.contains(SEGMENT, "b").isMember());

        Assert.assertTrue(storage.setEmpty("empty", -1, 20) instanceof LargeSegmentProducerStorage.Committed);
        assertCommitted(storage.applyDeltaChain("empty", 20, 21, Collections.singletonList(hop(20, 21, "+recovered\n"))), 21, 1);
        Assert.assertTrue(storage.contains("empty", "recovered").isMember());
    }

    @Test
    public void deltaKeysExcludeOperatorsForOrdering() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(20);
        commitSnapshot(storage, SEGMENT, -1, 1, "-key", "a");
        assertCommitted(storage.applyDeltaChain(SEGMENT, 1, 2, Collections.singletonList(hop(1, 2, "++key\n--key\n"))), 2, 2);
        Assert.assertTrue(storage.contains(SEGMENT, "+key").isMember());
        Assert.assertFalse(storage.contains(SEGMENT, "-key").isMember());

        assertCommitted(storage.applyDeltaChain(SEGMENT, 2, 3, Collections.singletonList(hop(2, 3, "-a\n+b\n"))), 3, 2);
        Assert.assertFalse(storage.contains(SEGMENT, "a").isMember());
        Assert.assertTrue(storage.contains(SEGMENT, "b").isMember());
        assertInvalid(storage.applyDeltaChain(SEGMENT, 3, 4, Collections.singletonList(hop(3, 4, "+b\n-a\n"))),
                LargeSegmentProducerStorage.DELTA_INVALID);
    }

    @Test
    public void deltaRejectsMalformedContentAndLaterHopAtomically() throws Exception {
        List<byte[]> cases = new ArrayList<>();
        cases.add(bytes("a\n"));
        cases.add(bytes("*a\n"));
        cases.add(bytes("+\n"));
        cases.add(bytes("+" + repeat('a', 251)));
        cases.add(new byte[] {'+', (byte) 0xc3, 0x28});
        cases.add(new byte[] {'+', (byte) 0xc3});
        cases.add(new byte[] {'+', (byte) 0xed, (byte) 0xa0, (byte) 0x80});
        cases.add(new byte[] {'+', (byte) 0xc0, (byte) 0xaf});
        cases.add(bytes("+a\rb"));
        cases.add(bytes("+a\r\n"));
        cases.add(bytes("+a\n-a\n"));
        cases.add(bytes("+b\n+a\n"));
        for (byte[] content : cases) {
            InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(20);
            commitSnapshot(storage, SEGMENT, -1, 7, "old");
            assertInvalid(storage.applyDeltaChain(SEGMENT, 7, 8, Collections.singletonList(new LargeSegmentProducerStorage.DeltaHop(7, 8, stream(content)))),
                    LargeSegmentProducerStorage.DELTA_INVALID);
            assertLookup(storage, SEGMENT, "old", LargeSegmentConsumerStorage.State.VALID, 7, true);
        }

        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(20);
        commitSnapshot(storage, SEGMENT, -1, 7, "old");
        assertInvalid(storage.applyDeltaChain(SEGMENT, 7, 9, Arrays.asList(
                hop(7, 8, "+new\n"), hop(8, 9, "invalid\n"))), LargeSegmentProducerStorage.DELTA_INVALID);
        assertLookup(storage, SEGMENT, "old", LargeSegmentConsumerStorage.State.VALID, 7, true);
        Assert.assertFalse(storage.contains(SEGMENT, "new").isMember());
    }

    @Test
    public void deltaStreamFailuresAndUnusableBasesPreserveState() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(1);
        commitSnapshot(storage, SEGMENT, -1, 7, "old");
        byte[] truncated = gzip(bytes("+new\n"));
        truncated = Arrays.copyOf(truncated, truncated.length - 5);
        assertStreamError(storage.applyDeltaChain(SEGMENT, 7, 8, Collections.singletonList(
                new LargeSegmentProducerStorage.DeltaHop(7, 8, new GZIPInputStream(stream(truncated))))));
        assertStreamError(storage.applyDeltaChain(SEGMENT, 7, 8, Collections.singletonList(
                new LargeSegmentProducerStorage.DeltaHop(7, 8, new FailingInputStream()))));
        assertLookup(storage, SEGMENT, "old", LargeSegmentConsumerStorage.State.VALID, 7, true);

        assertInvalid(storage.applyDeltaChain("absent", -1, 1, Collections.singletonList(hop(-1, 1, "+a\n"))),
                LargeSegmentProducerStorage.DELTA_INVALID);
        storage.markCorrupt("corrupt");
        assertInvalid(storage.applyDeltaChain("corrupt", -1, 1, Collections.singletonList(hop(-1, 1, "+a\n"))),
                LargeSegmentProducerStorage.DELTA_INVALID);
        Assert.assertEquals(LargeSegmentConsumerStorage.State.CORRUPT, storage.contains("corrupt", "a").state());
        Assert.assertFalse(storage.canAdmit("capacity", 2));
        assertInvalid(storage.applyDeltaChain("capacity", -1, 1, Collections.singletonList(hop(-1, 1, "+a\n"))),
                LargeSegmentProducerStorage.DELTA_INVALID);
        Assert.assertEquals(LargeSegmentConsumerStorage.State.CAPACITY_EXCEEDED, storage.contains("capacity", "a").state());
    }

    @Test
    public void deltaFailureClosesCurrentAndRemainingStreams() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(10);
        commitSnapshot(storage, SEGMENT, -1, 7, "old");
        TrackingInputStream invalid = new TrackingInputStream(bytes("invalid\n"));
        TrackingInputStream remaining = new TrackingInputStream(bytes("+remaining\n"));

        assertInvalid(storage.applyDeltaChain(SEGMENT, 7, 9, Arrays.asList(
                new LargeSegmentProducerStorage.DeltaHop(7, 8, invalid),
                new LargeSegmentProducerStorage.DeltaHop(8, 9, remaining))), LargeSegmentProducerStorage.DELTA_INVALID);
        Assert.assertEquals(1, invalid._closeCalls);
        Assert.assertEquals(1, remaining._closeCalls);
        assertLookup(storage, SEGMENT, "old", LargeSegmentConsumerStorage.State.VALID, 7, true);

        TrackingInputStream unread = new TrackingInputStream(bytes("+unread\n"));
        assertInvalid(storage.applyDeltaChain("absent", -1, 1, Collections.singletonList(
                new LargeSegmentProducerStorage.DeltaHop(-1, 1, unread))), LargeSegmentProducerStorage.DELTA_INVALID);
        Assert.assertEquals(1, unread._closeCalls);
    }

    /** Covers commitTokenRejectsApplyAfterRemoveAndRecreate. */
    @Test
    public void commitTokenRejectsApplyAfterRemoveAndRecreate() {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(1);
        LargeSegmentProducerStorage.CommitToken token = storage.commitToken("segment");
        storage.remove("segment");
        Assert.assertTrue(storage.canAdmit("segment", 1));
        LargeSegmentProducerStorage.ApplyResult result = storage.applySnapshot(token, "segment", -1, 1, 1,
                new ByteArrayInputStream("stale\n".getBytes(StandardCharsets.UTF_8)));
        Assert.assertTrue(result instanceof LargeSegmentProducerStorage.StaleCommit);
        Assert.assertEquals(LargeSegmentConsumerStorage.State.NOT_READY, storage.contains("segment", "stale").state());
    }

    /** Covers tokenApisRejectInvalidInputsWithoutThrowing. */
    @Test
    public void tokenApisRejectInvalidInputsWithoutThrowing() {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(1);
        LargeSegmentProducerStorage.CommitToken valid = storage.commitToken("segment");
        LargeSegmentProducerStorage.CommitToken foreign = new LargeSegmentProducerStorage.CommitToken() { };
        Assert.assertNull(storage.commitToken(null));
        Assert.assertFalse(storage.canAdmit(null, "segment", 1));
        Assert.assertFalse(storage.canAdmit(valid, null, 1));
        Assert.assertFalse(storage.canAdmit(foreign, "segment", 1));
        assertStale(storage.applySnapshot(null, "segment", -1, 1, 1, emptyStream()));
        assertStale(storage.applySnapshot(valid, null, -1, 1, 1, emptyStream()));
        assertStale(storage.applySnapshot(foreign, "segment", -1, 1, 1, emptyStream()));
        assertStale(storage.applyDeltaChain(null, "segment", -1, 1, Collections.emptyList()));
        assertStale(storage.applyDeltaChain(valid, null, -1, 1, Collections.emptyList()));
        assertStale(storage.applyDeltaChain(foreign, "segment", -1, 1, Collections.emptyList()));
        assertStale(storage.setEmpty(null, "segment", -1, 1));
        assertStale(storage.setEmpty(valid, null, -1, 1));
        assertStale(storage.setEmpty(foreign, "segment", -1, 1));
        Assert.assertTrue(storage.segmentNames().isEmpty());
    }

    /** Covers legacyStorageUsesDefaultTokenMethods. */
    @Test
    public void legacyStorageUsesDefaultTokenMethods() {
        LegacyStorage storage = new LegacyStorage();
        Assert.assertNull(storage.commitToken("segment"));
        Assert.assertTrue(storage.canAdmit(null, "segment", 1));
        Assert.assertTrue(storage.applySnapshot(null, "segment", -1, 1, 1, emptyStream())
                instanceof LargeSegmentProducerStorage.Committed);
        Assert.assertTrue(storage.applyDeltaChain(null, "segment", -1, 1, Collections.emptyList())
                instanceof LargeSegmentProducerStorage.Committed);
        Assert.assertTrue(storage.setEmpty(null, "segment", -1, 1)
                instanceof LargeSegmentProducerStorage.Committed);
        Assert.assertEquals(4, storage._delegations);
    }

    /** Covers capacityLogDiagnosticsAreBounded. */
    @Test
    public void capacityLogDiagnosticsAreBounded() {
        Logger logger = Logger.getLogger(InMemoryLargeSegmentStorage.class);
        Level previous = logger.getLevel();
        logger.setLevel(Level.OFF);
        try {
            InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(0);
            for (int i = 0; i <= InMemoryLargeSegmentStorage.CAPACITY_LOG_CACHE_SIZE; i++) {
                Assert.assertFalse(storage.canAdmit("segment-" + i, 1));
            }
            Assert.assertTrue(storage._capacityLogDiagnostics.size() <= InMemoryLargeSegmentStorage.CAPACITY_LOG_CACHE_SIZE);
        } finally {
            logger.setLevel(previous);
        }
    }

    /** Covers concurrent capacity-log removal and eviction at the full-cache boundary. */
    @Test
    public void concurrentCapacityLogRemovalAndEvictionDoesNotThrow() throws Exception {
        Logger logger = Logger.getLogger(InMemoryLargeSegmentStorage.class);
        Level previous = logger.getLevel();
        logger.setLevel(Level.OFF);
        ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "capacity-log-eviction-test");
            thread.setDaemon(true);
            return thread;
        });
        try {
            CoordinatedDiagnosticsMap diagnostics = new CoordinatedDiagnosticsMap();
            InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(0, diagnostics);
            Assert.assertFalse(storage.canAdmit("segment", 1));
            diagnostics.arm();
            Future<?> evictor = executor.submit(() -> storage.canAdmit("new-segment", 1));
            Assert.assertTrue(diagnostics.awaitSizeCheck());
            storage.remove("segment");
            evictor.get(2, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
            logger.setLevel(previous);
        }
    }

    private static final class CoordinatedDiagnosticsMap extends ConcurrentHashMap<String, String> {
        private final CountDownLatch _sizeChecked = new CountDownLatch(1);
        private final CountDownLatch _empty = new CountDownLatch(1);
        private volatile boolean _armed;
        private volatile boolean _evicting;

        private void arm() {
            _armed = true;
        }

        private boolean awaitSizeCheck() throws InterruptedException {
            return _sizeChecked.await(1, TimeUnit.SECONDS);
        }

        @Override
        public int size() {
            if (_armed) {
                _armed = false;
                _evicting = true;
                _sizeChecked.countDown();
                return InMemoryLargeSegmentStorage.CAPACITY_LOG_CACHE_SIZE;
            }
            return super.size();
        }

        @Override
        public Enumeration<String> keys() {
            if (_evicting) {
                _evicting = false;
                try {
                    _empty.await(1, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return super.keys();
        }

        @Override
        public String remove(Object key) {
            String removed = super.remove(key);
            if (super.isEmpty()) {
                _empty.countDown();
            }
            return removed;
        }
    }

    @Test
    public void deltaCloseFailureLogsSegmentAndHopChanges() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(10);
        commitSnapshot(storage, SEGMENT, -1, 7, "old");
        ThrowingCloseInputStream input = new ThrowingCloseInputStream(bytes("+new\n"));
        Logger logger = Logger.getLogger(InMemoryLargeSegmentStorage.class);
        StringWriter output = new StringWriter();
        WriterAppender appender = new WriterAppender(new SimpleLayout(), output);
        logger.addAppender(appender);
        try {
            assertCommitted(storage.applyDeltaChain(SEGMENT, 7, 8, Collections.singletonList(
                    new LargeSegmentProducerStorage.DeltaHop(7, 8, input))), 8, 2);
        } finally {
            logger.removeAppender(appender);
        }
        Assert.assertEquals(1, input._closeCalls);
        String log = output.toString();
        Assert.assertTrue(log.contains("segment segment (sc=7, tc=8)"));
        Assert.assertTrue(log.contains("close failure"));
    }

    @Test
    public void staleDeltaReapplyDoesNotChangeCommittedResult() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(10);
        commitSnapshot(storage, SEGMENT, -1, 1, "a");
        assertCommitted(storage.applyDeltaChain(SEGMENT, 1, 2, Collections.singletonList(hop(1, 2, "+b\n"))), 2, 2);
        LargeSegmentProducerStorage.ApplyResult stale = storage.applyDeltaChain(SEGMENT, 1, 2, Collections.singletonList(hop(1, 2, "+b\n")));
        Assert.assertTrue(stale instanceof LargeSegmentProducerStorage.StaleCommit);
        assertLookup(storage, SEGMENT, "a", LargeSegmentConsumerStorage.State.VALID, 2, true);
        assertLookup(storage, SEGMENT, "b", LargeSegmentConsumerStorage.State.VALID, 2, true);
        Assert.assertTrue(storage.setEmpty(SEGMENT, 1, 3) instanceof LargeSegmentProducerStorage.StaleCommit);
    }

    @Test
    public void capacityAllowsExactLimitAndUsesGlobalReplacementAccounting() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(3);
        commitSnapshot(storage, "a", -1, 1, "a1", "a2");
        commitSnapshot(storage, "b", -1, 1, "b1");
        Logger logger = Logger.getLogger(InMemoryLargeSegmentStorage.class);
        StringWriter output = new StringWriter();
        WriterAppender appender = new WriterAppender(new SimpleLayout(), output);
        logger.addAppender(appender);
        try {
            Assert.assertTrue(storage.canAdmit("a", 2));
            Assert.assertFalse(storage.canAdmit("a", 3));
        } finally {
            logger.removeAppender(appender);
        }
        assertLookup(storage, "a", "a1", LargeSegmentConsumerStorage.State.CAPACITY_EXCEEDED, 1, false);
        Assert.assertEquals(-1, storage.changeNumber("a"));
        Assert.assertTrue(storage.contains("b", "b1").isMember());
        String log = output.toString();
        Assert.assertTrue(log.contains("segment a"));
        Assert.assertTrue(log.contains("requires 3 keys"));
        Assert.assertTrue(log.contains("cap 3"));
        commitSnapshot(storage, "c", -1, 1, "c1", "c2");
        Assert.assertTrue(storage.contains("c", "c2").isMember());

        storage = new InMemoryLargeSegmentStorage(3);
        commitSnapshot(storage, "a", -1, 1, "a1", "a2");
        commitSnapshot(storage, "b", -1, 1, "b1");
        commitSnapshot(storage, "a", 1, 2, "a3");
        commitSnapshot(storage, "c", -1, 1, "c1");
        Assert.assertTrue(storage.contains("a", "a3").isMember());
        Assert.assertTrue(storage.contains("c", "c1").isMember());
        storage.remove("c");
        assertCommitted(storage.applyDeltaChain("a", 2, 3, Collections.singletonList(hop(2, 3, "+a4\n"))), 3, 2);
    }

    @Test
    public void snapshotCapacityPublishesStateReleasesBufferAndLogs() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(2);
        commitSnapshot(storage, SEGMENT, -1, 7, "a", "b");
        Logger logger = Logger.getLogger(InMemoryLargeSegmentStorage.class);
        StringWriter output = new StringWriter();
        WriterAppender appender = new WriterAppender(new SimpleLayout(), output);
        logger.addAppender(appender);
        try {
            LargeSegmentProducerStorage.ApplyResult result = storage.applySnapshot(SEGMENT, 7, 8, 3, stream(bytes("a\nb\nc\n")));
            Assert.assertTrue(result instanceof LargeSegmentProducerStorage.CapacityExceeded);
        } finally {
            logger.removeAppender(appender);
        }
        assertLookup(storage, SEGMENT, "a", LargeSegmentConsumerStorage.State.CAPACITY_EXCEEDED, 7, false);
        Assert.assertEquals(-1, storage.changeNumber(SEGMENT));
        String log = output.toString();
        Assert.assertTrue(log.contains(SEGMENT));
        Assert.assertTrue(log.contains("3"));
        Assert.assertTrue(log.contains("2"));
        commitSnapshot(storage, "other", -1, 1, "x", "y");
        storage.remove("other");
        commitSnapshot(storage, SEGMENT, -1, 9, "z");
        Assert.assertTrue(storage.contains(SEGMENT, "z").isMember());
    }

    @Test
    public void deltaCapacityPreservesOldGenerationAndAccountingAndLogs() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(3);
        commitSnapshot(storage, SEGMENT, -1, 7, "a", "b");
        commitSnapshot(storage, "other", -1, 1, "x");
        Logger logger = Logger.getLogger(InMemoryLargeSegmentStorage.class);
        StringWriter output = new StringWriter();
        WriterAppender appender = new WriterAppender(new SimpleLayout(), output);
        logger.addAppender(appender);
        try {
            LargeSegmentProducerStorage.ApplyResult result = storage.applyDeltaChain(SEGMENT, 7, 8,
                    Collections.singletonList(hop(7, 8, "+c\n")));
            Assert.assertTrue(result instanceof LargeSegmentProducerStorage.CapacityExceeded);
        } finally {
            logger.removeAppender(appender);
        }
        assertLookup(storage, SEGMENT, "a", LargeSegmentConsumerStorage.State.VALID, 7, true);
        assertLookup(storage, SEGMENT, "b", LargeSegmentConsumerStorage.State.VALID, 7, true);
        Assert.assertFalse(storage.contains(SEGMENT, "c").isMember());
        Assert.assertEquals(7, storage.changeNumber(SEGMENT));
        String log = output.toString();
        Assert.assertTrue(log.contains(SEGMENT));
        Assert.assertTrue(log.contains("3"));
        Assert.assertTrue(log.contains("cap 3"));

        storage.remove("other");
        assertCommitted(storage.applyDeltaChain(SEGMENT, 7, 8, Collections.singletonList(hop(7, 8, "+c\n"))), 8, 3);
        Assert.assertTrue(storage.contains(SEGMENT, "c").isMember());
    }

    @Test
    public void deltaChecksOnlyFinalMergedCount() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(2);
        commitSnapshot(storage, SEGMENT, -1, 1, "a");
        commitSnapshot(storage, "other", -1, 1, "x");
        assertCommitted(storage.applyDeltaChain(SEGMENT, 1, 3, Arrays.asList(
                hop(1, 2, "+b\n+c\n"), hop(2, 3, "-b\n-c\n"))), 3, 1);
        Assert.assertTrue(storage.contains(SEGMENT, "a").isMember());
        Assert.assertFalse(storage.contains(SEGMENT, "b").isMember());
        Assert.assertFalse(storage.contains(SEGMENT, "c").isMember());
        Assert.assertTrue(storage.contains("other", "x").isMember());
    }

    @Test
    public void emptyCorruptAndRemoveReleaseCapacityAndAllowRecovery() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(2);
        commitSnapshot(storage, "a", -1, 1, "a1", "a2");
        Assert.assertTrue(storage.setEmpty("a", 1, 2) instanceof LargeSegmentProducerStorage.Committed);
        commitSnapshot(storage, "b", -1, 1, "b1", "b2");
        storage.markCorrupt("b");
        commitSnapshot(storage, "c", -1, 1, "c1", "c2");
        storage.remove("c");
        commitSnapshot(storage, "d", -1, 1, "d1", "d2");
        Assert.assertTrue(storage.contains("d", "d1").isMember());
        storage.remove("d");

        commitSnapshot(storage, "a", 2, 3, "a3");
        Assert.assertTrue(storage.contains("a", "a3").isMember());
        commitSnapshot(storage, "b", -1, 2, "b3");
        Assert.assertTrue(storage.contains("b", "b3").isMember());
    }

    @Test
    public void staleSnapshotAndSameCnReplacementCannotOverwriteNewerGeneration() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(10);
        commitSnapshot(storage, SEGMENT, -1, 1, "old");
        commitSnapshot(storage, SEGMENT, 1, 2, "new");
        Assert.assertTrue(storage.applySnapshot(SEGMENT, 1, 3, 1, stream(bytes("stale"))) instanceof LargeSegmentProducerStorage.StaleCommit);
        assertLookup(storage, SEGMENT, "new", LargeSegmentConsumerStorage.State.VALID, 2, true);
        Assert.assertFalse(storage.contains(SEGMENT, "stale").isMember());
    }

    @Test
    public void removeDuringBuildPreventsResurrection() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(10);
        commitSnapshot(storage, SEGMENT, -1, 1, "old");
        BlockingInputStream input = new BlockingInputStream(bytes("new\n"));
        AtomicReference<LargeSegmentProducerStorage.ApplyResult> result = new AtomicReference<>();
        Thread thread = new Thread(() -> result.set(storage.applySnapshot(SEGMENT, 1, 2, 1, input)));
        thread.start();
        Assert.assertTrue(input._entered.await(5, TimeUnit.SECONDS));
        storage.remove(SEGMENT);
        input._release.countDown();
        thread.join(5000);
        Assert.assertFalse(thread.isAlive());
        Assert.assertTrue(result.get() instanceof LargeSegmentProducerStorage.StaleCommit);
        Assert.assertEquals(LargeSegmentConsumerStorage.State.NOT_READY, storage.contains(SEGMENT, "new").state());
        Assert.assertFalse(storage.segmentNames().contains(SEGMENT));
    }

    @Test
    public void generationIdentityBackstopRejectsSameCnInFlightCommit() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(10);
        commitSnapshot(storage, SEGMENT, -1, 1, "old");
        BlockingInputStream input = new BlockingInputStream(bytes("stale\n"));
        AtomicReference<LargeSegmentProducerStorage.ApplyResult> result = new AtomicReference<>();
        Thread thread = new Thread(() -> result.set(storage.applySnapshot(SEGMENT, 1, 2, 1, input)));
        thread.start();
        Assert.assertTrue(input._entered.await(5, TimeUnit.SECONDS));
        commitSnapshot(storage, SEGMENT, 1, 1, "replacement");
        input._release.countDown();
        thread.join(5000);
        Assert.assertFalse(thread.isAlive());
        Assert.assertTrue(result.get() instanceof LargeSegmentProducerStorage.StaleCommit);
        Assert.assertTrue(storage.contains(SEGMENT, "replacement").isMember());
        Assert.assertFalse(storage.contains(SEGMENT, "stale").isMember());
    }

    @Test
    public void concurrentSegmentsCannotExceedGlobalCap() throws Exception {
        for (int iteration = 0; iteration < 30; iteration++) {
            InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(1);
            CountDownLatch start = new CountDownLatch(1);
            AtomicReference<LargeSegmentProducerStorage.ApplyResult> first = new AtomicReference<>();
            AtomicReference<LargeSegmentProducerStorage.ApplyResult> second = new AtomicReference<>();
            Thread firstThread = new Thread(() -> {
                await(start);
                first.set(storage.applySnapshot("a", -1, 1, 1, stream(bytes("a"))));
            });
            Thread secondThread = new Thread(() -> {
                await(start);
                second.set(storage.applySnapshot("b", -1, 1, 1, stream(bytes("b"))));
            });
            firstThread.start();
            secondThread.start();
            start.countDown();
            firstThread.join(5000);
            secondThread.join(5000);
            Assert.assertFalse(firstThread.isAlive());
            Assert.assertFalse(secondThread.isAlive());
            int committed = (first.get() instanceof LargeSegmentProducerStorage.Committed ? 1 : 0)
                    + (second.get() instanceof LargeSegmentProducerStorage.Committed ? 1 : 0);
            Assert.assertEquals(1, committed);
            Assert.assertTrue(first.get() instanceof LargeSegmentProducerStorage.CapacityExceeded
                    || second.get() instanceof LargeSegmentProducerStorage.CapacityExceeded);
            storage.remove(first.get() instanceof LargeSegmentProducerStorage.Committed ? "a" : "b");
            commitSnapshot(storage, "remaining-space-check", -1, 2, "z");
        }
    }

    @Test
    public void concurrentReadersSeeOneConsistentGeneration() throws Exception {
        final InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(10);
        commitSnapshot(storage, SEGMENT, -1, 0, "even");
        int readerCount = 4;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch writerDone = new CountDownLatch(1);
        ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();
        List<Thread> threads = new ArrayList<>();
        for (int reader = 0; reader < readerCount; reader++) {
            Thread thread = new Thread(() -> {
                await(start);
                try {
                    for (int iteration = 0; iteration < 1000; iteration++) {
                        LargeSegmentConsumerStorage.LookupResult odd = storage.contains(SEGMENT, "odd");
                        LargeSegmentConsumerStorage.LookupResult even = storage.contains(SEGMENT, "even");
                        Assert.assertEquals(odd.changeNumber() % 2 == 1, odd.isMember());
                        Assert.assertEquals(even.changeNumber() % 2 == 0, even.isMember());
                    }
                } catch (Throwable failure) {
                    failures.add(failure);
                }
            });
            threads.add(thread);
            thread.start();
        }
        Thread writer = new Thread(() -> {
            await(start);
            try {
                for (int cn = 1; cn <= 200; cn++) {
                    commitSnapshot(storage, SEGMENT, cn - 1, cn, cn % 2 == 0 ? "even" : "odd");
                }
            } catch (Throwable failure) {
                failures.add(failure);
            } finally {
                writerDone.countDown();
            }
        });
        writer.start();
        start.countDown();
        Assert.assertTrue(writerDone.await(10, TimeUnit.SECONDS));
        for (Thread thread : threads) {
            thread.join(5000);
            Assert.assertFalse(thread.isAlive());
        }
        writer.join(5000);
        Assert.assertFalse(writer.isAlive());
        Assert.assertTrue(failures.toString(), failures.isEmpty());
    }

    private static LargeSegmentProducerStorage.Committed commitSnapshot(InMemoryLargeSegmentStorage storage, String name,
                                                                 long expectedCn, long targetCn, String... keys) throws Exception {
        return assertCommitted(storage.applySnapshot(name, expectedCn, targetCn, keys.length, stream(snapshotBytes(keys))), targetCn, keys.length);
    }

    private static LargeSegmentProducerStorage.Committed assertCommitted(LargeSegmentProducerStorage.ApplyResult result, long cn, int keys) {
        Assert.assertTrue(String.valueOf(result), result instanceof LargeSegmentProducerStorage.Committed);
        LargeSegmentProducerStorage.Committed committed = (LargeSegmentProducerStorage.Committed) result;
        Assert.assertEquals(cn, committed.changeNumber());
        Assert.assertEquals(keys, committed.keys());
        return committed;
    }

    private static void assertInvalid(LargeSegmentProducerStorage.ApplyResult result, String reason) {
        Assert.assertTrue(result instanceof LargeSegmentProducerStorage.Invalid);
        Assert.assertEquals(reason, ((LargeSegmentProducerStorage.Invalid) result).reason());
    }

    private static void assertStreamError(LargeSegmentProducerStorage.ApplyResult result) {
        Assert.assertTrue(result instanceof LargeSegmentProducerStorage.Error);
        LargeSegmentProducerStorage.Error error = (LargeSegmentProducerStorage.Error) result;
        Assert.assertEquals(LargeSegmentProducerStorage.STREAM_ERROR, error.reason());
        Assert.assertTrue(error.cause() instanceof IOException);
    }

    private static void assertLookup(InMemoryLargeSegmentStorage storage, String name, String key,
                                     LargeSegmentConsumerStorage.State state, long cn, boolean member) {
        LargeSegmentConsumerStorage.LookupResult result = storage.contains(name, key);
        Assert.assertEquals(state, result.state());
        Assert.assertEquals(cn, result.changeNumber());
        Assert.assertEquals(member, result.isMember());
    }

    private static byte[] snapshotBytes(String... keys) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        for (String key : keys) {
            output.write(bytes(key));
            output.write('\n');
        }
        return output.toByteArray();
    }

    private static LargeSegmentProducerStorage.DeltaHop hop(long sc, long tc, String content) {
        return new LargeSegmentProducerStorage.DeltaHop(sc, tc, stream(bytes(content)));
    }

    private static InputStream stream(byte[] content) {
        return new ByteArrayInputStream(content);
    }

    private static byte[] bytes(String content) {
        return content.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] gzip(byte[] content) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(output)) {
            gzip.write(content);
        }
        return output.toByteArray();
    }

    private static String repeat(char value, int count) {
        char[] chars = new char[count];
        Arrays.fill(chars, value);
        return new String(chars);
    }

    private static String repeat(String value, int count) {
        StringBuilder result = new StringBuilder(value.length() * count);
        for (int index = 0; index < count; index++) {
            result.append(value);
        }
        return result.toString();
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("latch timed out");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static ByteArrayInputStream emptyStream() {
        return new ByteArrayInputStream(new byte[0]);
    }

    private static void assertStale(LargeSegmentProducerStorage.ApplyResult result) {
        Assert.assertTrue(result instanceof LargeSegmentProducerStorage.StaleCommit);
    }

    private static final class LegacyStorage implements LargeSegmentProducerStorage {
        private int _delegations;

        @Override
        public long changeNumber(String name) {
            return -1;
        }

        @Override
        public Set<String> segmentNames() {
            return Collections.emptySet();
        }

        @Override
        public List<Integer> acceptedFormats() {
            return Collections.singletonList(1);
        }

        @Override
        public boolean canAdmit(String name, long k) {
            _delegations++;
            return true;
        }

        @Override
        public ApplyResult applySnapshot(String name, long expectedStartCn, long targetCn, long k, InputStream stream) {
            _delegations++;
            return new Committed(targetCn, (int) k);
        }

        @Override
        public ApplyResult applyDeltaChain(String name, long expectedStartCn, long targetCn, List<DeltaHop> hops) {
            _delegations++;
            return new Committed(targetCn, hops.size());
        }

        @Override
        public ApplyResult setEmpty(String name, long expectedStartCn, long cn) {
            _delegations++;
            return new Committed(cn, 0);
        }

        @Override
        public void remove(String name) {
        }

        @Override
        public void markCorrupt(String name) {
        }
    }

    private static final class ContentCase {
        private final byte[] _bytes;
        private final int _declaredKeys;

        private ContentCase(byte[] bytes, int declaredKeys) {
            _bytes = bytes;
            _declaredKeys = declaredKeys;
        }
    }

    private static class TrackingInputStream extends ByteArrayInputStream {
        protected int _closeCalls;

        protected TrackingInputStream(byte[] content) {
            super(content);
        }

        @Override
        public void close() throws IOException {
            super.close();
            _closeCalls++;
        }
    }

    private static final class ThrowingCloseInputStream extends TrackingInputStream {
        private ThrowingCloseInputStream(byte[] content) {
            super(content);
        }

        @Override
        public void close() throws IOException {
            super.close();
            throw new IOException("close failure");
        }
    }

    private static final class FailingInputStream extends InputStream {
        private final IOException _failure = new IOException("injected read failure");

        @Override
        public int read() throws IOException {
            throw _failure;
        }
    }

    private static final class BlockingInputStream extends InputStream {
        private final byte[] _content;
        private final CountDownLatch _entered = new CountDownLatch(1);
        private final CountDownLatch _release = new CountDownLatch(1);
        private int _position;
        private boolean _blocked;

        private BlockingInputStream(byte[] content) {
            _content = content;
        }

        @Override
        public int read() throws IOException {
            if (!_blocked) {
                _blocked = true;
                _entered.countDown();
                try {
                    if (!_release.await(5, TimeUnit.SECONDS)) {
                        throw new IOException("release timed out");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
            }
            if (_position == _content.length) {
                return -1;
            }
            return _content[_position++] & 0xff;
        }
    }
}
