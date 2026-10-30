package maven4migrate.rules;

import java.util.Optional;
import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RulePlan;
import maven4migrate.project.PomFile;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.settings.Settings;
import maven4migrate.xml.XmlEditor;
import maven4migrate.xml.XmlElement;

/**
 * Removes the project's own {@code <groupId>}/{@code <version>} when they equal the values in {@code <parent>}.
 *
 * <p>Why: they are inherited from the parent anyway (valid in every model version); mvnup's "limited inference"
 * does the same (S6, S11a). Runs before parent inference, which looks at the parent's values. Optional
 * ({@code --no-inherited-coordinates}).
 */
public final class InheritedCoordinatesRule implements Rule {

    private static final RuleInfo INFO = RuleInfo.optional(
                    "inherited-coordinates",
                    "Remove project groupId/version that equal the parent's",
                    "They are inherited from the parent anyway",
                    "S6, S11a (InferenceStrategy)")
            .withOptOutFlag("--no-inherited-coordinates");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        for (PomFile pom : project.poms()) {
            Optional<XmlElement> parent = pom.root().child("parent");
            if (parent.isEmpty()) {
                continue;
            }
            XmlEditor editor = new XmlEditor(pom.document());
            for (String name : new String[] {"groupId", "version"}) {
                removeIfInherited(pom, parent.get(), name, editor, plan);
            }
            if (!editor.isEmpty()) {
                plan.pomText(pom, editor.apply());
            }
        }
        return plan.build();
    }

    private static void removeIfInherited(
            PomFile pom, XmlElement parent, String name, XmlEditor editor, RulePlan.Builder plan) {
        Optional<XmlElement> own = pom.root().child(name);
        Optional<String> inherited = parent.childText(name);
        if (own.isPresent() && inherited.isPresent() && own.get().text().equals(inherited.get())) {
            editor.remove(own.get());
            plan.change(
                    pom.display(),
                    "removed <" + name + ">" + own.get().text() + "</" + name + "> (same as the parent's, inherited)");
        }
    }
}
