package maven4migrate.rules;

import java.util.HashSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RulePlan;
import maven4migrate.project.PomFile;
import maven4migrate.project.PomIndex;
import maven4migrate.project.PomInfo;
import maven4migrate.project.Poms;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.settings.Settings;
import maven4migrate.xml.XmlEditor;
import maven4migrate.xml.XmlElement;

/**
 * Changes {@code <packaging>pom</packaging>} to {@code bom} for POMs that are bills of materials.
 *
 * <p>Why: model 4.1.0 introduced the {@code bom} packaging to separate BOMs from parents; Maven deploys a 4.0.0
 * consumer POM with packaging {@code pom} that is self-contained (S4, S5, S11i, S11p).
 *
 * <p>A POM counts as a BOM only if it manages dependencies, has no dependencies, build, profiles or subprojects, is
 * not the parent of any project POM, and is recognisably a BOM: its artifactId contains "bom" or some project POM
 * imports it. Optional ({@code --no-bom-packaging}).
 */
public final class BomPackagingRule implements Rule {

    private static final RuleInfo INFO = RuleInfo.optional(
                    "bom-packaging",
                    "Use packaging 'bom' for POMs that only manage dependencies",
                    "Model 4.1.0 bom packaging separates BOMs from parents; Maven generates a 4.0.0 consumer POM",
                    "S4, S5, S11i, S11p")
            .withOptOutFlag("--no-bom-packaging");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        PomIndex index = project.index();
        Set<PomFile> parents = new HashSet<>();
        project.poms().forEach(pom -> index.info(pom).parentInfo().ifPresent(p -> parents.add(p.pom())));
        Set<String> imported = importedCoordinates(project);
        for (PomFile pom : project.poms()) {
            Optional<XmlElement> packaging = pom.root().child("packaging");
            if (packaging.isEmpty()
                    || !packaging.get().text().equals("pom")
                    || parents.contains(pom)
                    || !onlyManagesDependencies(pom.root())
                    || !looksLikeBom(index.info(pom), imported)) {
                continue;
            }
            XmlEditor editor = new XmlEditor(pom.document());
            editor.setTrimmedText(packaging.get(), "bom");
            plan.pomText(pom, editor.apply());
            plan.change(
                    pom.display(),
                    "packaging pom -> bom (" + index.info(pom).artifactId() + " only manages dependencies)");
        }
        return plan.build();
    }

    private static boolean onlyManagesDependencies(XmlElement root) {
        boolean manages = root.path("dependencyManagement", "dependencies")
                .map(d -> !d.children("dependency").isEmpty())
                .orElse(false);
        boolean depends = root.child("dependencies")
                .map(d -> !d.children("dependency").isEmpty())
                .orElse(false);
        return manages
                && !depends
                && root.child("build").isEmpty()
                && root.child("profiles").isEmpty()
                && root.child("modules").isEmpty()
                && root.child("subprojects").isEmpty();
    }

    private static boolean looksLikeBom(PomInfo info, Set<String> imported) {
        String artifactId = info.artifactId();
        return artifactId != null
                && (artifactId.toLowerCase(Locale.ROOT).contains("bom")
                        || imported.contains(info.groupId() + ":" + artifactId));
    }

    /** {@code groupId:artifactId} of every dependency with scope import, resolved. */
    private static Set<String> importedCoordinates(ProjectSnapshot project) {
        PomIndex index = project.index();
        Set<String> imported = new HashSet<>();
        for (PomFile pom : project.poms()) {
            for (XmlElement list : Poms.dependencyLists(pom.root())) {
                list.children("dependency").stream()
                        .filter(d -> d.childText("scope").map("import"::equals).orElse(false))
                        .forEach(d -> imported.add(
                                resolved(index, pom, d, "groupId") + ":" + resolved(index, pom, d, "artifactId")));
            }
        }
        return imported;
    }

    private static String resolved(PomIndex index, PomFile pom, XmlElement dependency, String child) {
        return dependency.childText(child).map(v -> index.resolve(pom, v)).orElse("null");
    }
}
