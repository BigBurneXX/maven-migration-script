package maven4migrate.rules.support;

import java.util.LinkedHashMap;
import java.util.Map;
import maven4migrate.engine.RulePlan;
import maven4migrate.project.PomFile;
import maven4migrate.xml.XmlEditor;

/**
 * One {@link XmlEditor} per POM, created on first use. Rules that edit several POMs in one pass use this to collect
 * their edits and then hand all edited texts to the plan with {@link #addTo}.
 */
public final class PomEditors {

    private final Map<PomFile, XmlEditor> editors = new LinkedHashMap<>();

    /** The editor for a POM of the snapshot the rule is working on. */
    public XmlEditor of(PomFile pom) {
        return editors.computeIfAbsent(pom, p -> new XmlEditor(p.document()));
    }

    /** Adds the edited text of every POM that has edits to the plan. */
    public void addTo(RulePlan.Builder plan) {
        editors.forEach((pom, editor) -> {
            if (!editor.isEmpty()) {
                plan.pomText(pom, editor.apply());
            }
        });
    }
}
