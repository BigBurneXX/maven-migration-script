package maven4migrate.rules;

import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RulePlan;
import maven4migrate.project.PomFile;
import maven4migrate.project.PomIndex;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.settings.Settings;
import maven4migrate.xml.XmlEditor;
import maven4migrate.xml.XmlElement;

/**
 * Replaces dashes in literal {@code Automatic-Module-Name} manifest entries by dots.
 *
 * <p>Why: the archiver used by upgraded packaging plugins rejects invalid Java module names, and dashes are the usual
 * mistake (copied from the artifactId); mvnup ModuleNameFixStrategy, apache/maven#12984 (S11a). Entries built from
 * expressions are only reported when they resolve to a name with dashes.
 */
public final class AutomaticModuleNameRule implements Rule {

    private static final RuleInfo INFO = RuleInfo.required(
            "automatic-module-name",
            "Fix Automatic-Module-Name manifest entries that contain dashes",
            "Upgraded archivers reject invalid Java module names",
            "S11a (ModuleNameFixStrategy, apache/maven#12984)");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        PomIndex index = project.index();
        for (PomFile pom : project.poms()) {
            XmlEditor editor = new XmlEditor(pom.document());
            pom.root()
                    .descendantsAndSelf()
                    .filter(e -> e.name().equals("Automatic-Module-Name"))
                    .forEach(entry -> fix(index, pom, entry, editor, plan));
            if (!editor.isEmpty()) {
                plan.pomText(pom, editor.apply());
            }
        }
        return plan.build();
    }

    private static void fix(PomIndex index, PomFile pom, XmlElement entry, XmlEditor editor, RulePlan.Builder plan) {
        String value = entry.text();
        if (value.contains("${")) {
            String resolved = index.resolve(pom, value);
            if (resolved.contains("-") && !resolved.contains("${")) {
                plan.warning(
                        pom.display(),
                        "Automatic-Module-Name " + value + " resolves to " + resolved
                                + ", which is not a valid Java module name");
            }
        } else if (value.contains("-")) {
            String fixed = value.replace('-', '.');
            editor.setTrimmedText(entry, fixed);
            plan.change(pom.display(), "Automatic-Module-Name " + value + " -> " + fixed);
        }
    }
}
