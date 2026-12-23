package io.split.client;

import io.split.engine.evaluator.Labels;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicBoolean;

/** Detects whether the optional SQLite JDBC driver can be loaded. */
final class SqliteEngineAvailability {
    private static final Logger LOG = LoggerFactory.getLogger(SqliteEngineAvailability.class);
    private static final AtomicBoolean LOAD_FAILURE_WARNED = new AtomicBoolean();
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
        } catch (ClassNotFoundException e) {
            return Labels.LS_ENGINE_MISSING;
        } catch (LinkageError | SecurityException e) {
            if (LOAD_FAILURE_WARNED.compareAndSet(false, true)) {
                LOG.warn("SQLite JDBC driver could not be loaded or linked ({}); using {}",
                        e.getClass().getSimpleName(), Labels.LS_ENGINE_MISSING);
            }
            return Labels.LS_ENGINE_MISSING;
        }
    }
}
