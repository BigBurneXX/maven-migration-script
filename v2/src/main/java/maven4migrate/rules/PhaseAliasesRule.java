package maven4migrate.rules;

import java.util.List;
import java.util.Map;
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
 * Replaces the deprecated {@code pre-*}/{@code post-*} phases by Maven 4's {@code before:}/{@code after:} phases.
 *
 * <p>Why: Maven 4 maps these names to {@code before:X}/{@code after:X} as deprecated aliases that will be removed
 * (S4, S5, S11f). The rename itself does not change behaviour (Maven 4 uses the alias anyway); what changed in
 * Maven 4 is that an {@code after:} phase always runs with its phase, so former {@code post-*} executions now run
 * e.g. on a plain {@code mvn clean}. That is reported as a note. The other Maven 3 phase names
 * ({@code generate-sources}, {@code process-classes}, ...) are still documented aliases and are kept.
 */
public final class PhaseAliasesRule implements Rule {

    private static final RuleInfo INFO = RuleInfo.required(
            "phase-aliases",
            "Replace deprecated pre-*/post-* phases with before:/after: phases",
            "pre-/post- phases are deprecated aliases in Maven 4 and will be removed",
            "S4, S5, S11f (DefaultLifecycleRegistry), S11a (ModelUpgradeStrategy)");

    private static final Map<String, String> PHASES = Map.of(
            "pre-clean", "before:clean",
            "post-clean", "after:clean",
            "pre-integration-test", "before:integration-test",
            "post-integration-test", "after:integration-test",
            "pre-site", "before:site",
            "post-site", "after:site");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        for (PomFile pom : project.poms()) {
            XmlEditor editor = new XmlEditor(pom.document());
            for (XmlElement plugin : Poms.plugins(pom.root(), false)) {
                List<XmlElement> executions = plugin.child("executions")
                        .map(e -> e.children("execution"))
                        .orElse(List.of());
                for (XmlElement execution : executions) {
                    execution.child("phase").ifPresent(phase -> rename(pom, plugin, execution, phase, editor, plan));
                }
            }
            if (!editor.isEmpty()) {
                plan.pomText(pom, editor.apply());
            }
        }
        return plan.build();
    }

    private static void rename(
            PomFile pom,
            XmlElement plugin,
            XmlElement execution,
            XmlElement phase,
            XmlEditor editor,
            RulePlan.Builder plan) {
        String old = phase.text();
        String replacement = PHASES.get(old);
        if (replacement == null) {
            return;
        }
        editor.setTrimmedText(phase, replacement);
        String id = execution.childText("id").orElse("default");
        String plugInKey = Poms.pluginKey(plugin);
        plan.change(
                pom.display(),
                "phase " + old + " -> " + replacement + " (execution '" + id + "' of " + plugInKey + ")");
        if (old.startsWith("post-")) {
            String mainPhase = old.substring("post-".length());
            plan.info(
                    pom.display(),
                    "execution '" + id + "' of " + plugInKey + " now runs whenever the '" + mainPhase
                            + "' phase runs (after: phases always run with their phase in Maven 4; post-" + mainPhase
                            + " did not)");
        }
    }
}
