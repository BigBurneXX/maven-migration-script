package maven4migrate.project;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import maven4migrate.xml.XmlElement;

/**
 * Navigation helpers for the POM structure that most rules need. All methods are pure.
 *
 * <p>Terminology: a "base" is the {@code <project>} element or one of its {@code <profile>} elements, because both
 * can contain {@code build}, {@code dependencies}, {@code properties}, {@code modules} and so on.
 */
public final class Poms {

    /** groupId used for plugins that do not declare one. */
    public static final String DEFAULT_PLUGIN_GROUP = "org.apache.maven.plugins";

    private Poms() {}

    /** The {@code <project>} element followed by all {@code <profile>} elements. */
    public static List<XmlElement> bases(XmlElement project) {
        List<XmlElement> bases = new ArrayList<>();
        bases.add(project);
        project.child("profiles").ifPresent(profiles -> bases.addAll(profiles.children("profile")));
        return bases;
    }

    /**
     * All {@code <plugins>} lists: {@code build/plugins} and {@code build/pluginManagement/plugins} of every base,
     * plus {@code reporting/plugins} if requested.
     */
    public static List<XmlElement> pluginLists(XmlElement project, boolean includeReporting) {
        List<XmlElement> lists = new ArrayList<>();
        for (XmlElement base : bases(project)) {
            base.child("build").ifPresent(build -> {
                build.child("plugins").ifPresent(lists::add);
                build.path("pluginManagement", "plugins").ifPresent(lists::add);
            });
            if (includeReporting) {
                base.path("reporting", "plugins").ifPresent(lists::add);
            }
        }
        return lists;
    }

    /** All {@code <plugin>} elements of {@link #pluginLists}. */
    public static List<XmlElement> plugins(XmlElement project, boolean includeReporting) {
        List<XmlElement> plugins = new ArrayList<>();
        pluginLists(project, includeReporting).forEach(list -> plugins.addAll(list.children("plugin")));
        return plugins;
    }

    /** All plugins with the given key ({@code groupId:artifactId}), without reporting plugins. */
    public static List<XmlElement> plugins(XmlElement project, String key) {
        return plugins(project, false).stream()
                .filter(p -> pluginKey(p).equals(key))
                .toList();
    }

    /** All {@code dependencies} and {@code dependencyManagement/dependencies} lists of every base. */
    public static List<XmlElement> dependencyLists(XmlElement project) {
        List<XmlElement> lists = new ArrayList<>();
        for (XmlElement base : bases(project)) {
            base.child("dependencies").ifPresent(lists::add);
            base.path("dependencyManagement", "dependencies").ifPresent(lists::add);
        }
        return lists;
    }

    /** The plugin-level {@code configuration} and the {@code configuration} of every execution. */
    public static List<XmlElement> configurations(XmlElement plugin) {
        List<XmlElement> configurations = new ArrayList<>();
        plugin.child("configuration").ifPresent(configurations::add);
        plugin.child("executions")
                .ifPresent(executions -> executions
                        .children("execution")
                        .forEach(execution -> execution.child("configuration").ifPresent(configurations::add)));
        return configurations;
    }

    /** All {@code repository}, {@code pluginRepository} and distribution repositories of every base. */
    public static List<XmlElement> repositories(XmlElement project) {
        List<XmlElement> repositories = new ArrayList<>();
        for (XmlElement base : bases(project)) {
            base.child("repositories").ifPresent(r -> repositories.addAll(r.children("repository")));
            base.child("pluginRepositories").ifPresent(r -> repositories.addAll(r.children("pluginRepository")));
            base.child("distributionManagement").ifPresent(dm -> {
                dm.child("repository").ifPresent(repositories::add);
                dm.child("snapshotRepository").ifPresent(repositories::add);
            });
        }
        return repositories;
    }

    /** {@code groupId:artifactId} of a plugin; the groupId defaults to {@value #DEFAULT_PLUGIN_GROUP}. */
    public static String pluginKey(XmlElement plugin) {
        String groupId = plugin.childText("groupId").filter(g -> !g.isEmpty()).orElse(DEFAULT_PLUGIN_GROUP);
        return groupId + ":" + plugin.childText("artifactId").orElse("null");
    }

    /** {@code groupId:artifactId:type:classifier} of a dependency, as Maven uses for uniqueness. */
    public static String dependencyKey(XmlElement dependency) {
        return dependency.childText("groupId").orElse("null") + ":"
                + dependency.childText("artifactId").orElse("null") + ":"
                + dependency.childText("type").orElse("jar") + ":"
                + dependency.childText("classifier").orElse("");
    }

    /** {@code groupId:artifactId} as written in a dependency (groupId may be missing). */
    public static String dependencyCoordinates(XmlElement dependency) {
        return dependency.childText("groupId").orElse("null") + ":"
                + dependency.childText("artifactId").orElse("null");
    }

    /** The text of {@code element} with all whitespace removed, used to detect identical declarations. */
    public static String canonical(String documentText, XmlElement element) {
        return documentText.substring(element.start(), element.end()).replaceAll("\\s+", "");
    }

    /** The parent's relativePath text: empty optional if absent, "" if written as {@code <relativePath/>}. */
    public static Optional<String> relativePath(XmlElement parent) {
        return parent.childText("relativePath");
    }

    /** Whether a relativePath value equals Maven's default ({@code ..} or {@code ../pom.xml}). */
    public static boolean isDefaultRelativePath(String relativePath) {
        String normalized = relativePath.trim().replace('\\', '/');
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized.equals("..") || normalized.equals("../pom.xml");
    }

    /** The {@code modules}/{@code subprojects} entries of the project and all profiles. */
    public static List<String> subprojectEntries(XmlElement project) {
        List<String> entries = new ArrayList<>();
        for (XmlElement base : bases(project)) {
            addEntries(base, "modules", "module", entries);
            addEntries(base, "subprojects", "subproject", entries);
        }
        return entries;
    }

    private static void addEntries(XmlElement base, String listName, String entryName, List<String> entries) {
        base.child(listName)
                .ifPresent(list -> list.children(entryName).stream()
                        .map(XmlElement::text)
                        .filter(text -> !text.isEmpty())
                        .forEach(entries::add));
    }

    /** Whether the POM declares model 4.1.0 (by modelVersion, or by namespace if modelVersion is absent). */
    public static boolean isModel410(XmlElement project) {
        Optional<String> modelVersion = project.childText("modelVersion");
        return modelVersion
                .map("4.1.0"::equals)
                .orElseGet(() -> project.attribute("xmlns")
                        .map("http://maven.apache.org/POM/4.1.0"::equals)
                        .orElse(false));
    }
}
