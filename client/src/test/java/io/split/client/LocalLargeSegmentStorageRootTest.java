package io.split.client;

import com.google.gson.JsonObject;
import io.split.client.utils.Json;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Tests local storage-root safety, locking, layout, and state commits. */
public class LocalLargeSegmentStorageRootTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-23T00:00:00Z"), ZoneOffset.UTC);

    /** Temporary directories used by the storage-root scenarios. */
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    /** Verifies network and FUSE filesystems are rejected without creating the storage root. */
    @Test
    public void unsupportedFilesystemIsRejectedWithoutTouchingPath() throws Exception {
        Path root = folder.getRoot().toPath().resolve("unsupported");
        LocalLargeSegmentStorageRoot storage = LocalLargeSegmentStorageRoot.open(root, "nfs4");
        Assert.assertFalse(storage.isEnabled());
        Assert.assertFalse(storage.initializeAfterAuth("env-one", "test-writer", CLOCK));
        Assert.assertEquals(0, storage.readState(CLOCK).seq);
        storage.writeState(new LocalLargeSegmentStorageRoot.State(1, "before", Collections.emptyMap()), CLOCK);
        Assert.assertFalse(Files.exists(root));
        Assert.assertFalse(LocalLargeSegmentStorageRoot.isSupportedFilesystem("fuseblk"));
        Assert.assertFalse(LocalLargeSegmentStorageRoot.isSupportedFilesystem(null));
        Assert.assertFalse(LocalLargeSegmentStorageRoot.open(null, "ext4").isEnabled());
        for (String type : new String[]{"ext2", "ext3", "ext4", "xfs", "btrfs", "zfs", "tmpfs", "ramfs",
                "overlay", "rootfs", "ntfs", "vfat", "exfat", "apfs", "hfs+", "ufs"}) {
            Assert.assertTrue(type, LocalLargeSegmentStorageRoot.isSupportedFilesystem(type));
        }
        storage.close();
        Assert.assertTrue(LocalLargeSegmentStorageRoot.isSupportedFilesystem("ext4"));
        Assert.assertTrue(LocalLargeSegmentStorageRoot.isSupportedFilesystem("tmpfs"));
    }

    /** Verifies production open detects the backing filesystem and exposes the configured root. */
    @Test
    public void openDetectsLocalFilesystem() throws Exception {
        Path root = folder.getRoot().toPath().resolve("detected");
        LocalLargeSegmentStorageRoot storage = LocalLargeSegmentStorageRoot.open(root);
        Assert.assertTrue(storage.isEnabled());
        Assert.assertEquals(root, storage.path());
        storage.close();
    }

    /** Verifies a directory with unrelated content is refused without modifying it. */
    @Test
    public void foreignDirectoryIsRefusedWithoutTouchingContent() throws Exception {
        Path root = folder.getRoot().toPath().resolve("foreign");
        Files.createDirectories(root);
        Path existing = root.resolve("existing.txt");
        Files.write(existing, "keep".getBytes(StandardCharsets.UTF_8));
        LocalLargeSegmentStorageRoot storage = LocalLargeSegmentStorageRoot.open(root, "ext4");
        Assert.assertFalse(storage.isEnabled());
        Assert.assertEquals("keep", new String(Files.readAllBytes(existing), StandardCharsets.UTF_8));
        Assert.assertFalse(Files.exists(root.resolve("LOCK")));

        Path regularFile = folder.getRoot().toPath().resolve("regular-file");
        Files.write(regularFile, "keep".getBytes(StandardCharsets.UTF_8));
        Assert.assertFalse(LocalLargeSegmentStorageRoot.open(regularFile, "ext4").isEnabled());
        Assert.assertEquals("keep", new String(Files.readAllBytes(regularFile), StandardCharsets.UTF_8));
    }

    /** Verifies a layout marker does not make unrelated content an owned storage root. */
    @Test
    public void foreignDirectoryWithLayoutIsRefused() throws Exception {
        Path root = folder.getRoot().toPath().resolve("foreign-layout");
        Files.createDirectories(root);
        Files.write(root.resolve("layout.json"), "{}".getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("unrelated.txt"), "keep".getBytes(StandardCharsets.UTF_8));

        LocalLargeSegmentStorageRoot storage = LocalLargeSegmentStorageRoot.open(root, "ext4");
        Assert.assertFalse(storage.isEnabled());
        Assert.assertEquals("keep", new String(Files.readAllBytes(root.resolve("unrelated.txt")),
                StandardCharsets.UTF_8));
        Assert.assertFalse(Files.exists(root.resolve("LOCK")));
    }

    /** Verifies a second factory cannot acquire the same lock and LOCK is never deleted. */
    @Test
    public void secondFactoryIsDisabledAndLockSurvivesClose() throws Exception {
        Path root = folder.getRoot().toPath().resolve("lock");
        LocalLargeSegmentStorageRoot first = LocalLargeSegmentStorageRoot.open(root, "ext4");
        Assert.assertTrue(first.isEnabled());
        LocalLargeSegmentStorageRoot second = LocalLargeSegmentStorageRoot.open(root, "ext4");
        Assert.assertFalse(second.isEnabled());
        first.close();
        Assert.assertTrue(Files.exists(root.resolve("LOCK")));
        LocalLargeSegmentStorageRoot third = LocalLargeSegmentStorageRoot.open(root, "ext4");
        Assert.assertTrue(third.isEnabled());
        third.close();
        Assert.assertTrue(Files.exists(root.resolve("LOCK")));
    }

    /** Verifies a lock held by an external JVM disables this factory. */
    @Test
    public void secondJvmLockIsRejected() throws Exception {
        Path root = folder.getRoot().toPath().resolve("jvm-lock");
        Path signal = folder.getRoot().toPath().resolve("jvm-lock-signal");
        String executable = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT)
                .contains("win") ? "java.exe" : "java";
        String java = new File(new File(System.getProperty("java.home"), "bin"), executable).getAbsolutePath();
        String classpath = System.getProperty("java.class.path") + File.pathSeparator
                + new File("target/test-classes").getAbsolutePath() + File.pathSeparator
                + new File("target/classes").getAbsolutePath();
        File processOutput = folder.newFile("jvm-lock-output");
        Process process = new ProcessBuilder(java, "-cp", classpath,
                "io.split.client.LocalLargeSegmentStorageRootLockHolder", root.toString(),
                signal.toString()).redirectErrorStream(true).redirectOutput(processOutput).start();
        try {
            Assert.assertEquals("locked", awaitLockSignal(process, signal, processOutput));
            LocalLargeSegmentStorageRoot storage = LocalLargeSegmentStorageRoot.open(root, "ext4");
            Assert.assertFalse(storage.isEnabled());
        } finally {
            process.destroy();
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(10, TimeUnit.SECONDS);
            }
        }
        LocalLargeSegmentStorageRoot after = LocalLargeSegmentStorageRoot.open(root, "ext4");
        Assert.assertTrue(after.isEnabled());
        after.close();
    }

    /** Verifies an initialized root with its own state and segments can be reopened. */
    @Test
    public void initializedRootCanBeReopened() throws Exception {
        Path root = folder.getRoot().toPath().resolve("restart");
        LocalLargeSegmentStorageRoot first = LocalLargeSegmentStorageRoot.open(root, "ext4");
        Assert.assertTrue(first.initializeAfterAuth("env-one", "test-writer", CLOCK));
        first.writeState(new LocalLargeSegmentStorageRoot.State(11, "before", Collections.emptyMap()), CLOCK);
        Files.write(root.resolve("state.json.tmp"), "partial".getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("layout.json.tmp"), "partial".getBytes(StandardCharsets.UTF_8));
        first.close();

        LocalLargeSegmentStorageRoot reopened = LocalLargeSegmentStorageRoot.open(root, "ext4");
        Assert.assertTrue(reopened.isEnabled());
        Assert.assertEquals(11, reopened.readState(CLOCK).seq);
        reopened.close();
    }

    /** Verifies an interrupted first layout commit can be recovered on the next open. */
    @Test
    public void interruptedFirstInitializationCanReopen() throws Exception {
        Path root = folder.getRoot().toPath().resolve("interrupted-first-init");
        LocalLargeSegmentStorageRoot first = LocalLargeSegmentStorageRoot.open(root, "ext4");
        first.close();
        Files.write(root.resolve("layout.json.tmp"), "partial".getBytes(StandardCharsets.UTF_8));

        LocalLargeSegmentStorageRoot reopened = LocalLargeSegmentStorageRoot.open(root, "ext4");
        Assert.assertTrue(reopened.isEnabled());
        Assert.assertTrue(reopened.initializeAfterAuth("env-one", "test-writer", CLOCK));
        JsonObject layout = Json.fromJson(new String(Files.readAllBytes(root.resolve("layout.json")),
                StandardCharsets.UTF_8), JsonObject.class);
        Assert.assertEquals("env-one", layout.get("envId").getAsString());
        reopened.close();
    }

    /** Verifies an envId mismatch wipes segments and replaces layout.json atomically. */
    @Test
    public void envIdMismatchWipesSegmentsAndRewritesLayout() throws Exception {
        Path root = folder.getRoot().toPath().resolve("layout");
        LocalLargeSegmentStorageRoot storage = LocalLargeSegmentStorageRoot.open(root, "ext4");
        Assert.assertTrue(storage.initializeAfterAuth("env-one", "test-writer", CLOCK));
        Path stale = root.resolve("segments/stale/generation");
        Files.createDirectories(stale.getParent());
        Files.write(stale, "stale".getBytes(StandardCharsets.UTF_8));
        Path temporary = root.resolve("tmp/download/content.bin");
        Files.createDirectories(temporary.getParent());
        Files.write(temporary, "partial".getBytes(StandardCharsets.UTF_8));
        byte[] originalLayout = Files.readAllBytes(root.resolve("layout.json"));
        Assert.assertTrue(storage.initializeAfterAuth("env-one", "unchanged-writer", CLOCK));
        Assert.assertArrayEquals(originalLayout, Files.readAllBytes(root.resolve("layout.json")));
        Assert.assertTrue(Files.exists(stale));
        LocalLargeSegmentStorageRoot.SegmentState oldSegment = new LocalLargeSegmentStorageRoot.SegmentState(
                10, 1, new LocalLargeSegmentStorageRoot.StoreState("sqlite", "3.55.0.0", 1),
                "verified", "updated");
        storage.writeState(new LocalLargeSegmentStorageRoot.State(22, "before",
                Collections.singletonMap("old-environment", oldSegment)), CLOCK);

        Assert.assertTrue(storage.initializeAfterAuth("env-two", "new-writer", CLOCK));
        Assert.assertFalse(Files.exists(stale));
        Assert.assertFalse(Files.exists(root.resolve("tmp")));
        LocalLargeSegmentStorageRoot.State reset = storage.readState(CLOCK);
        Assert.assertEquals(0, reset.seq);
        Assert.assertTrue(reset.segments.isEmpty());
        JsonObject layout = Json.fromJson(new String(Files.readAllBytes(root.resolve("layout.json")),
                StandardCharsets.UTF_8), JsonObject.class);
        Assert.assertEquals(1, layout.get("layoutVersion").getAsInt());
        Assert.assertEquals("env-two", layout.get("envId").getAsString());
        Assert.assertEquals("new-writer", layout.get("createdBy").getAsString());
        Assert.assertEquals("2026-12-23T00:00:00Z", layout.get("createdAt").getAsString());
        storage.close();
    }

    /** Verifies unreadable layout metadata wipes segments and is replaced after authentication. */
    @Test
    public void unreadableLayoutWipesSegmentsAndRewrites() throws Exception {
        Path root = folder.getRoot().toPath().resolve("unreadable-layout");
        LocalLargeSegmentStorageRoot storage = LocalLargeSegmentStorageRoot.open(root, "ext4");
        Files.createDirectories(root.resolve("segments/stale"));
        Files.write(root.resolve("layout.json"), "not-json".getBytes(StandardCharsets.UTF_8));

        Assert.assertTrue(storage.initializeAfterAuth("env-one", "test-writer", CLOCK));
        Assert.assertFalse(Files.exists(root.resolve("segments/stale")));
        JsonObject layout = Json.fromJson(new String(Files.readAllBytes(root.resolve("layout.json")),
                StandardCharsets.UTF_8), JsonObject.class);
        Assert.assertEquals("env-one", layout.get("envId").getAsString());
        storage.close();
    }

    /** Verifies an unknown layout version also wipes segments. */
    @Test
    public void unknownLayoutVersionWipesSegments() throws Exception {
        Path root = folder.getRoot().toPath().resolve("version");
        LocalLargeSegmentStorageRoot storage = LocalLargeSegmentStorageRoot.open(root, "ext4");
        Files.createDirectories(root.resolve("segments/stale"));
        Files.write(root.resolve("layout.json"),
                "{\"layoutVersion\":2,\"envId\":\"env-one\"}".getBytes(StandardCharsets.UTF_8));
        Assert.assertTrue(storage.initializeAfterAuth("env-one", "test-writer", CLOCK));
        Assert.assertFalse(Files.exists(root.resolve("segments/stale")));
        JsonObject layout = Json.fromJson(new String(Files.readAllBytes(root.resolve("layout.json")),
                StandardCharsets.UTF_8), JsonObject.class);
        Assert.assertEquals(1, layout.get("layoutVersion").getAsInt());
        storage.close();
    }

    /** Verifies unreadable state.json wipes segments and starts from an empty state. */
    @Test
    public void unreadableStateWipesSegments() throws Exception {
        Path root = folder.getRoot().toPath().resolve("state");
        LocalLargeSegmentStorageRoot storage = LocalLargeSegmentStorageRoot.open(root, "ext4");
        Files.createDirectories(root.resolve("segments/stale"));
        Files.write(root.resolve("state.json"), "not-json".getBytes(StandardCharsets.UTF_8));

        LocalLargeSegmentStorageRoot.State state = storage.readState(CLOCK);
        Assert.assertEquals(0, state.seq);
        Assert.assertTrue(state.segments.isEmpty());
        Assert.assertFalse(Files.exists(root.resolve("segments/stale")));
        Assert.assertTrue(Files.exists(root.resolve("LOCK")));
        storage.close();
    }

    /** Verifies a crash after the temporary write leaves the previous state file intact. */
    @Test
    public void crashBetweenWriteStepsPreservesPreviousState() throws Exception {
        Path root = folder.getRoot().toPath().resolve("crash");
        LocalLargeSegmentStorageRoot storage = LocalLargeSegmentStorageRoot.open(root, "ext4");
        storage.writeState(new LocalLargeSegmentStorageRoot.State(7, "before", Collections.emptyMap()), CLOCK);
        byte[] previous = Files.readAllBytes(root.resolve("state.json"));
        Files.write(root.resolve("state.json.tmp"), "partial".getBytes(StandardCharsets.UTF_8));

        LocalLargeSegmentStorageRoot.State state = storage.readState(CLOCK);
        Assert.assertEquals(7, state.seq);
        Assert.assertArrayEquals(previous, Files.readAllBytes(root.resolve("state.json")));
        storage.close();
    }

    /** Verifies an oversize state is rejected before replacing the previous commit. */
    @Test
    public void oversizeStateIsRejected() throws Exception {
        Path root = folder.getRoot().toPath().resolve("state-cap");
        LocalLargeSegmentStorageRoot storage = LocalLargeSegmentStorageRoot.open(root, "ext4");
        LocalLargeSegmentStorageRoot.SegmentState segment = new LocalLargeSegmentStorageRoot.SegmentState(
                1, 1, new LocalLargeSegmentStorageRoot.StoreState("sqlite", "3.55.0.0", 1),
                "verified", "updated");
        Map<String, LocalLargeSegmentStorageRoot.SegmentState> segments = new HashMap<>();
        for (int i = 0; i <= 10000; i++) {
            segments.put("segment-" + i, segment);
        }
        try {
            storage.writeState(new LocalLargeSegmentStorageRoot.State(1, "before", segments), CLOCK);
            Assert.fail("Expected the state segment cap to reject the commit");
        } catch (IOException expected) {
            Assert.assertTrue(expected.getMessage().contains("segment limit"));
        }
        Assert.assertFalse(Files.exists(root.resolve("state.json")));
        storage.close();
    }

    /** Verifies state structure, directory sanitization, and generation naming. */
    @Test
    public void stateAndNamesFollowLayoutContract() throws Exception {
        Path root = folder.getRoot().toPath().resolve("names");
        LocalLargeSegmentStorageRoot storage = LocalLargeSegmentStorageRoot.open(root, "ext4");
        LocalLargeSegmentStorageRoot.StoreState store = new LocalLargeSegmentStorageRoot.StoreState("sqlite", "3.55.0.0", 2);
        LocalLargeSegmentStorageRoot.SegmentState segment = new LocalLargeSegmentStorageRoot.SegmentState(
                42, 100, store, "verified", "updated");
        storage.writeState(new LocalLargeSegmentStorageRoot.State(9, "before",
                Collections.singletonMap("segment", segment)), CLOCK);
        LocalLargeSegmentStorageRoot.State state = storage.readState(CLOCK);
        Assert.assertEquals(9, state.seq);
        Assert.assertEquals(42, state.segments.get("segment").cn);
        Assert.assertEquals(100, state.segments.get("segment").keys);
        Assert.assertEquals("sqlite", state.segments.get("segment").store.engine);
        Assert.assertEquals("3.55.0.0", state.segments.get("segment").store.engineVersion);
        Assert.assertEquals(2, state.segments.get("segment").store.build);

        String longName = "a b" + new String(new char[70]).replace('\0', 'x');
        String directory = LocalLargeSegmentStorageRoot.segmentDirectoryName(longName);
        Assert.assertTrue(directory.startsWith("a_b"));
        Assert.assertEquals(12, directory.substring(directory.lastIndexOf('-') + 1).length());
        Assert.assertTrue(directory.length() <= 77);
        Assert.assertEquals("42-2", LocalLargeSegmentStorageRoot.generationDirectoryName(42, 2));
        storage.close();
    }

    /** Verifies a missing environment identity does not write a layout. */
    @Test
    public void missingEnvIdDoesNotWriteLayout() throws IOException {
        Path root = folder.getRoot().toPath().resolve("jwt");
        LocalLargeSegmentStorageRoot storage = LocalLargeSegmentStorageRoot.open(root, "ext4");
        Assert.assertFalse(storage.initializeAfterAuth(null, "test-writer", CLOCK));
        Assert.assertFalse(Files.exists(root.resolve("layout.json")));
        Assert.assertTrue(Files.exists(root.resolve("LOCK")));
        storage.close();
    }

    private static String awaitLockSignal(Process process, Path signal, File processOutput)
            throws IOException, InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            if (Files.exists(signal)) {
                String content = new String(Files.readAllBytes(signal), StandardCharsets.UTF_8).trim();
                if (!content.isEmpty()) {
                    return content;
                }
            }
            if (!process.isAlive()) {
                throw new AssertionError("External JVM exited before acquiring the lock: "
                        + new String(Files.readAllBytes(processOutput.toPath()), StandardCharsets.UTF_8));
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Timed out waiting for the external JVM lock signal");
    }

}

/** Holds a storage-root lock for the external-JVM regression. */
final class LocalLargeSegmentStorageRootLockHolder {
    private LocalLargeSegmentStorageRootLockHolder() { }

    /** Holds the requested root open long enough for the parent test to verify cross-JVM exclusion. */
    public static void main(String[] args) throws IOException {
        LocalLargeSegmentStorageRoot storage = LocalLargeSegmentStorageRoot.open(Paths.get(args[0]), "ext4");
        if (!storage.isEnabled()) {
            throw new IllegalStateException("Unable to acquire lock");
        }
        Files.write(Paths.get(args[1]), "locked".getBytes(StandardCharsets.UTF_8));
        try {
            Thread.sleep(5000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            storage.close();
        }
    }
}
