package maven4migrate.rules.support;

import java.util.List;
import java.util.Map;

/**
 * Facts about the target Maven version that more than one rule needs. Values are for Maven 4.0.0-rc-7.
 *
 * <p>Source: S11e ({@code impl/maven-core/pom.xml}, {@code lifecycle.*} properties) and S11r
 * ({@code *LifecycleMappingProvider}). When the default {@code --maven-version} changes, check these values.
 */
public final class Maven4Defaults {

    /** Plugin versions that Maven 4.0.0-rc-7 binds to its lifecycles by default, keyed by artifactId. */
    public static final Map<String, String> PLUGIN_VERSIONS = Map.ofEntries(
            Map.entry("maven-clean-plugin", "3.5.0"),
            Map.entry("maven-compiler-plugin", "3.16.0"),
            Map.entry("maven-deploy-plugin", "3.2.0"),
            Map.entry("maven-ear-plugin", "3.4.0"),
            Map.entry("maven-ejb-plugin", "3.3.0"),
            Map.entry("maven-install-plugin", "3.2.0"),
            Map.entry("maven-jar-plugin", "3.5.1"),
            Map.entry("maven-plugin-plugin", "3.16.0"),
            Map.entry("maven-rar-plugin", "3.1.0"),
            Map.entry("maven-resources-plugin", "3.5.0"),
            Map.entry("maven-site-plugin", "3.22.0"),
            Map.entry("maven-surefire-plugin", "3.6.0"),
            Map.entry("maven-war-plugin", "3.5.1"));

    /** Short names of the plugins bound to the default lifecycle, per packaging (clean is bound for all). */
    public static final Map<String, List<String>> PACKAGING_PLUGINS = Map.of(
            "pom", List.of("install", "deploy"),
            "bom", List.of("install", "deploy"),
            "jar", List.of("resources", "compiler", "surefire", "jar", "install", "deploy"),
            "war", List.of("resources", "compiler", "surefire", "war", "install", "deploy"),
            "ear", List.of("resources", "ear", "install", "deploy"),
            "ejb", List.of("resources", "compiler", "surefire", "ejb", "install", "deploy"),
            "rar", List.of("resources", "compiler", "surefire", "rar", "install", "deploy"),
            "maven-plugin", List.of("resources", "compiler", "surefire", "jar", "plugin", "install", "deploy"));

    /** Short plugin names in lifecycle order, used to sort generated pluginManagement entries. */
    public static final List<String> LIFECYCLE_ORDER = List.of(
            "clean",
            "resources",
            "compiler",
            "surefire",
            "jar",
            "war",
            "ear",
            "ejb",
            "rar",
            "plugin",
            "install",
            "deploy");

    private Maven4Defaults() {}

    /** The artifactId of a lifecycle plugin given its short name, e.g. {@code clean -> maven-clean-plugin}. */
    public static String artifactId(String shortName) {
        return "maven-" + shortName + "-plugin";
    }
}
