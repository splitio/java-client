package io.split.client.largesegments;

import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

/** Tests the shaded-jar SQLite exclusion check. */
public class SqliteJarExclusionCheckTest {
    /** Verifies jars without SQLite entries pass and bundled SQLite entries fail the check. */
    @Test
    public void bundledSqliteClassFailsCheck() throws Exception {
        File valid = File.createTempFile("sqlite-check-valid", ".jar");
        File invalid = File.createTempFile("sqlite-check-invalid", ".jar");
        try {
            writeJar(valid, "io/split/client/Client.class");
            writeJar(invalid, "org/sqlite/JDBC.class");

            SqliteJarExclusionCheck.main(new String[] {valid.getAbsolutePath()});
            try {
                SqliteJarExclusionCheck.main(new String[] {invalid.getAbsolutePath()});
                Assert.fail("Expected the bundled SQLite class to fail the check");
            } catch (IllegalStateException expected) {
                Assert.assertTrue(expected.getMessage().contains("org/sqlite/JDBC.class"));
            }
        } finally {
            Files.deleteIfExists(valid.toPath());
            Files.deleteIfExists(invalid.toPath());
        }
    }

    private static void writeJar(File file, String entryName) throws Exception {
        try (JarOutputStream output = new JarOutputStream(new FileOutputStream(file))) {
            output.putNextEntry(new JarEntry(entryName));
            output.closeEntry();
        }
    }
}
