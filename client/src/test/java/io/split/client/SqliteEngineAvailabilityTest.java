package io.split.client;

import io.split.engine.evaluator.Labels;
import org.junit.Assert;
import org.junit.Test;

/** Tests SQLite engine detection in present, absent, and linkage-failure classloaders. */
public class SqliteEngineAvailabilityTest {
    /** Verifies a present JDBC driver produces no unavailable label. */
    @Test
    public void presentDriverHasNoUnavailableLabel() {
        Assert.assertNull(SqliteEngineAvailability.unavailableLabel());
    }

    /** Verifies an absent JDBC driver maps to ls_engine_missing. */
    @Test
    public void absentDriverMapsToEngineMissing() {
        ClassLoader empty = new java.net.URLClassLoader(new java.net.URL[0], null);
        Assert.assertEquals(Labels.LS_ENGINE_MISSING, SqliteEngineAvailability.unavailableLabel(empty));
    }

    /** Verifies linkage failures are contained and mapped to ls_engine_missing. */
    @Test
    public void linkageFailureMapsToEngineMissing() {
        ClassLoader failing = new ClassLoader(null) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                throw new NoClassDefFoundError(name);
            }
        };
        Assert.assertEquals(Labels.LS_ENGINE_MISSING, SqliteEngineAvailability.unavailableLabel(failing));
    }

    /** Verifies class-loader security restrictions degrade to ls_engine_missing. */
    @Test
    public void securityFailureMapsToEngineMissing() {
        ClassLoader restricted = new ClassLoader(null) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                throw new SecurityException("blocked");
            }
        };
        Assert.assertEquals(Labels.LS_ENGINE_MISSING, SqliteEngineAvailability.unavailableLabel(restricted));
    }
}
