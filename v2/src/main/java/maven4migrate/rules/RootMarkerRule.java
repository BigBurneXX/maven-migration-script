package maven4migrate.rules;

import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RulePlan;
import maven4migrate.project.PomFile;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.settings.Settings;
import maven4migrate.xml.XmlEditor;

/**
 * Adds {@code root="true"} to the root POM's {@code <project>} when the project has no {@code .mvn} directory.
 *
 * <p>Why: Maven 4 warns "Unable to find the root directory. Create a .mvn directory in the root directory or add
 * the root="true" attribute on the root project's model" (S5); {@code ${project.rootDirectory}} even fails without
 * a root (S11g), and the legacy-expressions rule introduces it. The attribute (model 4.1.0) is chosen over creating
 * an empty {@code .mvn} directory because an empty directory is not kept by version control. The consumer POM drops
 * the attribute (S11i).
 */
public final class RootMarkerRule implements Rule {

    private static final RuleInfo INFO = RuleInfo.required(
            "root-marker",
            "Mark the root project with root=\"true\" when there is no .mvn directory",
            "Maven 4 warns when it cannot find the root directory; root=\"true\" needs model 4.1.0",
            "S4, S5");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        PomFile root = project.rootPom();
        if (project.mvnDirectoryExisted()
                || root.root().attribute("root").map("true"::equals).orElse(false)) {
            return plan.build();
        }
        XmlEditor editor = new XmlEditor(root.document());
        editor.setAttribute(root.root(), "root", "true");
        plan.pomText(root, editor.apply());
        plan.change(root.display(), "added root=\"true\" to <project> (no .mvn directory marks the project root)");
        return plan.build();
    }
}
