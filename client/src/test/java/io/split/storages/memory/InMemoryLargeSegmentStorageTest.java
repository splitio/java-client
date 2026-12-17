package io.split.storages.memory;

import io.split.storages.LargeSegmentStorage;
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
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

public class InMemoryLargeSegmentStorageTest {
    private static final String SEGMENT = "segment";

    @Test
    public void lookupUsesUnsignedUtf8OrderingAndExactBytes() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(20);
        String privateUse = "\uE000";
        String supplementary = "\uD800\uDC00";
        commitSnapshot(storage, SEGMENT, -1, 1, privateUse, supplementary);
        Assert.assertTrue(storage.lookup(SEGMENT, privateUse).isMember());
        Assert.assertTrue(storage.lookup(SEGMENT, supplementary).isMember());
        assertInvalid(storage.applySnapshot(SEGMENT, 1, 2, 2, stream(bytes(supplementary + "\n" + privateUse + "\n"))),
                LargeSegmentStorage.SNAPSHOT_INVALID);

        commitSnapshot(storage, "exact", -1, 1, " key", "+key", "-key", "a", "aa", "key", "key ", "\u00E9");
        Assert.assertTrue(storage.lookup("exact", " key").isMember());
        Assert.assertTrue(storage.lookup("exact", "key ").isMember());
        Assert.assertTrue(storage.lookup("exact", "+key").isMember());
        Assert.assertTrue(storage.lookup("exact", "-key").isMember());
        Assert.assertTrue(storage.lookup("exact", "a").isMember());
        Assert.assertTrue(storage.lookup("exact", "aa").isMember());
        Assert.assertFalse(storage.lookup("exact", "e\u0301").isMember());
        Assert.assertFalse(storage.lookup("exact", "Key").isMember());
        Assert.assertFalse(storage.lookup("exact", "key  ").isMember());
    }

    @Test
    public void lookupEnforcesByteLimitsAndStatePrecedence() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(20);
        String key250 = repeat('a', 250);
        String key251 = repeat('a', 251);
        String multibyte250 = repeat("\u00E9", 125);
        String multibyte252 = repeat("\u00E9", 126);
        commitSnapshot(storage, SEGMENT, -1, 1, key250);
        Assert.assertTrue(storage.lookup(SEGMENT, key250).isMember());
        Assert.assertFalse(storage.lookup(SEGMENT, key251).isMember());
        Assert.assertFalse(storage.lookup(SEGMENT, "\uD800").isMember());
        Assert.assertFalse(storage.lookup(SEGMENT, "").isMember());
        assertInvalid(storage.applySnapshot(SEGMENT, 1, 2, 1, stream(bytes(key251))), LargeSegmentStorage.SNAPSHOT_INVALID);
        assertInvalid(storage.applySnapshot(SEGMENT, 1, 2, 1, stream(bytes(multibyte252))), LargeSegmentStorage.SNAPSHOT_INVALID);
        commitSnapshot(storage, "multibyte", -1, 1, multibyte250);
        Assert.assertTrue(storage.lookup("multibyte", multibyte250).isMember());

        Assert.assertEquals(LargeSegmentStorage.State.NOT_READY, storage.lookup("absent", "\uD800").state());
        storage.markCorrupt("corrupt");
        Assert.assertEquals(LargeSegmentStorage.State.CORRUPT, storage.lookup("corrupt", "\uD800").state());
        storage = new InMemoryLargeSegmentStorage(0);
        Assert.assertFalse(storage.canAdmit("capacity", 1));
        Assert.assertEquals(LargeSegmentStorage.State.CAPACITY_EXCEEDED, storage.lookup("capacity", "\uD800").state());
    }

    @Test
    public void statesExposeDiagnosticAndSyncableChangeNumbers() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(2);
        Assert.assertEquals(LargeSegmentStorage.State.NOT_READY, storage.lookup(SEGMENT, "a").state());
        Assert.assertEquals(-1, storage.changeNumber(SEGMENT));
        commitSnapshot(storage, SEGMENT, -1, 10, "a");
        assertLookup(storage, SEGMENT, "a", LargeSegmentStorage.State.VALID, 10, true);
        Assert.assertEquals(10, storage.changeNumber(SEGMENT));

        Assert.assertTrue(storage.setEmpty(SEGMENT, 10, 11) instanceof LargeSegmentStorage.Committed);
        assertLookup(storage, SEGMENT, "a", LargeSegmentStorage.State.EMPTY, 11, false);
        Assert.assertEquals(11, storage.changeNumber(SEGMENT));
        storage.markCorrupt(SEGMENT);
        assertLookup(storage, SEGMENT, "a", LargeSegmentStorage.State.CORRUPT, 11, false);
        Assert.assertEquals(-1, storage.changeNumber(SEGMENT));

        Assert.assertFalse(storage.canAdmit(SEGMENT, 3));
        assertLookup(storage, SEGMENT, "a", LargeSegmentStorage.State.CAPACITY_EXCEEDED, 11, false);
        Assert.assertEquals(-1, storage.changeNumber(SEGMENT));
        storage.remove(SEGMENT);
        Assert.assertEquals(LargeSegmentStorage.State.NOT_READY, storage.lookup(SEGMENT, "a").state());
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
                    LargeSegmentStorage.SNAPSHOT_INVALID);
            assertLookup(storage, SEGMENT, "old", LargeSegmentStorage.State.VALID, 7, true);
            Assert.assertFalse(storage.lookup(SEGMENT, "new").isMember());
        }
    }

    @Test
    public void snapshotValidatesDeclaredCountAndAbsentFailure() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(10);
        commitSnapshot(storage, SEGMENT, -1, 7, "old");
        assertInvalid(storage.applySnapshot(SEGMENT, 7, 8, 1, stream(bytes("a\nb\n"))), LargeSegmentStorage.SNAPSHOT_INVALID);
        assertInvalid(storage.applySnapshot(SEGMENT, 7, 8, 3, stream(bytes("a\nb\n"))), LargeSegmentStorage.SNAPSHOT_INVALID);
        assertLookup(storage, SEGMENT, "old", LargeSegmentStorage.State.VALID, 7, true);

        assertInvalid(storage.applySnapshot("absent", -1, 1, 1, stream(bytes("b\na\n"))), LargeSegmentStorage.SNAPSHOT_INVALID);
        Assert.assertEquals(LargeSegmentStorage.State.NOT_READY, storage.lookup("absent", "a").state());
        Assert.assertFalse(storage.segmentNames().contains("absent"));
    }

    @Test
    public void snapshotAcceptsPlainGzipEofAndTerminalNewline() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(10);
        commitSnapshot(storage, "plain", -1, 1, "a", "b");
        Assert.assertTrue(storage.lookup("plain", "a").isMember());
        Assert.assertTrue(storage.lookup("plain", "b").isMember());

        LargeSegmentStorage.ApplyResult gzip = storage.applySnapshot("gzip", -1, 2, 1,
                new GZIPInputStream(stream(gzip(bytes("compressed\n")))));
        assertCommitted(gzip, 2, 1);
        Assert.assertTrue(storage.lookup("gzip", "compressed").isMember());

        assertCommitted(storage.applySnapshot("eof", -1, 3, 1, stream(bytes("last"))), 3, 1);
        Assert.assertTrue(storage.lookup("eof", "last").isMember());
        assertCommitted(storage.applySnapshot("newline", -1, 4, 1, stream(bytes("last\n"))), 4, 1);
        Assert.assertTrue(storage.lookup("newline", "last").isMember());
    }

    @Test
    public void snapshotStreamFailuresPreservePriorGeneration() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(10);
        commitSnapshot(storage, SEGMENT, -1, 7, "old");
        byte[] truncated = gzip(bytes("new\n"));
        truncated = Arrays.copyOf(truncated, truncated.length - 5);
        LargeSegmentStorage.ApplyResult gzipResult = storage.applySnapshot(SEGMENT, 7, 8, 1,
                new GZIPInputStream(stream(truncated)));
        assertStreamError(gzipResult);
        assertLookup(storage, SEGMENT, "old", LargeSegmentStorage.State.VALID, 7, true);

        LargeSegmentStorage.ApplyResult readResult = storage.applySnapshot(SEGMENT, 7, 8, 1, new FailingInputStream());
        assertStreamError(readResult);
        assertLookup(storage, SEGMENT, "old", LargeSegmentStorage.State.VALID, 7, true);
    }

    @Test
    public void deltaSupportsOperationsMultipleHopsAndEmptyBase() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(20);
        commitSnapshot(storage, SEGMENT, -1, 10, "a", "c");
        LargeSegmentStorage.DeltaHop first = hop(10, 11, "+b\n-c\n");
        Assert.assertEquals(10, first.sc());
        Assert.assertEquals(11, first.tc());
        assertCommitted(storage.applyDelta(SEGMENT, 10, 11, Collections.singletonList(first)), 11, 2);
        Assert.assertTrue(storage.lookup(SEGMENT, "a").isMember());
        Assert.assertTrue(storage.lookup(SEGMENT, "b").isMember());
        Assert.assertFalse(storage.lookup(SEGMENT, "c").isMember());

        assertCommitted(storage.applyDelta(SEGMENT, 11, 12, Collections.singletonList(hop(11, 12, "+a\n-z\n"))), 12, 2);
        Assert.assertTrue(storage.lookup(SEGMENT, "a").isMember());
        Assert.assertTrue(storage.lookup(SEGMENT, "b").isMember());

        assertCommitted(storage.applyDelta(SEGMENT, 12, 14, Arrays.asList(
                hop(12, 13, "+c\n"), hop(13, 14, "-b\n+d\n"))), 14, 3);
        Assert.assertTrue(storage.lookup(SEGMENT, "a").isMember());
        Assert.assertTrue(storage.lookup(SEGMENT, "c").isMember());
        Assert.assertTrue(storage.lookup(SEGMENT, "d").isMember());
        Assert.assertFalse(storage.lookup(SEGMENT, "b").isMember());

        Assert.assertTrue(storage.setEmpty("empty", -1, 20) instanceof LargeSegmentStorage.Committed);
        assertCommitted(storage.applyDelta("empty", 20, 21, Collections.singletonList(hop(20, 21, "+recovered\n"))), 21, 1);
        Assert.assertTrue(storage.lookup("empty", "recovered").isMember());
    }

    @Test
    public void deltaKeysExcludeOperatorsForOrdering() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(20);
        commitSnapshot(storage, SEGMENT, -1, 1, "-key", "a");
        assertCommitted(storage.applyDelta(SEGMENT, 1, 2, Collections.singletonList(hop(1, 2, "++key\n--key\n"))), 2, 2);
        Assert.assertTrue(storage.lookup(SEGMENT, "+key").isMember());
        Assert.assertFalse(storage.lookup(SEGMENT, "-key").isMember());

        assertCommitted(storage.applyDelta(SEGMENT, 2, 3, Collections.singletonList(hop(2, 3, "-a\n+b\n"))), 3, 2);
        Assert.assertFalse(storage.lookup(SEGMENT, "a").isMember());
        Assert.assertTrue(storage.lookup(SEGMENT, "b").isMember());
        assertInvalid(storage.applyDelta(SEGMENT, 3, 4, Collections.singletonList(hop(3, 4, "+b\n-a\n"))),
                LargeSegmentStorage.DELTA_INVALID);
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
            assertInvalid(storage.applyDelta(SEGMENT, 7, 8, Collections.singletonList(new LargeSegmentStorage.DeltaHop(7, 8, stream(content)))),
                    LargeSegmentStorage.DELTA_INVALID);
            assertLookup(storage, SEGMENT, "old", LargeSegmentStorage.State.VALID, 7, true);
        }

        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(20);
        commitSnapshot(storage, SEGMENT, -1, 7, "old");
        assertInvalid(storage.applyDelta(SEGMENT, 7, 9, Arrays.asList(
                hop(7, 8, "+new\n"), hop(8, 9, "invalid\n"))), LargeSegmentStorage.DELTA_INVALID);
        assertLookup(storage, SEGMENT, "old", LargeSegmentStorage.State.VALID, 7, true);
        Assert.assertFalse(storage.lookup(SEGMENT, "new").isMember());
    }

    @Test
    public void deltaStreamFailuresAndUnusableBasesPreserveState() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(1);
        commitSnapshot(storage, SEGMENT, -1, 7, "old");
        byte[] truncated = gzip(bytes("+new\n"));
        truncated = Arrays.copyOf(truncated, truncated.length - 5);
        assertStreamError(storage.applyDelta(SEGMENT, 7, 8, Collections.singletonList(
                new LargeSegmentStorage.DeltaHop(7, 8, new GZIPInputStream(stream(truncated))))));
        assertStreamError(storage.applyDelta(SEGMENT, 7, 8, Collections.singletonList(
                new LargeSegmentStorage.DeltaHop(7, 8, new FailingInputStream()))));
        assertLookup(storage, SEGMENT, "old", LargeSegmentStorage.State.VALID, 7, true);

        assertInvalid(storage.applyDelta("absent", -1, 1, Collections.singletonList(hop(-1, 1, "+a\n"))),
                LargeSegmentStorage.DELTA_INVALID);
        storage.markCorrupt("corrupt");
        assertInvalid(storage.applyDelta("corrupt", -1, 1, Collections.singletonList(hop(-1, 1, "+a\n"))),
                LargeSegmentStorage.DELTA_INVALID);
        Assert.assertEquals(LargeSegmentStorage.State.CORRUPT, storage.lookup("corrupt", "a").state());
        Assert.assertFalse(storage.canAdmit("capacity", 2));
        assertInvalid(storage.applyDelta("capacity", -1, 1, Collections.singletonList(hop(-1, 1, "+a\n"))),
                LargeSegmentStorage.DELTA_INVALID);
        Assert.assertEquals(LargeSegmentStorage.State.CAPACITY_EXCEEDED, storage.lookup("capacity", "a").state());
    }

    @Test
    public void staleDeltaReapplyDoesNotChangeCommittedResult() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(10);
        commitSnapshot(storage, SEGMENT, -1, 1, "a");
        assertCommitted(storage.applyDelta(SEGMENT, 1, 2, Collections.singletonList(hop(1, 2, "+b\n"))), 2, 2);
        LargeSegmentStorage.ApplyResult stale = storage.applyDelta(SEGMENT, 1, 2, Collections.singletonList(hop(1, 2, "+b\n")));
        Assert.assertTrue(stale instanceof LargeSegmentStorage.StaleCommit);
        assertLookup(storage, SEGMENT, "a", LargeSegmentStorage.State.VALID, 2, true);
        assertLookup(storage, SEGMENT, "b", LargeSegmentStorage.State.VALID, 2, true);
        Assert.assertTrue(storage.setEmpty(SEGMENT, 1, 3) instanceof LargeSegmentStorage.StaleCommit);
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
        assertLookup(storage, "a", "a1", LargeSegmentStorage.State.CAPACITY_EXCEEDED, 1, false);
        Assert.assertEquals(-1, storage.changeNumber("a"));
        Assert.assertTrue(storage.lookup("b", "b1").isMember());
        String log = output.toString();
        Assert.assertTrue(log.contains("segment a"));
        Assert.assertTrue(log.contains("requires 3 keys"));
        Assert.assertTrue(log.contains("cap 3"));
        commitSnapshot(storage, "c", -1, 1, "c1", "c2");
        Assert.assertTrue(storage.lookup("c", "c2").isMember());

        storage = new InMemoryLargeSegmentStorage(3);
        commitSnapshot(storage, "a", -1, 1, "a1", "a2");
        commitSnapshot(storage, "b", -1, 1, "b1");
        commitSnapshot(storage, "a", 1, 2, "a3");
        commitSnapshot(storage, "c", -1, 1, "c1");
        Assert.assertTrue(storage.lookup("a", "a3").isMember());
        Assert.assertTrue(storage.lookup("c", "c1").isMember());
        storage.remove("c");
        assertCommitted(storage.applyDelta("a", 2, 3, Collections.singletonList(hop(2, 3, "+a4\n"))), 3, 2);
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
            LargeSegmentStorage.ApplyResult result = storage.applySnapshot(SEGMENT, 7, 8, 3, stream(bytes("a\nb\nc\n")));
            Assert.assertTrue(result instanceof LargeSegmentStorage.CapacityExceeded);
        } finally {
            logger.removeAppender(appender);
        }
        assertLookup(storage, SEGMENT, "a", LargeSegmentStorage.State.CAPACITY_EXCEEDED, 7, false);
        Assert.assertEquals(-1, storage.changeNumber(SEGMENT));
        String log = output.toString();
        Assert.assertTrue(log.contains(SEGMENT));
        Assert.assertTrue(log.contains("3"));
        Assert.assertTrue(log.contains("2"));
        commitSnapshot(storage, "other", -1, 1, "x", "y");
        storage.remove("other");
        commitSnapshot(storage, SEGMENT, -1, 9, "z");
        Assert.assertTrue(storage.lookup(SEGMENT, "z").isMember());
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
            LargeSegmentStorage.ApplyResult result = storage.applyDelta(SEGMENT, 7, 8,
                    Collections.singletonList(hop(7, 8, "+c\n")));
            Assert.assertTrue(result instanceof LargeSegmentStorage.CapacityExceeded);
        } finally {
            logger.removeAppender(appender);
        }
        assertLookup(storage, SEGMENT, "a", LargeSegmentStorage.State.VALID, 7, true);
        assertLookup(storage, SEGMENT, "b", LargeSegmentStorage.State.VALID, 7, true);
        Assert.assertFalse(storage.lookup(SEGMENT, "c").isMember());
        Assert.assertEquals(7, storage.changeNumber(SEGMENT));
        String log = output.toString();
        Assert.assertTrue(log.contains(SEGMENT));
        Assert.assertTrue(log.contains("3"));
        Assert.assertTrue(log.contains("cap 3"));

        storage.remove("other");
        assertCommitted(storage.applyDelta(SEGMENT, 7, 8, Collections.singletonList(hop(7, 8, "+c\n"))), 8, 3);
        Assert.assertTrue(storage.lookup(SEGMENT, "c").isMember());
    }

    @Test
    public void deltaChecksOnlyFinalMergedCount() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(2);
        commitSnapshot(storage, SEGMENT, -1, 1, "a");
        commitSnapshot(storage, "other", -1, 1, "x");
        assertCommitted(storage.applyDelta(SEGMENT, 1, 3, Arrays.asList(
                hop(1, 2, "+b\n+c\n"), hop(2, 3, "-b\n-c\n"))), 3, 1);
        Assert.assertTrue(storage.lookup(SEGMENT, "a").isMember());
        Assert.assertFalse(storage.lookup(SEGMENT, "b").isMember());
        Assert.assertFalse(storage.lookup(SEGMENT, "c").isMember());
        Assert.assertTrue(storage.lookup("other", "x").isMember());
    }

    @Test
    public void emptyCorruptAndRemoveReleaseCapacityAndAllowRecovery() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(2);
        commitSnapshot(storage, "a", -1, 1, "a1", "a2");
        Assert.assertTrue(storage.setEmpty("a", 1, 2) instanceof LargeSegmentStorage.Committed);
        commitSnapshot(storage, "b", -1, 1, "b1", "b2");
        storage.markCorrupt("b");
        commitSnapshot(storage, "c", -1, 1, "c1", "c2");
        storage.remove("c");
        commitSnapshot(storage, "d", -1, 1, "d1", "d2");
        Assert.assertTrue(storage.lookup("d", "d1").isMember());
        storage.remove("d");

        commitSnapshot(storage, "a", 2, 3, "a3");
        Assert.assertTrue(storage.lookup("a", "a3").isMember());
        commitSnapshot(storage, "b", -1, 2, "b3");
        Assert.assertTrue(storage.lookup("b", "b3").isMember());
    }

    @Test
    public void staleSnapshotAndSameCnReplacementCannotOverwriteNewerGeneration() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(10);
        commitSnapshot(storage, SEGMENT, -1, 1, "old");
        commitSnapshot(storage, SEGMENT, 1, 2, "new");
        Assert.assertTrue(storage.applySnapshot(SEGMENT, 1, 3, 1, stream(bytes("stale"))) instanceof LargeSegmentStorage.StaleCommit);
        assertLookup(storage, SEGMENT, "new", LargeSegmentStorage.State.VALID, 2, true);
        Assert.assertFalse(storage.lookup(SEGMENT, "stale").isMember());
    }

    @Test
    public void removeDuringBuildPreventsResurrection() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(10);
        commitSnapshot(storage, SEGMENT, -1, 1, "old");
        BlockingInputStream input = new BlockingInputStream(bytes("new\n"));
        AtomicReference<LargeSegmentStorage.ApplyResult> result = new AtomicReference<>();
        Thread thread = new Thread(() -> result.set(storage.applySnapshot(SEGMENT, 1, 2, 1, input)));
        thread.start();
        Assert.assertTrue(input._entered.await(5, TimeUnit.SECONDS));
        storage.remove(SEGMENT);
        input._release.countDown();
        thread.join(5000);
        Assert.assertFalse(thread.isAlive());
        Assert.assertTrue(result.get() instanceof LargeSegmentStorage.StaleCommit);
        Assert.assertEquals(LargeSegmentStorage.State.NOT_READY, storage.lookup(SEGMENT, "new").state());
        Assert.assertFalse(storage.segmentNames().contains(SEGMENT));
    }

    @Test
    public void generationIdentityBackstopRejectsSameCnInFlightCommit() throws Exception {
        InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(10);
        commitSnapshot(storage, SEGMENT, -1, 1, "old");
        BlockingInputStream input = new BlockingInputStream(bytes("stale\n"));
        AtomicReference<LargeSegmentStorage.ApplyResult> result = new AtomicReference<>();
        Thread thread = new Thread(() -> result.set(storage.applySnapshot(SEGMENT, 1, 2, 1, input)));
        thread.start();
        Assert.assertTrue(input._entered.await(5, TimeUnit.SECONDS));
        commitSnapshot(storage, SEGMENT, 1, 1, "replacement");
        input._release.countDown();
        thread.join(5000);
        Assert.assertFalse(thread.isAlive());
        Assert.assertTrue(result.get() instanceof LargeSegmentStorage.StaleCommit);
        Assert.assertTrue(storage.lookup(SEGMENT, "replacement").isMember());
        Assert.assertFalse(storage.lookup(SEGMENT, "stale").isMember());
    }

    @Test
    public void concurrentSegmentsCannotExceedGlobalCap() throws Exception {
        for (int iteration = 0; iteration < 30; iteration++) {
            InMemoryLargeSegmentStorage storage = new InMemoryLargeSegmentStorage(1);
            CountDownLatch start = new CountDownLatch(1);
            AtomicReference<LargeSegmentStorage.ApplyResult> first = new AtomicReference<>();
            AtomicReference<LargeSegmentStorage.ApplyResult> second = new AtomicReference<>();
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
            int committed = (first.get() instanceof LargeSegmentStorage.Committed ? 1 : 0)
                    + (second.get() instanceof LargeSegmentStorage.Committed ? 1 : 0);
            Assert.assertEquals(1, committed);
            Assert.assertTrue(first.get() instanceof LargeSegmentStorage.CapacityExceeded
                    || second.get() instanceof LargeSegmentStorage.CapacityExceeded);
            storage.remove(first.get() instanceof LargeSegmentStorage.Committed ? "a" : "b");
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
                        LargeSegmentStorage.LookupResult odd = storage.lookup(SEGMENT, "odd");
                        LargeSegmentStorage.LookupResult even = storage.lookup(SEGMENT, "even");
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

    private static LargeSegmentStorage.Committed commitSnapshot(InMemoryLargeSegmentStorage storage, String name,
                                                                 long expectedCn, long targetCn, String... keys) throws Exception {
        return assertCommitted(storage.applySnapshot(name, expectedCn, targetCn, keys.length, stream(snapshotBytes(keys))), targetCn, keys.length);
    }

    private static LargeSegmentStorage.Committed assertCommitted(LargeSegmentStorage.ApplyResult result, long cn, int keys) {
        Assert.assertTrue(String.valueOf(result), result instanceof LargeSegmentStorage.Committed);
        LargeSegmentStorage.Committed committed = (LargeSegmentStorage.Committed) result;
        Assert.assertEquals(cn, committed.changeNumber());
        Assert.assertEquals(keys, committed.keys());
        return committed;
    }

    private static void assertInvalid(LargeSegmentStorage.ApplyResult result, String reason) {
        Assert.assertTrue(result instanceof LargeSegmentStorage.Invalid);
        Assert.assertEquals(reason, ((LargeSegmentStorage.Invalid) result).reason());
    }

    private static void assertStreamError(LargeSegmentStorage.ApplyResult result) {
        Assert.assertTrue(result instanceof LargeSegmentStorage.Error);
        Assert.assertEquals(LargeSegmentStorage.STREAM_ERROR, ((LargeSegmentStorage.Error) result).reason());
    }

    private static void assertLookup(InMemoryLargeSegmentStorage storage, String name, String key,
                                     LargeSegmentStorage.State state, long cn, boolean member) {
        LargeSegmentStorage.LookupResult result = storage.lookup(name, key);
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

    private static LargeSegmentStorage.DeltaHop hop(long sc, long tc, String content) {
        return new LargeSegmentStorage.DeltaHop(sc, tc, stream(bytes(content)));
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

    private static final class ContentCase {
        private final byte[] _bytes;
        private final int _declaredKeys;

        private ContentCase(byte[] bytes, int declaredKeys) {
            _bytes = bytes;
            _declaredKeys = declaredKeys;
        }
    }

    private static final class FailingInputStream extends InputStream {
        @Override
        public int read() throws IOException {
            throw new IOException("injected read failure");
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
