package maven4migrate.rules;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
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
 * Removes duplicate {@code <dependency>}, {@code <plugin>} and {@code <execution>} declarations.
 *
 * <p>Why: duplicates are validation errors in Maven 4 (they were warnings in Maven 3); see the migration guide (S5)
 * and {@code DefaultModelValidator} (S11c).
 *
 * <p>Behaviour: identical duplicates are removed silently (with a change entry). Dependencies that differ keep the
 * last declaration, as mvnup does, and produce a warning. Plugins and executions that differ are never merged
 * automatically (that could drop executions); they produce a warning that asks for a manual merge.
 */
public final class DuplicateDeclarationsRule implements Rule {

    private static final RuleInfo INFO = RuleInfo.required(
            "duplicate-declarations",
            "Remove duplicate dependency, plugin and execution declarations",
            "Duplicate dependencies/plugins/executions are validation errors in Maven 4 (warnings in Maven 3)",
            "S5, S11c (DefaultModelValidator), S11a (DeduplicateDependenciesStrategy)");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        for (PomFile pom : project.poms()) {
            XmlEditor editor = new XmlEditor(pom.document());
            for (XmlElement list : Poms.dependencyLists(pom.root())) {
                deduplicateDependencies(pom, list, editor, plan);
            }
            for (XmlElement list : Poms.pluginLists(pom.root(), true)) {
                Set<XmlElement> removedPlugins = deduplicatePlugins(pom, list, editor, plan);
                for (XmlElement plugin : list.children("plugin")) {
                    if (!removedPlugins.contains(plugin)) {
                        deduplicateExecutions(pom, plugin, editor, plan);
                    }
                }
            }
            if (!editor.isEmpty()) {
                plan.pomText(pom, editor.apply());
            }
        }
        return plan.build();
    }

    private static void deduplicateDependencies(PomFile pom, XmlElement list, XmlEditor editor, RulePlan.Builder plan) {
        List<XmlElement> dependencies = list.children("dependency").stream()
                .filter(d -> d.child("artifactId").isPresent())
                .toList();
        for (List<XmlElement> group : groupBy(dependencies, Poms::dependencyKey).values()) {
            XmlElement kept = group.get(group.size() - 1);
            for (XmlElement duplicate : group.subList(0, group.size() - 1)) {
                editor.remove(duplicate);
                String coordinates = Poms.dependencyCoordinates(duplicate);
                if (identical(pom, duplicate, kept)) {
                    plan.change(
                            pom.display(),
                            "removed duplicate dependency " + coordinates + " in " + list.pathString()
                                    + " (identical declaration)");
                } else {
                    plan.change(
                            pom.display(),
                            "removed duplicate dependency " + coordinates + " in " + list.pathString()
                                    + " (kept the last declaration)");
                    plan.warning(
                            pom.display(),
                            "dependency " + coordinates + " was declared twice with different"
                                    + " content in " + list.pathString()
                                    + "; the last declaration was kept - verify version and scope");
                }
            }
        }
    }

    private static Set<XmlElement> deduplicatePlugins(
            PomFile pom, XmlElement list, XmlEditor editor, RulePlan.Builder plan) {
        Set<XmlElement> removed = new HashSet<>();
        for (Map.Entry<String, List<XmlElement>> group :
                groupBy(list.children("plugin"), Poms::pluginKey).entrySet()) {
            List<XmlElement> plugins = group.getValue();
            XmlElement kept = plugins.get(plugins.size() - 1);
            for (XmlElement duplicate : plugins.subList(0, plugins.size() - 1)) {
                if (identical(pom, duplicate, kept)) {
                    editor.remove(duplicate);
                    removed.add(duplicate);
                    plan.change(
                            pom.display(),
                            "removed duplicate plugin " + group.getKey() + " in " + list.pathString()
                                    + " (identical declaration)");
                } else {
                    plan.warning(
                            pom.display(),
                            "plugin " + group.getKey() + " is declared more than once with"
                                    + " different content in " + list.pathString()
                                    + "; Maven 4 rejects this - merge the declarations manually");
                }
            }
        }
        return removed;
    }

    private static void deduplicateExecutions(PomFile pom, XmlElement plugin, XmlEditor editor, RulePlan.Builder plan) {
        List<XmlElement> executions =
                plugin.child("executions").map(e -> e.children("execution")).orElse(List.of());
        Function<XmlElement, String> id = execution -> execution.childText("id").orElse("default");
        for (Map.Entry<String, List<XmlElement>> group : groupBy(executions, id).entrySet()) {
            List<XmlElement> sameId = group.getValue();
            XmlElement kept = sameId.get(sameId.size() - 1);
            for (XmlElement duplicate : sameId.subList(0, sameId.size() - 1)) {
                if (identical(pom, duplicate, kept)) {
                    editor.remove(duplicate);
                    plan.change(
                            pom.display(),
                            "removed duplicate execution '" + group.getKey() + "' of plugin " + Poms.pluginKey(plugin)
                                    + " (identical declaration)");
                } else {
                    plan.warning(
                            pom.display(),
                            "plugin " + Poms.pluginKey(plugin) + " has several executions with" + " id '"
                                    + group.getKey()
                                    + "'; Maven 4 rejects this - give them distinct ids or merge them");
                }
            }
        }
    }

    private static boolean identical(PomFile pom, XmlElement a, XmlElement b) {
        return Poms.canonical(pom.text(), a).equals(Poms.canonical(pom.text(), b));
    }

    private static Map<String, List<XmlElement>> groupBy(List<XmlElement> elements, Function<XmlElement, String> key) {
        Map<String, List<XmlElement>> groups = new LinkedHashMap<>();
        for (XmlElement element : elements) {
            groups.computeIfAbsent(key.apply(element), k -> new ArrayList<>()).add(element);
        }
        return groups;
    }
}
