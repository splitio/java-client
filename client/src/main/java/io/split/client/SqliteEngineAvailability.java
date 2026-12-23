package io.split.client;

import io.split.engine.evaluator.Labels;

/** Detects whether the optional SQLite JDBC driver can be loaded. */
final class SqliteEngineAvailability {
    private static final String JDBC_DRIVER = "org.sqlite.JDBC";

    private SqliteEngineAvailability() { }

    /** Returns ls_engine_missing when the optional driver is absent or unloadable, otherwise null. */
    static String unavailableLabel() {
        return unavailableLabel(SqliteEngineAvailability.class.getClassLoader());
    }

    static String unavailableLabel(ClassLoader classLoader) {
        try {
            Class.forName(JDBC_DRIVER, false, classLoader);
            return null;
        } catch (ClassNotFoundException | LinkageError | SecurityException e) {
            return Labels.LS_ENGINE_MISSING;
        }
    }
}
