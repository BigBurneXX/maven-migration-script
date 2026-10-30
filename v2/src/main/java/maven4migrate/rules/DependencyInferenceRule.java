package maven4migrate.rules;

import java.util.Optional;
import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RulePlan;
import maven4migrate.project.PomFile;
import maven4migrate.project.PomIndex;
import maven4migrate.project.PomInfo;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.settings.Settings;
import maven4migrate.xml.XmlEditor;
import maven4migrate.xml.XmlElement;

/**
 * Removes {@code <version>} from dependencies on reactor subprojects when it equals that subproject's version.
 *
 * <p>Why: Maven 4 infers the version of a dependency on a project of the same reactor (S4, S5, S11b
 * {@code inferDependencyVersion}).
 *
 * <p>Deliberately narrower than mvnup: only top-level {@code <dependencies>} (Maven does not infer in profiles or
 * plugin dependencies, S11b), only when the declared version resolves to the subproject's version (a dependency on
 * an older released version is intentional), never in {@code dependencyManagement} (that is the published API of a
 * parent/BOM). Optional ({@code --no-dependency-inference}).
 */
public final class DependencyInferenceRule implements Rule {

    private static final RuleInfo INFO = RuleInfo.optional(
                    "dependency-inference",
                    "Remove versions of dependencies on reactor subprojects",
                    "Maven 4 infers the version of a dependency on a reactor project",
                    "S4, S5, S11b (DefaultModelBuilder#inferDependencyVersion)")
            .withOptOutFlag("--no-dependency-inference");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        PomIndex index = project.index();
        for (PomFile pom : project.poms()) {
            Optional<XmlElement> dependencies = pom.root().child("dependencies");
            if (dependencies.isEmpty()) {
                continue;
            }
            XmlEditor editor = new XmlEditor(pom.document());
            for (XmlElement dependency : dependencies.get().children("dependency")) {
                removeInferableVersion(index, pom, dependency, editor, plan);
            }
            if (!editor.isEmpty()) {
                plan.pomText(pom, editor.apply());
            }
        }
        return plan.build();
    }

    private static void removeInferableVersion(
            PomIndex index, PomFile pom, XmlElement dependency, XmlEditor editor, RulePlan.Builder plan) {
        Optional<XmlElement> version = dependency.child("version");
        if (version.isEmpty()) {
            return;
        }
        String groupId =
                dependency.childText("groupId").map(g -> index.resolve(pom, g)).orElse("null");
        String artifactId = dependency
                .childText("artifactId")
                .map(a -> index.resolve(pom, a))
                .orElse("null");
        Optional<PomInfo> subproject = index.reactorProject(groupId, artifactId)
                .filter(info -> !info.pom().path().equals(pom.path()));
        if (subproject.isEmpty() || subproject.get().version() == null) {
            return;
        }
        String declared = index.resolve(pom, version.get().text());
        String actual = index.resolve(subproject.get().pom(), subproject.get().version());
        if (!declared.equals(actual)) {
            return;
        }
        editor.remove(version.get());
        plan.change(
                pom.display(),
                "removed <version>" + version.get().text() + "</version> of reactor dependency " + groupId + ":"
                        + artifactId + " (inferred by Maven 4)");
    }
}
