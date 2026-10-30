package maven4migrate.engine;

/** Whether a rule can be switched off. */
public enum RuleKind {
    /** Needed for Maven 4 (or replaces something deprecated for removal); cannot be disabled. */
    REQUIRED,
    /** A modernization that is a judgment call, or a report-only check; enabled by default, can be disabled. */
    OPTIONAL
}
