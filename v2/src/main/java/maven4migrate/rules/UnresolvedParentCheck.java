package maven4migrate.rules;

import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RulePlan;
import maven4migrate.project.PomFile;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.settings.Settings;

/**
 * Reports a {@code <parent>} without artifactId (an inferred parent) whose relativePath does not lead to a project
 * POM.
 *
 * <p>Why: Maven can only infer parent coordinates from a POM at relativePath (S11b); such a POM fails to build.
 * Typically seen when a migrated subproject was moved. Report only.
 */
public final class UnresolvedParentCheck implements Rule {

    private static final RuleInfo INFO = RuleInfo.optional(
            "check-unresolved-parent",
            "Report <parent> elements without coordinates that do not resolve to a project POM",
            "Maven can only infer the parent from a POM at relativePath",
            "S11b");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        for (PomFile pom : project.poms()) {
            boolean inferred = pom.root()
                    .child("parent")
                    .map(p -> p.child("artifactId").isEmpty())
                    .orElse(false);
            if (inferred && project.index().info(pom).parent() == null) {
                plan.warning(
                        pom.display(),
                        "<parent> has no coordinates but its relativePath does not lead to a"
                                + " project POM; Maven cannot infer the parent");
            }
        }
        return plan.build();
    }
}
