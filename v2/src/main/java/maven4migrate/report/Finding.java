package maven4migrate.report;

/**
 * Something a rule detected but did not (or could not) change.
 *
 * @param file project-relative path with {@code /} separators, or {@code .} for the project as a whole
 * @param rule id of the rule (or {@code discovery} for problems found while reading the project)
 * @param severity how urgent it is
 * @param message what was found and what to do about it
 */
public record Finding(String file, String rule, Severity severity, String message) {}
