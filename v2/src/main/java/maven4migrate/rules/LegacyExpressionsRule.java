package maven4migrate.rules;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RulePlan;
import maven4migrate.project.PomFile;
import maven4migrate.project.Poms;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.settings.Settings;
import maven4migrate.xml.XmlAttribute;
import maven4migrate.xml.XmlEditor;
import maven4migrate.xml.XmlElement;
import maven4migrate.xml.XmlNode;
import maven4migrate.xml.XmlText;

/**
 * Rewrites removed and deprecated expressions in text, CDATA and attribute values of all POMs.
 *
 * <ul>
 *   <li>{@code ${pom.X}} &rarr; {@code ${project.X}}: required, Maven 4 does not resolve the {@code pom.} prefix in
 *       project builds (S4, S11g).
 *   <li>{@code ${version}}, {@code ${groupId}}, {@code ${artifactId}}, {@code ${basedir}} &rarr; {@code ${project.*}}:
 *       deprecated un-prefixed forms (still resolved, same value; mvnup does the same, S11a).
 *   <li>{@code ${session.executionRootDirectory}}/{@code ${executionRootDirectory}} &rarr;
 *       {@code ${session.topDirectory}} (S5, S11m).
 *   <li>{@code ${maven.multiModuleProjectDirectory}}/{@code ${multiModuleProjectDirectory}} &rarr;
 *       {@code ${project.rootDirectory}} (S5; the launcher still sets the old one, S11q). {@code project.rootDirectory}
 *       needs a root marker, which the root-marker rule guarantees.
 * </ul>
 *
 * <p>Edge case: an expression is left alone if the project defines a property with that name (then the user meant
 * their own property). Comments are never changed.
 */
public final class LegacyExpressionsRule implements Rule {

    private static final RuleInfo INFO = RuleInfo.required(
            "legacy-expressions",
            "Replace removed or deprecated expressions (${pom.*}, ${version}, ${basedir}, ...)",
            "Maven 4 no longer resolves ${pom.*} in project builds; un-prefixed and directory workaround properties"
                    + " are deprecated",
            "S4, S5, S11g (DefaultModelInterpolator), S11m (MavenSession)");

    private static final Pattern POM_PREFIX = Pattern.compile("\\$\\{pom\\.([^}]+)}");
    private static final Map<String, String> REPLACEMENTS = createReplacements();

    private static Map<String, String> createReplacements() {
        Map<String, String> replacements = new LinkedHashMap<>();
        replacements.put("${version}", "${project.version}");
        replacements.put("${groupId}", "${project.groupId}");
        replacements.put("${artifactId}", "${project.artifactId}");
        replacements.put("${basedir}", "${project.basedir}");
        replacements.put("${session.executionRootDirectory}", "${session.topDirectory}");
        replacements.put("${executionRootDirectory}", "${session.topDirectory}");
        replacements.put("${maven.multiModuleProjectDirectory}", "${project.rootDirectory}");
        replacements.put("${multiModuleProjectDirectory}", "${project.rootDirectory}");
        return replacements;
    }

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        Set<String> definedProperties = definedProperties(project);
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        for (PomFile pom : project.poms()) {
            XmlEditor editor = new XmlEditor(pom.document());
            for (XmlText text : textsWithExpressions(pom.root())) {
                Set<String> applied = new LinkedHashSet<>();
                String updated = modernize(text.raw(), definedProperties, applied);
                if (!updated.equals(text.raw())) {
                    editor.replace(text.start(), text.end(), text.withRawContent(updated));
                    plan.change(
                            pom.display(),
                            "replaced " + String.join(", ", applied) + " in "
                                    + text.parent().map(XmlElement::pathString).orElse("/"));
                }
            }
            pom.root().descendantsAndSelf().forEach(element -> {
                for (XmlAttribute attribute : element.attributes()) {
                    modernizeAttribute(pom, element, attribute, definedProperties, editor, plan);
                }
            });
            if (!editor.isEmpty()) {
                plan.pomText(pom, editor.apply());
            }
        }
        return plan.build();
    }

    private static void modernizeAttribute(
            PomFile pom,
            XmlElement element,
            XmlAttribute attribute,
            Set<String> definedProperties,
            XmlEditor editor,
            RulePlan.Builder plan) {
        String raw = pom.text().substring(attribute.valueStart(), attribute.valueEnd());
        if (!raw.contains("${")) {
            return;
        }
        Set<String> applied = new LinkedHashSet<>();
        String updated = modernize(raw, definedProperties, applied);
        if (!updated.equals(raw)) {
            editor.replace(attribute.valueStart(), attribute.valueEnd(), updated);
            plan.change(
                    pom.display(),
                    "replaced " + String.join(", ", applied) + " in attribute " + attribute.name() + " of "
                            + element.pathString());
        }
    }

    /**
     * Rewrites the deprecated expressions in raw XML text and records each {@code old -> new} pair in
     * {@code applied}. Expressions whose name is a defined property are kept.
     */
    static String modernize(String raw, Set<String> definedProperties, Set<String> applied) {
        Matcher matcher = POM_PREFIX.matcher(raw);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            if (definedProperties.contains("pom." + matcher.group(1))) {
                matcher.appendReplacement(sb, Matcher.quoteReplacement(matcher.group(0)));
            } else {
                String replacement = "${project." + matcher.group(1) + "}";
                applied.add(matcher.group(0) + " -> " + replacement);
                matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
            }
        }
        matcher.appendTail(sb);
        String updated = sb.toString();
        for (Map.Entry<String, String> replacement : REPLACEMENTS.entrySet()) {
            String expression = replacement.getKey();
            String name = expression.substring(2, expression.length() - 1);
            if (updated.contains(expression) && !definedProperties.contains(name)) {
                updated = updated.replace(expression, replacement.getValue());
                applied.add(expression + " -> " + replacement.getValue());
            }
        }
        return updated;
    }

    /** Names of all properties defined anywhere in the project (top level and profiles). */
    private static Set<String> definedProperties(ProjectSnapshot project) {
        Set<String> names = new HashSet<>();
        for (PomFile pom : project.poms()) {
            for (XmlElement base : Poms.bases(pom.root())) {
                base.child("properties").ifPresent(p -> p.elements().forEach(e -> names.add(e.name())));
            }
        }
        return names;
    }

    /** Text and CDATA nodes that contain an expression (a dollar sign and an opening brace), in document order. */
    static List<XmlText> textsWithExpressions(XmlElement element) {
        List<XmlText> texts = new ArrayList<>();
        for (XmlNode node : element.children()) {
            if (node instanceof XmlText text && text.raw().contains("${")) {
                texts.add(text);
            } else if (node instanceof XmlElement child) {
                texts.addAll(textsWithExpressions(child));
            }
        }
        return texts;
    }
}
