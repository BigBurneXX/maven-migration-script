package maven4migrate.rules;

import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RulePlan;
import maven4migrate.project.PomFile;
import maven4migrate.project.PomIndex;
import maven4migrate.project.Poms;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.settings.Settings;
import maven4migrate.xml.XmlElement;

/**
 * Reports {@code dependencyManagement} imports of a BOM that is a project of the same reactor.
 *
 * <p>Why: Maven 4.0 warns about importing a BOM from the same reactor and later versions will fail (S4). Fixing it
 * means restructuring the build (e.g. managing the dependencies in a parent), so this is report only.
 */
public final class ReactorBomImportCheck implements Rule {

    private static final RuleInfo INFO = RuleInfo.optional(
            "check-reactor-bom-import",
            "Report BOM imports from the same reactor",
            "Maven 4.0 warns about importing a BOM of the same reactor; later versions will fail",
            "S4");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        PomIndex index = project.index();
        for (PomFile pom : project.poms()) {
            for (XmlElement list : Poms.dependencyLists(pom.root())) {
                boolean managed = list.parent()
                        .map(p -> p.name().equals("dependencyManagement"))
                        .orElse(false);
                if (!managed) {
                    continue;
                }
                for (XmlElement dependency : list.children("dependency")) {
                    if (!dependency.childText("scope").map("import"::equals).orElse(false)) {
                        continue;
                    }
                    String coordinates = resolved(index, pom, dependency, "groupId") + ":"
                            + resolved(index, pom, dependency, "artifactId");
                    if (index.isReactorProject(coordinates)) {
                        plan.warning(
                                pom.display(),
                                "imports BOM " + coordinates + " from the same reactor; Maven 4"
                                        + " warns and later versions will fail - manage these dependencies in a parent"
                                        + " instead");
                    }
                }
            }
        }
        return plan.build();
    }

    private static String resolved(PomIndex index, PomFile pom, XmlElement dependency, String child) {
        return dependency.childText(child).map(v -> index.resolve(pom, v)).orElse("null");
    }
}
