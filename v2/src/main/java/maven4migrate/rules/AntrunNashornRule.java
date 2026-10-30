package maven4migrate.rules;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RulePlan;
import maven4migrate.project.PomFile;
import maven4migrate.project.Poms;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.rules.support.PomEdits;
import maven4migrate.settings.Settings;
import maven4migrate.xml.XmlEditor;
import maven4migrate.xml.XmlElement;

/**
 * Adds the standalone Nashorn engine as a dependency of maven-antrun-plugin declarations that run JavaScript.
 *
 * <p>Why: Maven 4 needs JDK 17+, which has no built-in JavaScript engine (Nashorn was removed in JDK 15), so
 * {@code <script language="javascript">} fails; the plugin's own JVM is used, toolchains cannot help. mvnup
 * NashornCompatibilityStrategy adds {@code org.openjdk.nashorn:nashorn-core:15.7} (S11a, apache/maven#12988).
 * A note suggests moving away from Nashorn.
 */
public final class AntrunNashornRule implements Rule {

    private static final RuleInfo INFO = RuleInfo.required(
            "antrun-nashorn",
            "Add standalone Nashorn to maven-antrun-plugin running JavaScript",
            "Maven 4 runs on JDK 17+, which has no built-in JavaScript engine",
            "S11a (NashornCompatibilityStrategy, apache/maven#12988)");

    private static final Set<String> JAVASCRIPT = Set.of("javascript", "js", "ecmascript");
    private static final String DEPENDENCY = "<dependency>\n\t<groupId>org.openjdk.nashorn</groupId>\n\t<artifactId>"
            + "nashorn-core</artifactId>\n\t<version>15.7</version>\n</dependency>";
    /** Plugin children that conventionally come after {@code <dependencies>}. */
    private static final List<String> AFTER_DEPENDENCIES = List.of("goals", "inherited", "configuration");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        for (PomFile pom : project.poms()) {
            XmlEditor editor = new XmlEditor(pom.document());
            for (XmlElement plugin : Poms.plugins(pom.root(), "org.apache.maven.plugins:maven-antrun-plugin")) {
                if (runsJavaScript(plugin) && !hasNashorn(plugin)) {
                    addNashorn(plugin, editor);
                    plan.change(
                            pom.display(),
                            "added org.openjdk.nashorn:nashorn-core:15.7 to maven-antrun-plugin"
                                    + " (JavaScript <script> needs a script engine on JDK 17+)");
                    plan.info(
                            pom.display(),
                            "Nashorn is unmaintained; consider GraalJS"
                                    + " (org.graalvm.js:js-scriptengine) or replacing the JavaScript");
                }
            }
            if (!editor.isEmpty()) {
                plan.pomText(pom, editor.apply());
            }
        }
        return plan.build();
    }

    private static boolean runsJavaScript(XmlElement plugin) {
        return plugin.descendantsAndSelf()
                .anyMatch(e -> e.name().equals("script")
                        && e.attribute("language")
                                .map(l -> JAVASCRIPT.contains(l.toLowerCase(Locale.ROOT)))
                                .orElse(false));
    }

    private static boolean hasNashorn(XmlElement plugin) {
        return plugin.child("dependencies")
                .map(d -> d.children("dependency").stream()
                        .anyMatch(dep -> dep.childText("artifactId")
                                .map("nashorn-core"::equals)
                                .orElse(false)))
                .orElse(false);
    }

    private static void addNashorn(XmlElement plugin, XmlEditor editor) {
        Optional<XmlElement> dependencies = plugin.child("dependencies");
        if (dependencies.isPresent()) {
            editor.append(dependencies.get(), DEPENDENCY);
            return;
        }
        String block = "<dependencies>\n" + PomEdits.indent(DEPENDENCY, 1) + "\n</dependencies>";
        Optional<XmlElement> before = AFTER_DEPENDENCIES.stream()
                .map(plugin::child)
                .flatMap(Optional::stream)
                .min(Comparator.comparingInt(XmlElement::start));
        if (before.isPresent()) {
            editor.insertBefore(before.get(), block);
        } else {
            editor.append(plugin, block);
        }
    }
}
