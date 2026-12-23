package io.split.client.largesegments;

import io.split.engine.evaluator.Labels;

final class SqliteEngineAvailability {
    private static final String JDBC_DRIVER = "org.sqlite.JDBC";

    private SqliteEngineAvailability() { }

    static String unavailableLabel() {
        return unavailableLabel(SqliteEngineAvailability.class.getClassLoader());
    }

    static String unavailableLabel(ClassLoader classLoader) {
        try {
            Class.forName(JDBC_DRIVER, false, classLoader);
            return null;
        } catch (ClassNotFoundException | LinkageError e) {
            return Labels.LS_ENGINE_MISSING;
        }
    }
}
