package io.split.storages;

import java.util.Collections;
import java.util.Set;

public interface SplitCacheCommons {
    long getChangeNumber();
    Set<String> getSegments();

    /**
     * @return names of the large segments referenced by the cached definitions. Empty by default,
     * so existing implementations (including pluggable adapters) keep working.
     */
    default Set<String> getLargeSegments() {
        return Collections.emptySet();
    }
}
