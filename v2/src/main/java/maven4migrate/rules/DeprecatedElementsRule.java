package maven4migrate.rules;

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
import maven4migrate.xml.XmlEscaping;

/**
 * Removes model elements that Maven ignores and model 4.1.0 no longer contains, and moves the deprecated notifier
 * {@code <address>} into the notifier's {@code <configuration>}.
 *
 * <p>Why: project/profile-level {@code <reports>} and plugin-level {@code <goals>} exist only in model 4.0.0 and
 * have been ignored since Maven 3; {@code notifier/address} is deprecated (S11h, {@code maven.mdo}).
 */
public final class DeprecatedElementsRule implements Rule {

    private static final RuleInfo INFO = RuleInfo.required(
            "deprecated-elements",
            "Remove model elements that are ignored or deprecated in Maven 4",
            "<reports> and plugin-level <goals> are ignored since Maven 3 and not part of model 4.1.0; notifier"
                    + " <address> is deprecated",
            "S11h (maven.mdo)");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        for (PomFile pom : project.poms()) {
            XmlEditor editor = new XmlEditor(pom.document());
            removeReports(pom, editor, plan);
            removePluginGoals(pom, editor, plan);
            moveNotifierAddresses(pom, editor, plan);
            if (!editor.isEmpty()) {
                plan.pomText(pom, editor.apply());
            }
        }
        return plan.build();
    }

    private static void removeReports(PomFile pom, XmlEditor editor, RulePlan.Builder plan) {
        for (XmlElement base : Poms.bases(pom.root())) {
            base.child("reports").ifPresent(reports -> {
                editor.remove(reports);
                plan.change(
                        pom.display(),
                        "removed " + reports.pathString() + " (ignored by Maven; use <reporting> instead)");
            });
        }
    }

    private static void removePluginGoals(PomFile pom, XmlEditor editor, RulePlan.Builder plan) {
        for (XmlElement plugin : Poms.plugins(pom.root(), false)) {
            plugin.child("goals").ifPresent(goals -> {
                editor.remove(goals);
                plan.change(
                        pom.display(),
                        "removed plugin-level <goals> of " + Poms.pluginKey(plugin)
                                + " (unused by Maven; use <executions>)");
            });
        }
    }

    private static void moveNotifierAddresses(PomFile pom, XmlEditor editor, RulePlan.Builder plan) {
        Optional<XmlElement> notifiers = pom.root().path("ciManagement", "notifiers");
        for (XmlElement notifier : notifiers.map(n -> n.children("notifier")).orElse(java.util.List.of())) {
            Optional<XmlElement> address = notifier.child("address");
            if (address.isEmpty()) {
                continue;
            }
            String value = XmlEscaping.escapeText(address.get().text());
            Optional<XmlElement> configuration = notifier.child("configuration");
            if (configuration.isEmpty()) {
                String block = editor.render(
                                "<configuration>\n\t<address>" + value + "</address>\n</configuration>", "")
                        .replace(editor.lineSeparator(), editor.lineSeparator() + editor.indentOf(address.get()));
                editor.replaceElement(address.get(), block);
            } else {
                editor.remove(address.get());
                if (configuration.get().child("address").isEmpty()) {
                    editor.append(configuration.get(), "<address>" + value + "</address>");
                }
            }
            plan.change(pom.display(), "moved deprecated notifier <address> into <configuration>");
        }
    }
}
