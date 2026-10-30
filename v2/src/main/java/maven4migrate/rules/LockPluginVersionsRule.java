package maven4migrate.rules;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RulePlan;
import maven4migrate.project.PomFile;
import maven4migrate.project.PomIndex;
import maven4migrate.project.PomInfo;
import maven4migrate.project.Poms;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.rules.support.Maven4Defaults;
import maven4migrate.rules.support.PomEdits;
import maven4migrate.settings.Settings;
import maven4migrate.xml.XmlEditor;
import maven4migrate.xml.XmlElement;

/**
 * Adds {@code pluginManagement} entries with Maven 4's default versions for the default-lifecycle plugins a project
 * uses but does not lock.
 *
 * <p>Why: Maven 4 warns "Version not locked for default bindings plugins" for every executed plugin whose version
 * comes from the lifecycle bindings (S11r {@code BuilderCommon}); the documentation recommends always locking plugin
 * versions (S4). The versions added are exactly those Maven 4 would use anyway, so the build does not change. This
 * is also why pluginManagement entries are never removed even if they equal Maven 4's defaults.
 *
 * <p>Scope: clean plus the plugins bound to each POM's packaging (S11r), unless a version is declared in the POM or
 * an in-project ancestor ({@code build/plugins} or {@code build/pluginManagement}). The entries go into the top-most
 * POM of the inheritance family. Families with an external parent are skipped (that parent may lock other
 * versions). Optional ({@code --no-plugin-locking}).
 */
public final class LockPluginVersionsRule implements Rule {

    private static final RuleInfo INFO = RuleInfo.optional(
                    "lock-plugin-versions",
                    "Lock Maven 4's default plugin versions in pluginManagement",
                    "Maven 4 warns 'Version not locked for default bindings plugins'; locking the versions Maven 4"
                            + " would use anyway removes the warning without changing the build",
                    "S4 (always specify plugin versions), S11e, S11r (BuilderCommon, lifecycle providers)")
            .withOptOutFlag("--no-plugin-locking");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        for (Map.Entry<PomFile, Set<String>> family :
                missingLocksByFamily(project).entrySet()) {
            PomFile top = family.getKey();
            List<String> entries = new ArrayList<>();
            for (String shortName : family.getValue()) {
                String artifactId = Maven4Defaults.artifactId(shortName);
                String version = Maven4Defaults.PLUGIN_VERSIONS.get(artifactId);
                entries.add("<plugin>\n\t<groupId>" + Poms.DEFAULT_PLUGIN_GROUP + "</groupId>\n\t<artifactId>"
                        + artifactId + "</artifactId>\n\t<version>" + version + "</version>\n</plugin>");
                plan.change(
                        top.display(),
                        "locked " + artifactId + " to " + version
                                + " in <pluginManagement> (the version Maven 4 binds by default)");
            }
            XmlEditor editor = new XmlEditor(top.document());
            PomEdits.addManagedPlugins(editor, top.root(), String.join("\n", entries));
            plan.pomText(top, editor.apply());
        }
        return plan.build();
    }

    /** For each family top: the short names of default plugins some member uses without a locked version. */
    private static Map<PomFile, Set<String>> missingLocksByFamily(ProjectSnapshot project) {
        PomIndex index = project.index();
        Map<PomFile, Set<String>> missing = new LinkedHashMap<>();
        for (PomFile pom : project.poms()) {
            PomInfo top = index.top(pom);
            if (top.externalParent()) {
                continue;
            }
            Set<String> locked = lockedPlugins(index.info(pom));
            for (String shortName : neededPlugins(index.info(pom).packaging())) {
                if (!locked.contains(Poms.DEFAULT_PLUGIN_GROUP + ":" + Maven4Defaults.artifactId(shortName))) {
                    missing.computeIfAbsent(
                                    top.pom(),
                                    k -> new TreeSet<>(
                                            Comparator.comparingInt(Maven4Defaults.LIFECYCLE_ORDER::indexOf)))
                            .add(shortName);
                }
            }
        }
        return missing;
    }

    private static Set<String> neededPlugins(String packaging) {
        Set<String> needed = new LinkedHashSet<>();
        needed.add("clean");
        needed.addAll(Maven4Defaults.PACKAGING_PLUGINS.getOrDefault(packaging, List.of()));
        return needed;
    }

    /** Plugin keys with a declared version in the POM or an in-project ancestor (not in profiles). */
    private static Set<String> lockedPlugins(PomInfo pom) {
        Set<String> locked = new HashSet<>();
        for (PomInfo info = pom; info != null; info = info.parent()) {
            Optional<XmlElement> build = info.pom().root().child("build");
            List<Optional<XmlElement>> lists = List.of(
                    build.flatMap(b -> b.child("plugins")), build.flatMap(b -> b.path("pluginManagement", "plugins")));
            for (Optional<XmlElement> list : lists) {
                list.ifPresent(plugins -> plugins.children("plugin").stream()
                        .filter(p ->
                                p.childText("version").map(v -> !v.isEmpty()).orElse(false))
                        .forEach(p -> locked.add(Poms.pluginKey(p))));
            }
        }
        return locked;
    }
}
