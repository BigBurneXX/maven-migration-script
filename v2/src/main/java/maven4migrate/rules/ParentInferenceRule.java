package maven4migrate.rules;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RulePlan;
import maven4migrate.project.PomFile;
import maven4migrate.project.PomIndex;
import maven4migrate.project.PomInfo;
import maven4migrate.project.Poms;
import maven4migrate.project.ProjectPaths;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.settings.Settings;
import maven4migrate.xml.XmlEditor;
import maven4migrate.xml.XmlElement;
import maven4migrate.xml.XmlText;

/**
 * Reduces {@code <parent>} to {@code <parent/>} (or to just a {@code <relativePath>}) when the parent is a POM of
 * this project at the relativePath.
 *
 * <p>Why: with model 4.1.0 Maven infers groupId, artifactId and version of a parent found at relativePath (default
 * {@code ..}), also for CI-friendly {@code ${revision}} versions (S4, S5, S11b); and 4.1.0 warns when a non-empty
 * relativePath is combined with groupId/artifactId (S11c). The consumer POM contains the full parent (S11i).
 *
 * <p>Only applied when the declared coordinates (and version, literally or resolved) match the POM at relativePath;
 * an explicit {@code <relativePath/>} (repository parent) is left alone. A default relativePath is dropped.
 * Optional ({@code --no-parent-inference}).
 */
public final class ParentInferenceRule implements Rule {

    private static final RuleInfo INFO = RuleInfo.optional(
                    "parent-inference",
                    "Reduce <parent> of in-project parents to <parent/> or a relativePath",
                    "Model 4.1.0 infers parent groupId, artifactId and version from relativePath; 4.1.0 warns when"
                            + " relativePath and coordinates are both given",
                    "S4, S5, S11b (DefaultModelBuilder parent inference), S11c")
            .withOptOutFlag("--no-parent-inference");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        for (PomFile pom : project.poms()) {
            pom.root().child("parent").ifPresent(parent -> reduce(project, pom, parent, plan));
        }
        return plan.build();
    }

    private static void reduce(ProjectSnapshot project, PomFile pom, XmlElement parent, RulePlan.Builder plan) {
        Optional<XmlElement> relativePathElement = parent.child("relativePath");
        Optional<String> relativePath = relativePathElement.map(XmlElement::text);
        if (relativePath.isPresent() && relativePath.get().isEmpty()) {
            return;
        }
        Optional<Path> parentPath =
                ProjectPaths.resolvePom(project.files(), pom.directory(), relativePath.orElse(".."));
        Optional<PomFile> parentPom =
                parentPath.flatMap(project::pom).filter(p -> !p.path().equals(pom.path()));
        if (parentPom.isEmpty() || !declaredCoordinatesMatch(project.index(), pom, parent, parentPom.get())) {
            return;
        }
        List<XmlElement> removable = new ArrayList<>();
        for (String name : new String[] {"groupId", "artifactId", "version"}) {
            parent.child(name).ifPresent(removable::add);
        }
        boolean dropRelativePath = relativePath.map(Poms::isDefaultRelativePath).orElse(false);
        if (dropRelativePath) {
            removable.add(relativePathElement.get());
        }
        if (removable.isEmpty()) {
            return;
        }
        XmlEditor editor = new XmlEditor(pom.document());
        String result;
        if (onlyRemovableContent(parent, removable)) {
            editor.replaceElement(parent, "<parent/>");
            result = "<parent/>";
        } else {
            removable.forEach(editor::remove);
            result = relativePath.isPresent() && !dropRelativePath
                    ? "<parent><relativePath>" + relativePath.get() + "</relativePath></parent>"
                    : "<parent> without coordinates";
        }
        PomInfo parentInfo = project.index().info(parentPom.get());
        plan.pomText(pom, editor.apply());
        plan.change(
                pom.display(),
                "reduced <parent> " + parentInfo.coordinates() + " to " + result + " (inferred from "
                        + parentPom.get().display() + ")");
    }

    private static boolean declaredCoordinatesMatch(PomIndex index, PomFile pom, XmlElement parent, PomFile parentPom) {
        PomInfo parentInfo = index.info(parentPom);
        Optional<String> groupId = parent.childText("groupId");
        Optional<String> artifactId = parent.childText("artifactId");
        Optional<String> version = parent.childText("version");
        return artifactId.map(a -> a.equals(parentInfo.artifactId())).orElse(true)
                && groupId.map(g -> g.equals(parentInfo.groupId())).orElse(true)
                && version.map(v -> v.equals(parentInfo.version())
                                || Objects.equals(
                                        index.resolve(pom, v),
                                        parentInfo.version() == null
                                                ? null
                                                : index.resolve(parentPom, parentInfo.version())))
                        .orElse(true);
    }

    private static boolean onlyRemovableContent(XmlElement parent, List<XmlElement> removable) {
        return parent.children().stream()
                .allMatch(node -> (node instanceof XmlElement e && removable.contains(e))
                        || (node instanceof XmlText t && t.isBlank()));
    }
}
