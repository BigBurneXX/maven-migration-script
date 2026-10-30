package maven4migrate.settings;

/** Format of the change log printed to standard output. */
public enum OutputFormat {
    /** Human readable text with a summary. */
    TEXT,
    /** Stable, machine readable JSON (schema documented in docs/ARCHITECTURE.md). */
    JSON
}
