package maven4migrate.rules;

import java.nio.file.Path;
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
import maven4migrate.util.Nullable;
import maven4migrate.xml.XmlEditor;
import maven4migrate.xml.XmlElement;

/**
 * Fixes {@code <relativePath>} values that do not lead to the declared parent.
 *
 * <p>Why: in Maven 4 an explicit relativePath that points at no POM or at a POM with other coordinates is a fatal
 * error (Maven 3 only warned); when relativePath is omitted and {@code ../pom.xml} is some other POM, Maven 4 warns
 * and suggests {@code <relativePath/>} (S11b {@code mismatchRelativePathAndGA}, {@code wrongParentRelativePath}).
 *
 * <p>Fix: if the declared parent is a POM of this project, point relativePath at it (or drop it if that is the
 * default {@code ../pom.xml}); otherwise the parent comes from a repository and relativePath becomes empty.
 * A parent without artifactId that cannot be resolved is reported.
 */
public final class ParentRelativePathRule implements Rule {

    private static final RuleInfo INFO = RuleInfo.required(
            "parent-relative-path",
            "Fix parent relativePath values that point at a missing or different POM",
            "An explicit relativePath that does not resolve to the declared parent is a fatal error in Maven 4",
            "S11b (DefaultModelBuilder#mismatchRelativePathAndGA), S11a (CompatibilityFixStrategy)");

