package maven4migrate.rules;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RulePlan;
import maven4migrate.project.PomFile;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.settings.Settings;
import maven4migrate.xml.XmlEditor;
import maven4migrate.xml.XmlElement;

/**
 * Removes duplicates of single-valued POM elements (e.g. two {@code <name>}), keeping the last one.
 *
 * <p>Why: Maven 4's POM reader rejects duplicate elements that lenient readers accepted with last-wins semantics
 * (mvnup DuplicateElementStrategy, apache/maven#12530). Note: Maven 3.9 already rejects duplicates in a build POM,
 * so this mostly matters for POMs that never built with Maven 3 (S12).
 *
 * <p>Edge cases: children of list containers ({@code dependencies}, {@code plugins}, ...) may repeat and are left
 * alone; {@code configuration} subtrees are free-form plugin XML and are skipped entirely.
 */
public final class DuplicateElementsRule implements Rule {

    private static final RuleInfo INFO = RuleInfo.required(
            "duplicate-elements",
            "Remove duplicate single-valued POM elements (last one wins)",
            "Maven 4's stricter POM reader rejects duplicate elements that Maven 3 accepted with last-wins semantics",
            "S11a (DuplicateElementStrategy, apache/maven#12530)");

    /** Elements whose children are list entries and may legitimately repeat. */
    private static final Set<String> LIST_CONTAINERS = Set.of(
            "dependencies",
            "plugins",
            "executions",
            "goals",
            "modules",
            "subprojects",
            "profiles",
            "repositories",
            "pluginRepositories",
            "licenses",
            "developers",
            "contributors",
            "mailingLists",
            "exclusions",
            "resources",
            "testResources",
            "includes",
            "excludes",
            "filters",
            "extensions",
            "roles",
            "otherArchives",
            "notifiers",
            "reportSets",
            "reports",
            "sources");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        for (PomFile pom : project.poms()) {
            XmlEditor editor = new XmlEditor(pom.document());
            removeDuplicates(pom, pom.root(), editor, plan);
            if (!editor.isEmpty()) {
                plan.pomText(pom, editor.apply());
            }
        }
        return plan.build();
    }

    private static void removeDuplicates(PomFile pom, XmlElement element, XmlEditor editor, RulePlan.Builder plan) {
        if (element.name().equals("configuration")) {
            return;
        }
        Set<XmlElement> removed = new HashSet<>();
        if (!LIST_CONTAINERS.contains(element.name())) {
            for (List<XmlElement> sameName : groupByName(element).values()) {
                for (XmlElement duplicate : sameName.subList(0, sameName.size() - 1)) {
                    editor.remove(duplicate);
                    removed.add(duplicate);
                    plan.change(
                            pom.display(),
                            "removed duplicate <" + duplicate.name() + "> in " + element.pathString()
                                    + " (kept the last occurrence)");
                }
            }
        }
        for (XmlElement child : element.elements()) {
            if (!removed.contains(child)) {
                removeDuplicates(pom, child, editor, plan);
            }
        }
    }

    private static Map<String, List<XmlElement>> groupByName(XmlElement element) {
        Map<String, List<XmlElement>> groups = new LinkedHashMap<>();
        for (XmlElement child : element.elements()) {
            groups.computeIfAbsent(child.name(), name -> new ArrayList<>()).add(child);
        }
        return groups;
    }
}
