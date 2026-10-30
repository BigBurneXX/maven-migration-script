package maven4migrate.rules;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RulePlan;
import maven4migrate.project.PomFile;
import maven4migrate.project.Poms;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.rules.support.Expressions;
import maven4migrate.rules.support.PomEdits;
import maven4migrate.settings.Settings;
import maven4migrate.xml.XmlEditor;
import maven4migrate.xml.XmlElement;

/**
 * Removes flatten-maven-plugin declarations that only did what Maven 4 does itself.
 *
 * <p>Why: with Maven 3, CI-friendly versions ({@code ${revision}}) needed the flatten plugin to produce installable
 * POMs; Maven 4 resolves CI-friendly versions in the consumer POM it deploys (S4, S5). Other flatten modes
 * ({@code ossrh}, {@code defaults}, ...) produce a self-contained POM; Maven 4 does that when
 * {@code maven.consumer.pom.flatten=true}, which is then written to {@code .mvn/maven-user.properties} (S4, S11i,
 * S11t).
 *
 * <p>Only removed when the plugin is used with the standard options ({@code flattenMode}, {@code updatePomFile},
 * {@code outputDirectory}, {@code flattenedPomFilename}, goals {@code flatten}/{@code clean}); any other
 * customisation keeps all declarations of the POM and is reported. Containers left empty are removed, and a
 * version property that is no longer used is removed in a second step. Optional ({@code --keep-flatten-plugin}).
 */
public final class FlattenPluginRule implements Rule {

    private static final String FLATTEN_PLUGIN = "org.codehaus.mojo:flatten-maven-plugin";
    private static final Set<String> STANDARD_OPTIONS =
            Set.of("flattenMode", "updatePomFile", "outputDirectory", "flattenedPomFilename");
    private static final Set<String> PLUGIN_CHILDREN =
            Set.of("groupId", "artifactId", "version", "configuration", "executions", "inherited");
    private static final Set<String> EXECUTION_CHILDREN = Set.of("id", "phase", "goals", "configuration", "inherited");
    private static final Set<String> PRUNABLE_CONTAINERS = Set.of("plugins", "pluginManagement", "build");
    private static final Pattern FLATTEN_PROPERTY =
            Pattern.compile("(?m)^\\s*maven\\.consumer\\.pom\\.flatten\\s*[=:]");

