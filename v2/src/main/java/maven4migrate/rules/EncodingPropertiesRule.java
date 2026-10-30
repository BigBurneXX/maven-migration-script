package maven4migrate.rules;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RulePlan;
import maven4migrate.project.PomFile;
import maven4migrate.project.PomIndex;
import maven4migrate.project.PomInfo;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.settings.Settings;
import maven4migrate.xml.XmlEditor;
import maven4migrate.xml.XmlElement;

/**
 * Removes {@code project.build.sourceEncoding} and {@code project.reporting.outputEncoding} when they are UTF-8.
 *
 * <p>Why: the super POM of model 4.1.0 sets both to UTF-8 (S11d, {@code pom-4.1.0.xml}).
 *
 * <p>Only when the whole inheritance chain is inside the project (an external parent could set another encoding
 * that the property overrode) and no in-project ancestor defines a different value. Optional
 * ({@code --keep-encoding-properties}).
 */
public final class EncodingPropertiesRule implements Rule {

    private static final List<String> ENCODING_PROPERTIES =
            List.of("project.build.sourceEncoding", "project.reporting.outputEncoding");

    private static final RuleInfo INFO = RuleInfo.optional(
                    "encoding-properties",
                    "Remove project.build.sourceEncoding / project.reporting.outputEncoding = UTF-8",
                    "The model 4.1.0 super POM sets both to UTF-8",
                    "S11d (pom-4.1.0.xml super POM)")
            .withOptOutFlag("--keep-encoding-properties");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        for (Map.Entry<PomFile, List<XmlElement>> removal :
                redundantDefinitions(project).entrySet()) {
            PomFile pom = removal.getKey();
            XmlElement properties = pom.root().child("properties").orElseThrow();
            XmlEditor editor = new XmlEditor(pom.document());
            if (properties.elements().size() == removal.getValue().size() && !properties.hasComments()) {
                editor.remove(properties);
            } else {
                removal.getValue().forEach(editor::remove);
            }
            for (XmlElement definition : removal.getValue()) {
                plan.change(
                        pom.display(),
                        "removed " + definition.name() + "=" + definition.text()
                                + " (UTF-8 is the Maven 4 default for model 4.1.0)");
            }
            plan.pomText(pom, editor.apply());
        }
        return plan.build();
    }

    private static Map<PomFile, List<XmlElement>> redundantDefinitions(ProjectSnapshot project) {
        PomIndex index = project.index();
        Map<PomFile, List<XmlElement>> removals = new LinkedHashMap<>();
        for (PomFile pom : project.poms()) {
            Optional<XmlElement> properties = pom.root().child("properties");
            if (!index.isChainInsideProject(pom) || properties.isEmpty()) {
                continue;
            }
            for (String name : ENCODING_PROPERTIES) {
                List<XmlElement> definitions = properties.get().children(name);
                boolean utf8 = !definitions.isEmpty()
                        && definitions.get(definitions.size() - 1).text().equalsIgnoreCase("UTF-8");
                if (utf8 && ancestorsAgree(index.info(pom), name)) {
                    removals.computeIfAbsent(pom, k -> new ArrayList<>()).addAll(definitions);
                }
            }
        }
        return removals;
    }

    /** Whether no in-project ancestor defines the property with a value other than UTF-8. */
    private static boolean ancestorsAgree(PomInfo pom, String name) {
        for (PomInfo ancestor = pom.parent(); ancestor != null; ancestor = ancestor.parent()) {
            String value = ancestor.properties().get(name);
            if (value != null && !value.equalsIgnoreCase("UTF-8")) {
                return false;
            }
        }
        return true;
    }
}
