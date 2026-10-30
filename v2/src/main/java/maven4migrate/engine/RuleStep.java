package maven4migrate.engine;

import maven4migrate.project.ProjectSnapshot;
import maven4migrate.settings.Settings;

/**
 * One detection pass of a rule: inspects a snapshot and describes what to change.
 *
 * <p>Implementations must be pure: no file access except through {@link ProjectSnapshot}, no global state, no
 * side effects. All changes are expressed in the returned {@link RulePlan}; the engine applies them.
 */
@FunctionalInterface
public interface RuleStep {

    /** Detects what to change in the snapshot and returns the plan (possibly empty). */
    RulePlan detect(ProjectSnapshot project, Settings settings);
}
