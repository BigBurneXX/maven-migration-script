package maven4migrate.rules;

import java.util.List;
import java.util.Optional;
import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RulePlan;
import maven4migrate.project.PomFile;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.settings.Settings;
import maven4migrate.xml.XmlAttribute;
import maven4migrate.xml.XmlEditor;
import maven4migrate.xml.XmlElement;

/**
 * Upgrades every POM to model 4.1.0: {@code <modelVersion>}, the {@code xmlns} namespace and the POM entry of
 * {@code xsi:schemaLocation} (other schema entries and the attribute's whitespace are kept).
 *
 * <p>Why: model 4.1.0 is required for {@code <subprojects>}, the {@code root} attribute, {@code bom} packaging and
 * inference of parent/dependency coordinates (S4, S5, S11b). Consumer POMs are still published as 4.0.0 (S11i).
 *
 * <p>Edge cases: a missing modelVersion is added; a modelVersion other than 4.0.0/4.1.0 is reported and the POM is
 * left alone; a missing namespace is not added (Maven does not need it).
 */
public final class ModelVersionRule implements Rule {

    /** The target model version. */
    public static final String MODEL_VERSION = "4.1.0";

    private static final String NAMESPACE = "http://maven.apache.org/POM/4.1.0";
    private static final String SCHEMA_LOCATION = NAMESPACE + " https://maven.apache.org/xsd/maven-4.1.0.xsd";

    private static final RuleInfo INFO = RuleInfo.required(
            "model-version",
            "Upgrade modelVersion, namespace and schemaLocation to POM model 4.1.0",
            "Model 4.1.0 is required for every Maven 4 feature used below (subprojects, inference, bom, root)",
            "S4, S5, S6, S11a (ModelUpgradeStrategy)");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        for (PomFile pom : project.poms()) {
            XmlEditor editor = new XmlEditor(pom.document());
            if (upgradeModelVersion(pom, editor, plan)) {
                upgradeNamespace(pom, editor, plan);
                upgradeSchemaLocation(pom, editor, plan);
            }
            if (!editor.isEmpty()) {
                plan.pomText(pom, editor.apply());
            }
        }
        return plan.build();
    }

    /** Returns false if the POM has an unexpected model version and must not be touched further. */
    private static boolean upgradeModelVersion(PomFile pom, XmlEditor editor, RulePlan.Builder plan) {
        XmlElement root = pom.root();
        Optional<XmlElement> modelVersion = root.child("modelVersion");
        String element = "<modelVersion>" + MODEL_VERSION + "</modelVersion>";
        if (modelVersion.isEmpty()) {
            List<XmlElement> children = root.elements();
            if (children.isEmpty()) {
                editor.append(root, element);
            } else {
                editor.insertBefore(children.get(0), element);
            }
            plan.change(pom.display(), "added " + element);
            return true;
        }
        String current = modelVersion.get().text();
        if (current.equals(MODEL_VERSION)) {
            return true;
        }
        if (!current.equals("4.0.0")) {
            plan.warning(pom.display(), "unexpected modelVersion '" + current + "'; left unchanged");
            return false;
        }
        editor.setTrimmedText(modelVersion.get(), MODEL_VERSION);
        plan.change(pom.display(), "modelVersion " + current + " -> " + MODEL_VERSION);
        return true;
    }

    private static void upgradeNamespace(PomFile pom, XmlEditor editor, RulePlan.Builder plan) {
        Optional<String> namespace = pom.root().attribute("xmlns");
        if (namespace.isPresent() && !namespace.get().equals(NAMESPACE)) {
            editor.setAttribute(pom.root(), "xmlns", NAMESPACE);
            plan.change(pom.display(), "namespace " + namespace.get() + " -> " + NAMESPACE);
        }
    }

    private static void upgradeSchemaLocation(PomFile pom, XmlEditor editor, RulePlan.Builder plan) {
        Optional<XmlAttribute> location = pom.root().attributeNode("xsi:schemaLocation");
        if (location.isEmpty()) {
            return;
        }
        String raw =
                pom.text().substring(location.get().valueStart(), location.get().valueEnd());
        String upgraded = raw.replace("http://maven.apache.org/POM/4.0.0", NAMESPACE)
                .replaceAll(
                        "https?://maven\\.apache\\.org/(?:xsd/maven-4\\.0\\.0|maven-v4_0_0)\\.xsd",
                        "https://maven.apache.org/xsd/maven-4.1.0.xsd");
        if (!upgraded.equals(raw)) {
            editor.replace(location.get().valueStart(), location.get().valueEnd(), upgraded);
            plan.change(pom.display(), "xsi:schemaLocation -> " + SCHEMA_LOCATION);
        }
    }
}
