package maven4migrate.rules;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RulePlan;
import maven4migrate.project.PomFile;
import maven4migrate.project.PomIndex;
import maven4migrate.project.PomInfo;
import maven4migrate.project.Poms;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.rules.support.Expressions;
import maven4migrate.rules.support.Maven4Defaults;
import maven4migrate.rules.support.PomEditors;
import maven4migrate.settings.Settings;
import maven4migrate.util.Nullable;
import maven4migrate.version.MavenVersion;
import maven4migrate.xml.XmlElement;

/**
 * Raises plugin versions that do not work with Maven 4, and (unless {@code --minimal-plugin-upgrades}) lifecycle
 * plugins to the versions Maven 4 binds by default.
 *
 * <p>Sources: the minimum versions and reasons are mvnup's {@code PluginUpgradeStrategy} table (S11a); the defaults
 * are Maven 4.0.0-rc-7's lifecycle versions (S11e, {@link Maven4Defaults}).
 *
 * <p>Behaviour: literal versions are raised in place; {@code ${property}} versions raise the property where it is
 * defined (project POM chain). A 4.0.0 pre-release ({@code 4.0.0-beta-1}) is replaced by the plugin's latest
 * pre-release if it has one, else by the stable target (pre-releases were built against a different Maven 4 API).
 * Plugins without a version are left alone. Skipped with a warning: maven-shade-plugin with custom transformers,
 * quarkus-maven-plugin with a Quarkus platform older than 3 (or unknown), plugins needing a newer Java than
 * {@code --java-version}. The unmaintained {@code org.scala-tools:maven-scala-plugin} is replaced.
 */
public final class PluginUpgradesRule implements Rule {

    private static final RuleInfo INFO = RuleInfo.required(
            "plugin-upgrades",
            "Upgrade plugins to Maven 4 compatible versions (and Maven 4 defaults)",
            "Older plugin versions fail under Maven 4; Maven 4 binds newer default versions of lifecycle plugins",
            "S11a (PluginUpgradeStrategy), S11e (maven-core lifecycle.* versions)");

    private static final String DEFAULT_VERSION_REASON = "default version bound by Maven 4";
    private static final String COMPATIBILITY = "Maven 4 compatibility";
    private static final String NEW_API = "pre-release versions were compiled against a different Maven 4 API";

    /**
     * A version requirement.
     *
     * @param version the version to raise to
     * @param preRelease latest 4.x pre-release of the plugin, or null if it has none
     * @param reason why (shown in the log)
     * @param minJdk Java release the plugin version needs at build time, 0 if none
     */
    private record Target(String version, @Nullable String preRelease, String reason, int minJdk) {}

    /** mvnup PluginUpgradeStrategy.PLUGIN_UPGRADES (Maven 4.0.0-rc-7), keyed by groupId:artifactId. */
    private static final Map<String, Target> MINIMUM_VERSIONS = createMinimumVersions();

    private static final String EXTRA_ENFORCER_RULES = "org.codehaus.mojo:extra-enforcer-rules";
    private static final Target EXTRA_ENFORCER_RULES_TARGET =
            new Target("1.4", null, "older versions use an API removed in Maven 4", 0);
    private static final String OLD_SCALA_PLUGIN = "org.scala-tools:maven-scala-plugin";

