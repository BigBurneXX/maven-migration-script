package maven4migrate.rules;

import java.util.Optional;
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
 * Removes {@code combine.children} / {@code combine.self} attributes with values Maven 4 does not accept.
 *
 * <p>Why: Maven 4 only accepts {@code combine.children="append|merge"} and
 * {@code combine.self="override|merge|remove"}; Maven 3 silently ignored other values, so removing them keeps the
 * Maven 3 behaviour (the default, merge). Source: mvnup CompatibilityFixStrategy (S11a).
 */
public final class CombineAttributesRule implements Rule {

    private static final RuleInfo INFO = RuleInfo.required(
            "combine-attributes",
            "Remove invalid combine.children / combine.self attribute values",
            "Maven 4 only accepts combine.children=append|merge and combine.self=override|merge|remove; Maven 3"
                    + " ignored other values",
            "S11a (CompatibilityFixStrategy)");

    private static final Set<String> VALID_CHILDREN = Set.of("append", "merge");
    private static final Set<String> VALID_SELF = Set.of("override", "merge", "remove");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        for (PomFile pom : project.poms()) {
            XmlEditor editor = new XmlEditor(pom.document());
            pom.root().descendantsAndSelf().forEach(element -> {
                removeIfInvalid(pom, element, "combine.children", VALID_CHILDREN, "append|merge", editor, plan);
                removeIfInvalid(pom, element, "combine.self", VALID_SELF, "override|merge|remove", editor, plan);
            });
            if (!editor.isEmpty()) {
                plan.pomText(pom, editor.apply());
            }
        }
        return plan.build();
    }

    private static void removeIfInvalid(
            PomFile pom,
            XmlElement element,
            String attribute,
            Set<String> valid,
            String validText,
            XmlEditor editor,
            RulePlan.Builder plan) {
        Optional<String> value = element.attribute(attribute);
        if (value.isPresent() && !valid.contains(value.get())) {
            editor.removeAttribute(element, attribute);
            plan.change(
                    pom.display(),
                    "removed invalid " + attribute + "=\"" + value.get() + "\" from " + element.pathString() + " (only "
                            + validText + " are valid)");
        }
    }
}
