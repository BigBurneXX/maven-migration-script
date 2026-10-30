package maven4migrate.cli;

import maven4migrate.settings.Settings;

/** What the user asked for on the command line. */
public sealed interface Command {

    /** Print the usage text. */
    record Help() implements Command {}

    /** Print all rules. */
    record ListRules() implements Command {}

    /**
     * Migrate a project.
     *
     * @param settings the parsed settings
     */
    record Migrate(Settings settings) implements Command {}
}
