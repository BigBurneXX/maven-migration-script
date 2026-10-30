package maven4migrate.report;

import java.util.Locale;

/** How urgent a {@link Finding} is. */
public enum Severity {
    /** A problem that was detected but not fixed; it needs manual attention. */
    WARNING,
    /** A note about a behaviour change or something worth checking; no action strictly required. */
    INFO;

    /** The lower-case name used in the JSON output ({@code "warning"} / {@code "info"}). */
    public String jsonName() {
        return name().toLowerCase(Locale.ROOT);
    }
}
