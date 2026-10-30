package maven4migrate.rules;

import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RulePlan;
import maven4migrate.project.PomFile;
import maven4migrate.project.Poms;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.settings.Settings;
import maven4migrate.xml.XmlElement;

/**
 * Reports repositories that use the Maven 1 {@code legacy} layout.
 *
 * <p>Why: the legacy layout has not been supported since Maven 3 and the repository is unusable; removing or
 * replacing it needs knowledge about the repository (S11h). Report only.
 */
public final class LegacyLayoutCheck implements Rule {

    private static final RuleInfo INFO = RuleInfo.optional(
            "check-legacy-layout",
            "Report repositories with the Maven 1 'legacy' layout",
            "The legacy layout is not supported (since Maven 3)",
            "S11h");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        for (PomFile pom : project.poms()) {
            for (XmlElement repository : Poms.repositories(pom.root())) {
                if (repository.childText("layout").map("legacy"::equals).orElse(false)) {
                    plan.warning(
                            pom.display(),
                            "repository " + repository.childText("id").orElse("null")
                                    + " uses the Maven 1 'legacy' layout, which is not supported");
                }
            }
        }
        return plan.build();
    }
}
