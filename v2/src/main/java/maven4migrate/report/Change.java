package maven4migrate.report;

/**
 * One modification made (or, in a dry run, planned) by a rule.
 *
 * @param file project-relative path with {@code /} separators, e.g. {@code core/pom.xml}
 * @param rule id of the rule that made the change
 * @param message what changed and, briefly, why
 */
public record Change(String file, String rule, String message) {}