    private static Map<String, Target> createMinimumVersions() {
        Map<String, Target> m = new LinkedHashMap<>();
        m.put(
                "org.apache.maven.plugins:maven-compiler-plugin",
                new Target(
                        "3.11.0",
                        "4.0.0-beta-4",
                        "versions before 3.11 cannot find ErrorProne under Maven 4 classloading",
                        0));
        m.put("org.codehaus.mojo:exec-maven-plugin", new Target("3.5.0", null, COMPATIBILITY, 0));
        m.put("org.apache.maven.plugins:maven-enforcer-plugin", new Target("3.5.0", null, COMPATIBILITY, 0));
        m.put("org.codehaus.mojo:flatten-maven-plugin", new Target("1.2.7", null, COMPATIBILITY, 0));
        m.put("org.apache.maven.plugins:maven-shade-plugin", new Target("3.5.0", null, COMPATIBILITY, 0));
        m.put("org.apache.maven.plugins:maven-remote-resources-plugin", new Target("3.0.0", null, COMPATIBILITY, 0));
        m.put("org.apache.maven.plugins:maven-surefire-plugin", new Target("3.5.2", null, COMPATIBILITY, 0));
        m.put("org.apache.maven.plugins:maven-failsafe-plugin", new Target("3.5.2", null, COMPATIBILITY, 0));
        m.put("org.apache.maven.plugins:maven-surefire-report-plugin", new Target("3.5.2", null, COMPATIBILITY, 0));
        m.put(
                "net.alchim31.maven:scala-maven-plugin",
                new Target("4.9.5", null, "older versions mutate immutable Maven 4 API lists", 0));
        m.put("org.apache.maven.plugins:maven-resources-plugin", new Target("3.3.1", null, COMPATIBILITY, 0));
        m.put("org.apache.maven.plugins:maven-jar-plugin", new Target("3.4.1", "4.0.0-beta-1", NEW_API, 0));
        m.put("org.apache.maven.plugins:maven-install-plugin", new Target("3.1.4", "4.0.0-beta-2", NEW_API, 0));
        m.put("org.apache.maven.plugins:maven-deploy-plugin", new Target("3.1.4", "4.0.0-beta-2", NEW_API, 0));
        m.put("org.apache.maven.plugins:maven-clean-plugin", new Target("3.5.0", "4.0.0-beta-2", NEW_API, 0));
        m.put(
                "org.codehaus.mojo:jaxb2-maven-plugin",
                new Target("3.2.0", null, "older versions depend on a parent POM that Maven 4 rejects", 0));
        m.put("io.quarkus:quarkus-maven-plugin", new Target("3.26.0", null, COMPATIBILITY, 0));
        m.put("io.quarkus.platform:quarkus-maven-plugin", new Target("3.26.0", null, COMPATIBILITY, 0));
        m.put(
                "org.codehaus.gmavenplus:gmavenplus-plugin",
                new Target("4.2.0", null, "older versions mutate immutable Maven 4 API lists", 0));
        m.put(
                "org.apache.maven.plugins:maven-war-plugin",
                new Target("3.4.0", null, "older versions use reflection blocked on JDK 17+", 0));
        m.put(
                "org.apache.maven.plugins:maven-ear-plugin",
                new Target("3.4.0", null, "older versions use reflection blocked on JDK 17+", 0));
        m.put(
                "org.apache.felix:maven-bundle-plugin",
                new Target("5.1.1", null, "older bndlib throws ConcurrentModificationException on JDK 17+", 0));
        m.put(
                "biz.aQute.bnd:bnd-maven-plugin",
                new Target("5.1.0", null, "older versions throw ConcurrentModificationException on JDK 17+", 0));
        m.put("org.apache.maven.plugins:maven-checkstyle-plugin", new Target("3.6.0", null, COMPATIBILITY, 21));
        m.put(
                "org.apache.maven.plugins:maven-toolchains-plugin",
                new Target("3.2.0", null, "older versions lack the select-jdk-toolchain goal", 0));
        return Collections.unmodifiableMap(m);
    }

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        Map<String, Target> targets = targets(settings.minimalPluginUpgrades());
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        PomEditors editors = new PomEditors();
        Set<XmlElement> done = Collections.newSetFromMap(new IdentityHashMap<>());
        for (PomFile pom : project.poms()) {
            for (XmlElement plugin : Poms.plugins(pom.root(), true)) {
                if (Poms.pluginKey(plugin).equals(OLD_SCALA_PLUGIN)) {
                    replaceScalaPlugin(pom, plugin, editors, plan);
                    continue;
                }
                upgradeEnforcerDependencies(project, pom, plugin, editors, done, plan);
                Target target = targets.get(Poms.pluginKey(plugin));
                Optional<XmlElement> version = plugin.child("version");
                if (target != null && version.isPresent() && canUpgrade(project, pom, plugin, target, settings, plan)) {
                    upgrade(project, pom, version.get(), Poms.pluginKey(plugin), target, editors, done, plan);
                }
            }
        }
        editors.addTo(plan);
        reportExternalParent(project, plan);
        return plan.build();
    }

    /** The minimum versions, raised to Maven 4's default versions unless only minimal upgrades are wanted. */
    private static Map<String, Target> targets(boolean minimal) {
        Map<String, Target> targets = new LinkedHashMap<>(MINIMUM_VERSIONS);
        if (minimal) {
            return targets;
        }
        for (Map.Entry<String, String> entry : Maven4Defaults.PLUGIN_VERSIONS.entrySet()) {
            String key = Poms.DEFAULT_PLUGIN_GROUP + ":" + entry.getKey();
            Target minimum = targets.get(key);
            if (minimum == null) {
                targets.put(key, new Target(entry.getValue(), null, DEFAULT_VERSION_REASON, 0));
            } else if (MavenVersion.compare(entry.getValue(), minimum.version()) > 0) {
                targets.put(
                        key,
                        new Target(entry.getValue(), minimum.preRelease(), DEFAULT_VERSION_REASON, minimum.minJdk()));
            }
        }
        return targets;
    }

    /** Checks the plugin-specific reasons not to upgrade; reports them. */
    private static boolean canUpgrade(
            ProjectSnapshot project,
            PomFile pom,
            XmlElement plugin,
            Target target,
            Settings settings,
            RulePlan.Builder plan) {
        String key = Poms.pluginKey(plugin);
        if (key.endsWith(":maven-shade-plugin")) {
            List<String> custom = customShadeTransformers(plugin);
            if (!custom.isEmpty()) {
                plan.warning(
                        pom.display(),
                        "maven-shade-plugin was not upgraded because it uses custom transformers " + custom
                                + "; upgrade it to >= " + target.version() + " manually");
                return false;
            }
        }
        if (key.endsWith(":quarkus-maven-plugin")) {
            Optional<String> platform = quarkusPlatformVersion(project.index(), pom);
            boolean supported = platform.filter(v -> !v.contains("${"))
                    .flatMap(v -> Expressions.javaLevel(v.split("\\.", -1)[0]))
                    .map(major -> major >= 3)
                    .orElse(false);
            if (!supported) {
                plan.warning(
                        pom.display(),
                        key + " was not upgraded: the Quarkus platform version (" + platform.orElse("not found")
                                + ") is unknown or older than 3.x; upgrade Quarkus manually");
                return false;
            }
        }
        if (target.minJdk() > settings.javaVersion()) {
            plan.warning(
                    pom.display(),
                    key + " needs version >= " + target.version() + " for Maven 4, which requires" + " Java "
                            + target.minJdk() + "; not upgraded for --java-version " + settings.javaVersion());
            return false;
        }
        return true;
    }

    /** Raises a literal version in place or the property it references. */
    private static void upgrade(
            ProjectSnapshot project,
            PomFile pom,
            XmlElement version,
            String key,
            Target target,
            PomEditors editors,
            Set<XmlElement> done,
            RulePlan.Builder plan) {
        String value = version.text();
        Optional<String> property = Expressions.singlePropertyReference(value);
        if (property.isPresent()) {
            upgradeProperty(project, pom, property.get(), key, target, editors, done, plan);
            return;
        }
        if (value.contains("${") || done.contains(version)) {
            return;
        }
        Optional<String> upgraded = upgradedVersion(value, target);
        if (upgraded.isPresent()) {
            done.add(version);
            editors.of(pom).setTrimmedText(version, upgraded.get());
            String verb = value.startsWith("4.0.0-") ? "replaced pre-release " : "upgraded ";
            plan.change(
                    pom.display(), verb + key + " " + value + " with " + upgraded.get() + " (" + target.reason() + ")");
        }
    }

    private static void upgradeProperty(
            ProjectSnapshot project,
            PomFile pom,
            String property,
            String key,
            Target target,
            PomEditors editors,
            Set<XmlElement> done,
            RulePlan.Builder plan) {
        PomIndex index = project.index();
        Optional<XmlElement> definition = index.propertyElement(pom, property);
        Optional<PomInfo> owner = index.definingPom(pom, property);
        if (definition.isEmpty() || owner.isEmpty()) {
            if (!index.userProperties().containsKey(property)) {
                plan.warning(
                        pom.display(),
                        "version of " + key + " is " + Expressions.reference(property)
                                + ", which is not defined in this project; make sure it is >= " + target.version());
            }
            return;
        }
        if (done.contains(definition.get())) {
            return;
        }
        String current = definition.get().text();
        Optional<String> upgraded = current.contains("${") ? Optional.empty() : upgradedVersion(current, target);
        if (upgraded.isPresent()) {
            done.add(definition.get());
            editors.of(owner.get().pom()).setTrimmedText(definition.get(), upgraded.get());
            plan.change(
                    owner.get().pom().display(),
                    "set property " + property + " (version of " + key + ") from " + current + " to " + upgraded.get()
                            + " (" + target.reason() + ")");
        }
    }

    /** The version to use instead of {@code current}, or empty if it is fine. */
    private static Optional<String> upgradedVersion(String current, Target target) {
        if (current.startsWith("4.0.0-")) {
            if (target.preRelease() == null) {
                return Optional.of(target.version());
            }
            return MavenVersion.isLower(current, target.preRelease())
                    ? Optional.of(target.preRelease())
                    : Optional.empty();
        }
        return MavenVersion.isLower(current, target.version()) ? Optional.of(target.version()) : Optional.empty();
    }

    private static void replaceScalaPlugin(PomFile pom, XmlElement plugin, PomEditors editors, RulePlan.Builder plan) {
        plugin.child("groupId").ifPresent(e -> editors.of(pom).setTrimmedText(e, "net.alchim31.maven"));
        plugin.child("artifactId").ifPresent(e -> editors.of(pom).setTrimmedText(e, "scala-maven-plugin"));
        Optional<XmlElement> version = plugin.child("version");
        version.ifPresent(e -> editors.of(pom).setTrimmedText(e, "4.9.5"));
        plan.change(
                pom.display(),
                "replaced unmaintained " + OLD_SCALA_PLUGIN + " with net.alchim31.maven:scala-maven-plugin"
                        + (version.isPresent() ? ":4.9.5" : ""));
    }

    /** extra-enforcer-rules below 1.4 inside maven-enforcer-plugin. */
    private static void upgradeEnforcerDependencies(
            ProjectSnapshot project,
            PomFile pom,
            XmlElement plugin,
            PomEditors editors,
            Set<XmlElement> done,
            RulePlan.Builder plan) {
        if (!Poms.pluginKey(plugin).equals("org.apache.maven.plugins:maven-enforcer-plugin")) {
            return;
        }
        List<XmlElement> dependencies =
                plugin.child("dependencies").map(d -> d.children("dependency")).orElse(List.of());
        for (XmlElement dependency : dependencies) {
            Optional<XmlElement> version = dependency.child("version");
            if (Poms.dependencyCoordinates(dependency).equals(EXTRA_ENFORCER_RULES) && version.isPresent()) {
                upgrade(
                        project,
                        pom,
                        version.get(),
                        EXTRA_ENFORCER_RULES,
                        EXTRA_ENFORCER_RULES_TARGET,
                        editors,
                        done,
                        plan);
            }
        }
    }

    private static List<String> customShadeTransformers(XmlElement plugin) {
        List<String> custom = new ArrayList<>();
        plugin.descendantsAndSelf()
                .filter(e -> e.name().equals("transformer"))
                .forEach(e -> e.attribute("implementation")
                        .filter(impl -> !impl.startsWith("org.apache.maven.plugins.shade.resource."))
                        .ifPresent(custom::add));
        return custom;
    }

    /** The version of a Quarkus BOM managed in the POM or its in-project ancestors. */
    private static Optional<String> quarkusPlatformVersion(PomIndex index, PomFile pom) {
        for (PomInfo info = index.info(pom); info != null; info = info.parent()) {
            for (XmlElement list : Poms.dependencyLists(info.pom().root())) {
                for (XmlElement dependency : list.children("dependency")) {
                    if (isQuarkusBom(dependency)) {
                        PomFile owner = info.pom();
                        return dependency.childText("version").map(v -> index.resolve(owner, v));
                    }
                }
            }
        }
        return Optional.empty();
    }

    private static boolean isQuarkusBom(XmlElement dependency) {
        String groupId = dependency.childText("groupId").orElse("");
        String artifactId = dependency.childText("artifactId").orElse("");
        return (groupId.equals("io.quarkus") || groupId.equals("io.quarkus.platform"))
                && artifactId.startsWith("quarkus")
                && artifactId.endsWith("bom");
    }

    private static void reportExternalParent(ProjectSnapshot project, RulePlan.Builder plan) {
        PomFile root = project.rootPom();
        if (!project.index().info(root).externalParent()) {
            return;
        }
        XmlElement parent = root.root().child("parent").orElseThrow();
        plan.info(
                root.display(),
                "plugin versions managed by the external parent "
                        + parent.childText("groupId").orElse("null") + ":"
                        + parent.childText("artifactId").orElse("null") + ":"
                        + parent.childText("version").orElse("null")
                        + " were not checked; run `mvnup check --plugins` with"
                        + " Maven 4 to analyse the effective POM");
    }
}
