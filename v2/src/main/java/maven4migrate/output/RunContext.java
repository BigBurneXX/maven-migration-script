package maven4migrate.output;

import java.util.List;
import maven4migrate.engine.RuleInfo;
import maven4migrate.settings.Settings;

/**
 * What a report formatter needs to know about the run besides the report itself.
 *
 * @param toolVersion version of the migration tool
 * @param projectDisplay absolute project directory
 * @param settings the user's settings
 * @param rules metadata of all rules, in execution order
 * @param modelVersion the target POM model version
 */
public record RunContext(
        String toolVersion, String projectDisplay, Settings settings, List<RuleInfo> rules, String modelVersion) {

    /** Copies the rule list. */
    public RunContext {
        rules = List.copyOf(rules);
    }
}
