package maven4migrate.rules;

import java.util.List;
import java.util.Optional;
import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RulePlan;
import maven4migrate.project.PomFile;
import maven4migrate.project.Poms;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.settings.Settings;
import maven4migrate.xml.XmlEditor;
import maven4migrate.xml.XmlElement;

/**
 * Renames {@code <modules>/<module>} to {@code <subprojects>/<subproject>} in the project and all profiles.
 *
 * <p>Why: {@code <modules>} is deprecated in model 4.1.0 (S4, S5, S11c). Safe: the consumer POM drops both lists
 * (S11i). Optional ({@code --no-subprojects}) because it is a pure terminology change.
 *
 * <p>Edge case: a base that already has both lists is reported (Maven 4 rejects that) and left alone.
 */
public final class SubprojectsRule implements Rule {

    /** The id, also referenced by {@link SubprojectDiscoveryRule}. */
    public static final String ID = "subprojects";

    private static final RuleInfo INFO = RuleInfo.optional(
                    ID,
                    "Convert <modules> to <subprojects>",
                    "<modules> is deprecated in model 4.1.0 in favour of <subprojects>",
                    "S4, S5, S11c, S11a (ModelUpgradeStrategy)")
            .withOptOutFlag("--no-subprojects");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        for (PomFile pom : project.poms()) {
            XmlEditor editor = new XmlEditor(pom.document());
            for (XmlElement base : Poms.bases(pom.root())) {
                convert(pom, base, editor, plan);
            }
            if (!editor.isEmpty()) {
                plan.pomText(pom, editor.apply());
            }
        }
        return plan.build();
    }

    private static void convert(PomFile pom, XmlElement base, XmlEditor editor, RulePlan.Builder plan) {
        Optional<XmlElement> modules = base.child("modules");
        if (modules.isEmpty()) {
            return;
        }
        if (base.child("subprojects").isPresent()) {
            plan.warning(
                    pom.display(),
                    base.pathString()
                            + " has both <modules> and <subprojects>; merge them into <subprojects> manually");
            return;
        }
        editor.rename(modules.get(), "subprojects");
        List<XmlElement> entries = modules.get().children("module");
        entries.forEach(entry -> editor.rename(entry, "subproject"));
        plan.change(
                pom.display(),
                "converted " + modules.get().pathString() + " to <subprojects> (" + entries.size()
                        + (entries.size() == 1 ? " entry)" : " entries)"));
    }
}
