package maven4migrate.engine;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.report.Finding;
import maven4migrate.report.Report;
import maven4migrate.settings.Settings;

/**
 * Runs rules in order and threads the project snapshot through them.
 *
 * <p>For every enabled rule: call {@link RuleStep#detect}, apply the returned plan to the snapshot (new POM texts are
 * re-parsed, so the next rule sees the result), append its changes and findings to the report, and repeat with the
 * plan's follow-up step if there is one. The engine knows nothing about individual rules.
 */
public final class Engine {

    /**
     * The outcome of a run.
     *
     * @param project the final snapshot (compare with the initial one to find the files to write)
     * @param report all changes and findings
     */
    public record Result(ProjectSnapshot project, Report report) {}

    private Engine() {}

    /**
     * Runs all enabled rules.
     *
     * @param initial the project as read from disk
     * @param discoveryFindings findings produced while reading the project; they come first in the report
     * @param settings the user's settings
     * @param rules the rules in execution order (normally {@link RuleRegistry#RULES})
     */
    public static Result run(
            ProjectSnapshot initial, List<Finding> discoveryFindings, Settings settings, List<Rule> rules) {
        ProjectSnapshot project = initial;
        Report report = Report.empty().plus(List.of(), discoveryFindings);
        for (Rule rule : rules) {
            if (!rule.info().isEnabled(settings)) {
                continue;
            }
            Optional<RuleStep> step = Optional.of(rule);
            while (step.isPresent()) {
                RulePlan plan = step.get().detect(project, settings);
                project = apply(project, plan);
                report = report.plus(plan.changes(), plan.findings());
                step = plan.nextStep();
            }
        }
        return new Result(project, report);
    }

    /** Applies a plan to a snapshot: replaces POM texts (re-parsing them) and text file contents. */
    public static ProjectSnapshot apply(ProjectSnapshot project, RulePlan plan) {
        ProjectSnapshot result = project;
        for (Map.Entry<Path, String> pom : plan.pomTexts().entrySet()) {
            result = result.withPomText(pom.getKey(), pom.getValue(), plan.ruleId());
        }
        for (Map.Entry<Path, Optional<String>> file : plan.textFiles().entrySet()) {
            result = result.withTextFile(file.getKey(), file.getValue());
        }
        return result;
    }
}