    /** Coordinates found at a relativePath, with "null" parts if they cannot be determined. */
    private record Coordinates(
            @Nullable String groupId, @Nullable String artifactId) {
        String text() {
            return groupId + ":" + artifactId;
        }
    }

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        for (PomFile pom : project.poms()) {
            pom.root().child("parent").ifPresent(parent -> check(project, pom, parent, plan));
        }
        return plan.build();
    }

    private static void check(ProjectSnapshot project, PomFile pom, XmlElement parent, RulePlan.Builder plan) {
        Optional<XmlElement> relativePathElement = parent.child("relativePath");
        Optional<String> relativePath = relativePathElement.map(XmlElement::text);
        if (relativePath.isPresent() && relativePath.get().isEmpty()) {
            return;
        }
        Optional<Path> candidate = ProjectPaths.resolvePom(project.files(), pom.directory(), relativePath.orElse(".."));
        Optional<Coordinates> found = candidate.flatMap(path -> coordinatesAt(project, path));
        if (pointsAtDeclaredParent(parent, found) || (relativePath.isEmpty() && candidate.isEmpty())) {
            return;
        }
        Optional<String> artifactId = parent.childText("artifactId");
        if (artifactId.isEmpty()) {
            plan.warning(
                    pom.display(),
                    "the parent declares no artifactId and relativePath '" + relativePath.orElse("..")
                            + "' does not resolve to a POM; fix the <parent> manually");
            return;
        }
        fix(project, pom, parent, candidate.isPresent(), found, artifactId.get(), plan);
    }

    private static boolean pointsAtDeclaredParent(XmlElement parent, Optional<Coordinates> found) {
        return found.isPresent()
                && parent.childText("artifactId")
                        .map(a -> a.equals(found.get().artifactId()))
                        .orElse(true)
                && parent.childText("groupId")
                        .map(g -> g.equals(found.get().groupId()))
                        .orElse(true);
    }

    private static void fix(
            ProjectSnapshot project,
            PomFile pom,
            XmlElement parent,
            boolean pomAtRelativePath,
            Optional<Coordinates> found,
            String artifactId,
            RulePlan.Builder plan) {
        Optional<XmlElement> relativePathElement = parent.child("relativePath");
        Optional<String> groupId = parent.childText("groupId");
        String declared = groupId.orElse("null") + ":" + artifactId;
        String what = pomAtRelativePath
                ? "points at " + found.map(Coordinates::text).orElse("an unreadable POM")
                : "points at no POM";
        Optional<PomInfo> inProject = findInProject(project, pom, groupId, artifactId, parent.childText("version"));
        XmlEditor editor = new XmlEditor(pom.document());
        if (inProject.isPresent()) {
            String newPath = ProjectPaths.relativize(
                    pom.directory(), inProject.get().pom().path());
            if (Poms.isDefaultRelativePath(newPath) && relativePathElement.isEmpty()) {
                plan.warning(
                        pom.display(),
                        "the <parent> coordinates " + declared + " do not match ../pom.xml ("
                                + found.map(Coordinates::text).orElse("?") + "); fix the <parent> manually");
                return;
            }
            pointAtProjectParent(pom, parent, relativePathElement, newPath, what, declared, editor, plan);
        } else {
            useRepositoryParent(pom, parent, relativePathElement, found, what, declared, editor, plan);
        }
        plan.pomText(pom, editor.apply());
    }

    private static void pointAtProjectParent(
            PomFile pom,
            XmlElement parent,
            Optional<XmlElement> relativePathElement,
            String newPath,
            String what,
            String declared,
            XmlEditor editor,
            RulePlan.Builder plan) {
        if (relativePathElement.isPresent() && Poms.isDefaultRelativePath(newPath)) {
            editor.remove(relativePathElement.get());
            plan.change(
                    pom.display(),
                    "removed <relativePath>" + relativePathElement.get().text() + "</relativePath> (it " + what
                            + "; the parent is ../pom.xml)");
        } else if (relativePathElement.isEmpty()) {
            editor.append(parent, "<relativePath>" + newPath + "</relativePath>");
            plan.change(
                    pom.display(),
                    "added <relativePath>" + newPath + "</relativePath> (../pom.xml is not the" + " parent " + declared
                            + ")");
        } else {
            editor.setTrimmedText(relativePathElement.get(), newPath);
            plan.change(
                    pom.display(),
                    "relativePath " + relativePathElement.get().text() + " -> " + newPath + " (it " + what
                            + " instead of the parent " + declared + ")");
        }
    }

    private static void useRepositoryParent(
            PomFile pom,
            XmlElement parent,
            Optional<XmlElement> relativePathElement,
            Optional<Coordinates> found,
            String what,
            String declared,
            XmlEditor editor,
            RulePlan.Builder plan) {
        if (relativePathElement.isEmpty()) {
            editor.append(parent, "<relativePath/>");
            plan.change(
                    pom.display(),
                    "added <relativePath/> (../pom.xml is "
                            + found.map(Coordinates::text).orElse("not a readable POM") + ", not the parent " + declared
                            + ", which is resolved from the repository)");
        } else {
            editor.replaceElement(relativePathElement.get(), "<relativePath/>");
            plan.change(
                    pom.display(),
                    "relativePath " + relativePathElement.get().text() + " -> <relativePath/>" + " (it " + what
                            + "; the parent " + declared + " is not part of this project)");
        }
    }

    /** Coordinates of the POM at a path: a project POM via the index, another file read-only. */
    private static Optional<Coordinates> coordinatesAt(ProjectSnapshot project, Path path) {
        Optional<PomFile> projectPom = project.pom(path);
        if (projectPom.isPresent()) {
            PomInfo info = project.index().info(projectPom.get());
            return Optional.of(new Coordinates(info.groupId(), info.artifactId()));
        }
        return project.foreignPomRoot(path)
                .map(root -> new Coordinates(
                        root.childText("groupId")
                                .or(() -> root.path("parent", "groupId").map(XmlElement::text))
                                .orElse(null),
                        root.childText("artifactId").orElse(null)));
    }

    /** Another project POM with the declared coordinates (and version, if declared). */
    private static Optional<PomInfo> findInProject(
            ProjectSnapshot project,
            PomFile pom,
            Optional<String> groupId,
            String artifactId,
            Optional<String> version) {
        PomIndex index = project.index();
        for (PomFile other : project.poms()) {
            PomInfo info = index.info(other);
            if (!other.path().equals(pom.path())
                    && artifactId.equals(info.artifactId())
                    && groupId.map(g -> g.equals(info.groupId())).orElse(true)
                    && version.map(v -> v.equals(info.version())).orElse(true)) {
                return Optional.of(info);
            }
        }
        return Optional.empty();
    }
}
