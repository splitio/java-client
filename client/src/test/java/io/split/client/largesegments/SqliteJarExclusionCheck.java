package io.split.client.largesegments;

import java.util.Enumeration;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/** Rejects SQLite classes in shaded SDK jars. */
public final class SqliteJarExclusionCheck {
    private SqliteJarExclusionCheck() { }

    /** Throws {@link IllegalStateException} when a supplied jar contains an {@code org/sqlite} entry. */
    public static void main(String[] jarPaths) throws Exception {
        for (String jarPath : jarPaths) {
            try (JarFile jar = new JarFile(jarPath)) {
                Enumeration<JarEntry> entries = jar.entries();
                while (entries.hasMoreElements()) {
                    String name = entries.nextElement().getName();
                    if (name.startsWith("org/sqlite/")) {
                        throw new IllegalStateException("SQLite classes are forbidden in shaded jars: "
                                + jarPath + " contains " + name);
                    }
                }
            }
        }
    }
}