    private static final RuleInfo INFO = RuleInfo.optional(
                    "flatten-plugin",
                    "Remove flatten-maven-plugin setups that Maven 4 makes unnecessary",
                    "Maven 4 resolves CI-friendly versions itself and generates a flattened consumer POM",
                    "S4, S5 (CI-friendly without flatten plugin), S11i (DefaultConsumerPomBuilder)")
            .withOptOutFlag("--keep-flatten-plugin");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        Set<String> versionProperties = new LinkedHashSet<>();
        Optional<String> consumerFlattenMode = Optional.empty();
        for (PomFile pom : project.poms()) {
            List<XmlElement> declarations = Poms.plugins(pom.root(), FLATTEN_PLUGIN);
            if (declarations.isEmpty()) {
                continue;
            }
            Optional<String> customization = declarations.stream()
                    .map(FlattenPluginRule::customization)
                    .flatMap(Optional::stream)
                    .findFirst();
            if (customization.isPresent()) {
                plan.warning(
                        pom.display(),
                        "flatten-maven-plugin kept because of " + customization.get()
                                + "; check whether the Maven 4 consumer POM (maven.consumer.pom.flatten) covers it");
                continue;
            }
            String mode = flattenModes(declarations);
            if (!mode.equals("resolveCiFriendliesOnly")) {
                consumerFlattenMode = Optional.of(mode);
            }
            removeDeclarations(pom, declarations, mode, plan);
            declarations.forEach(d -> d.childText("version")
                    .flatMap(Expressions::singlePropertyReference)
                    .ifPresent(versionProperties::add));
        }
        Optional<String> flattenMode = consumerFlattenMode;
        return plan.then((snapshot, s) -> cleanUp(snapshot, versionProperties, flattenMode))
                .build();
    }

    /** Second step: drop version properties nobody uses any more, then enable consumer POM flattening if needed. */
    private RulePlan cleanUp(ProjectSnapshot project, Set<String> versionProperties, Optional<String> flattenMode) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        removeUnusedProperties(project, versionProperties, plan);
        flattenMode.ifPresent(mode -> enableConsumerPomFlattening(project, mode, plan));
        return plan.build();
    }

    private static void removeDeclarations(
            PomFile pom, List<XmlElement> declarations, String mode, RulePlan.Builder plan) {
        for (XmlElement declaration : declarations) {
            plan.change(
                    pom.display(),
                    "removed flatten-maven-plugin (flattenMode " + mode + ") from "
                            + declaration.parent().map(XmlElement::pathString).orElse("/")
                            + "; Maven 4 resolves CI-friendly"
                            + " versions and builds the consumer POM itself");
        }
        XmlEditor editor = new XmlEditor(pom.document());
        PomEdits.removePruning(editor, new LinkedHashSet<>(declarations), PRUNABLE_CONTAINERS);
        plan.pomText(pom, editor.apply());
    }

    /** All flattenMode values of the POM's declarations, "/"-joined; {@code defaults} if none is set. */
    private static String flattenModes(List<XmlElement> declarations) {
        Set<String> modes = new LinkedHashSet<>();
        for (XmlElement declaration : declarations) {
            for (XmlElement configuration : Poms.configurations(declaration)) {
                configuration.childText("flattenMode").ifPresent(modes::add);
            }
        }
        return modes.isEmpty() ? "defaults" : String.join("/", modes);
    }

    /** A description of a non-standard use of the plugin, or empty if Maven 4 fully replaces it. */
    private static Optional<String> customization(XmlElement plugin) {
        for (XmlElement child : plugin.elements()) {
            if (!PLUGIN_CHILDREN.contains(child.name())) {
                return Optional.of("<" + child.name() + ">");
            }
        }
        for (XmlElement configuration : Poms.configurations(plugin)) {
            for (XmlElement option : configuration.elements()) {
                if (!STANDARD_OPTIONS.contains(option.name())) {
                    return Optional.of("configuration <" + option.name() + ">");
                }
            }
        }
        List<XmlElement> executions =
                plugin.child("executions").map(e -> e.children("execution")).orElse(List.of());
        for (XmlElement execution : executions) {
            Optional<String> problem = executionCustomization(execution);
            if (problem.isPresent()) {
                return problem;
            }
        }
        return Optional.empty();
    }

    private static Optional<String> executionCustomization(XmlElement execution) {
        for (XmlElement child : execution.elements()) {
            if (!EXECUTION_CHILDREN.contains(child.name())) {
                return Optional.of("execution <" + child.name() + ">");
            }
        }
        List<XmlElement> goals =
                execution.child("goals").map(g -> g.children("goal")).orElse(List.of());
        for (XmlElement goal : goals) {
            if (!goal.text().equals("flatten") && !goal.text().equals("clean")) {
                return Optional.of("goal " + goal.text());
            }
        }
        return Optional.empty();
    }

    private static void enableConsumerPomFlattening(ProjectSnapshot project, String mode, RulePlan.Builder plan) {
        String existing =
                project.textFile(MavenPropertiesFileRule.USER_PROPERTIES).orElse("");
        if (FLATTEN_PROPERTY.matcher(existing).find()) {
            return;
        }
        String lineSeparator = existing.contains("\r\n") ? "\r\n" : "\n";
        String prefix = existing.isEmpty() || existing.endsWith("\n") ? existing : existing + lineSeparator;
        plan.textFile(
                MavenPropertiesFileRule.USER_PROPERTIES,
                Optional.of(prefix
                        + "# Maven 4 consumer POM flattening (replaces flatten-maven-plugin)" + lineSeparator
                        + "maven.consumer.pom.flatten=true" + lineSeparator));
        plan.change(
                ".mvn/maven-user.properties",
                "set maven.consumer.pom.flatten=true (the removed" + " flatten-maven-plugin used flattenMode " + mode
                        + ")");
    }

    /** Removes top-level property definitions that nothing references any more. */
    private static void removeUnusedProperties(ProjectSnapshot project, Set<String> names, RulePlan.Builder plan) {
        ProjectSnapshot current = project;
        for (String name : names) {
            String reference = Expressions.reference(name);
            if (current.poms().stream().anyMatch(p -> p.text().contains(reference))) {
                continue;
            }
            for (PomFile pom : current.poms()) {
                Optional<XmlElement> properties = pom.root().child("properties");
                if (properties.isEmpty() || properties.get().child(name).isEmpty()) {
                    continue;
                }
                List<XmlElement> definitions = properties.get().children(name);
                XmlEditor editor = new XmlEditor(pom.document());
                if (properties.get().elements().size() == definitions.size()
                        && !properties.get().hasComments()) {
                    editor.remove(properties.get());
                } else {
                    definitions.forEach(editor::remove);
                }
                plan.change(pom.display(), "removed unused property " + name);
                String text = editor.apply();
                plan.pomText(pom, text);
                current = current.withPomText(pom.path(), text, INFO.id());
            }
        }
    }
}
