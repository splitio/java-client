package io.split.engine.evaluator;

public class Labels {
    public static final String NOT_IN_SPLIT = "not in split";
    public static final String DEFAULT_RULE = "default rule";
    public static final String KILLED = "killed";
    public static final String DEFINITION_NOT_FOUND = "definition not found";
    public static final String EXCEPTION = "exception";
    public static final String UNSUPPORTED_MATCHER = "targeting rule type unsupported by sdk";
    public static final String PREREQUISITES_NOT_MET = "prerequisites not met";
    public static final String NOT_READY = "not ready";
    public static final String LS_NOT_READY = "ls_not_ready";
    public static final String LS_ENGINE_MISSING = "ls_engine_missing";
    public static final String LS_CAPACITY_EXCEEDED = "ls_capacity_exceeded";
    /** Treatment label returned when large-segment data is corrupt. */
    public static final String LS_CORRUPT = "ls_corrupt";
}