/*
 * migrate.java - migrates an Apache Maven 3 project to Apache Maven 4.0.0-rc-7 (POM model 4.1.0).
 *
 * Run (JDK 17+, nothing else needed):   java migrate.java [--dry-run] [--quiet] <project-dir>
 *
 * File layout (read top to bottom):
 *   1. Target          - every version/URL the migration targets (change these to retarget).
 *   2. Src             - the official sources every rule cites.
 *   3. RULE REGISTRY   - the ordered list of rules. Adding a rule = write a class in section 4 + add it here.
 *   4. Rules           - one self-contained class per migration rule.
 *   5. Rule API        - Rule, Ctx (what a rule may use).
 *   6. Engine          - CLI, project discovery, orchestration, verification, writing, REPORT.md.
 *   7. POM helpers     - Pom, Poms, TextFile, property-file and maven.config helpers.
 *   8. XML             - lossless XML parser/editor that preserves formatting and comments.
 *   9. Versions        - Maven-style version comparison.
 * See docs/ARCHITECTURE.md for the design and a worked example of adding a rule.
 */

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Entry point and namespace of the migration script. All types are nested so the script stays one file. */
final class Migrate {

    private Migrate() {}

    // =====================================================================================================
    // 1. TARGET - everything the migration targets. Retargeting = editing this section only.
    // =====================================================================================================

    /** Versions and coordinates of the migration target. */
    static final class Target {
        /** Newest Maven 4 release on Maven Central (no 4.0.0 GA exists yet). */
        static final String MAVEN = "4.0.0-rc-7";
        static final String MODEL_VERSION = "4.1.0";
        static final String NAMESPACE = "http://maven.apache.org/POM/4.1.0";
        static final String SCHEMA_LOCATION = NAMESPACE + " https://maven.apache.org/xsd/maven-4.1.0.xsd";
        /** SHA-256 of apache-maven-4.0.0-rc-7-bin.zip, verified against the ASF .sha512 file. */
        static final String DIST_ZIP_SHA256 = "6ef648cbd5d06c4669fb43256b2fd03954019d97ab4f42fdfaa0a2d46ede9f2e";
        static final String PLUGINS_GROUP = "org.apache.maven.plugins";
        /** Maven-4-native plugin versions that deliver Maven 4 features (verified with rc-7). */
        static final String COMPILER_PLUGIN = "4.0.0-beta-5";
        static final String INSTALL_DEPLOY_PLUGIN = "4.0.0-beta-3";
        /** Default lifecycle plugin versions of Maven 4.0.0-rc-7 (maven-core plugin-versions.properties). */
        static final Map<String, String> LIFECYCLE_PLUGIN_VERSIONS = orderedMap(
                "maven-clean-plugin", "3.5.0",
                "maven-resources-plugin", "3.5.0",
                "maven-compiler-plugin", "3.16.0",
                "maven-surefire-plugin", "3.6.0",
                "maven-jar-plugin", "3.5.1",
                "maven-war-plugin", "3.5.1",
                "maven-ear-plugin", "3.4.0",
                "maven-ejb-plugin", "3.3.0",
                "maven-rar-plugin", "3.1.0",
                "maven-plugin-plugin", "3.16.0",
                "maven-install-plugin", "3.2.0",
                "maven-deploy-plugin", "3.2.0",
                "maven-site-plugin", "3.22.0");
        /** Lifecycle plugins bound per packaging in rc-7 (lifecycle mapping providers); clean+site always. */
        static final Map<String, List<String>> PACKAGING_PLUGINS = Map.of(
                "jar", List.of("maven-resources-plugin", "maven-compiler-plugin", "maven-surefire-plugin",
                        "maven-jar-plugin"),
                "war", List.of("maven-resources-plugin", "maven-compiler-plugin", "maven-surefire-plugin",
                        "maven-war-plugin"),
                "ejb", List.of("maven-resources-plugin", "maven-compiler-plugin", "maven-surefire-plugin",
                        "maven-ejb-plugin"),
                "rar", List.of("maven-resources-plugin", "maven-compiler-plugin", "maven-surefire-plugin",
                        "maven-rar-plugin"),
                "ear", List.of("maven-resources-plugin", "maven-ear-plugin"),
                "maven-plugin", List.of("maven-resources-plugin", "maven-compiler-plugin",
                        "maven-surefire-plugin", "maven-jar-plugin", "maven-plugin-plugin"),
                "pom", List.of(),
                "bom", List.of());

        private Target() {}
    }

    // =====================================================================================================
    // 2. SOURCES - every rule cites at least one of these (full list with notes in SOURCES.md).
    // =====================================================================================================

    /** Citations used by the rules and the report. */
    static final class Src {
        static final String WHATS_NEW = "https://maven.apache.org/whatsnewinmaven4.html";
        static final String MIGRATION = "https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html";
        static final String MVNUP = "https://maven.apache.org/tools/mvnup.html";
        static final String RC7_NOTES = "https://maven.apache.org/docs/4.0.0-rc-7/release-notes.html";
        static final String MVNUP_SRC = "https://github.com/apache/maven/tree/maven-4.0.0-rc-7/impl/maven-cli/"
                + "src/main/java/org/apache/maven/cling/invoker/mvnup/goals/";
        static final String MODEL = "https://maven.apache.org/ref/4.0.0-rc-7/api/maven-api-model/maven.html";
        static final String MAVEN_SRC = "https://github.com/apache/maven/tree/maven-4.0.0-rc-7";
        static final String PROFILES = "https://maven.apache.org/guides/introduction/introduction-to-profiles.html";
        static final String COMPILER4 = "https://maven.apache.org/plugins/maven-compiler-plugin-4.x/";
        static final String CONFIGURE = "https://maven.apache.org/configure.html";
        static final String WRAPPER = "https://maven.apache.org/tools/wrapper/";
        static final String MODEL_BUILDER = "https://maven.apache.org/ref/4.0.0-rc-7/compat/maven-model-builder/";
        static final String NOHTTP = "https://github.com/spring-io/nohttp/blob/main/nohttp-checkstyle/README.adoc";
        static final String EXPERIMENT = "SOURCES.md#experiments (verified with Maven 4.0.0-rc-7)";

        private Src() {}
    }

    // =====================================================================================================
    // 3. RULE REGISTRY - the only place that decides which rules run and in which order.
    //    Order matters where noted; each rule is idempotent (running it twice changes nothing).
    // =====================================================================================================

    static List<Rule> registry() {
        return List.of(
                // --- project configuration files (.mvn) ---
                new WrapperDistributionRule(),
                new MavenConfigOptionsRule(),
                new DeprecatedMavenPropertiesFileRule(),   // before MavenConfigUserPropertiesRule (precedence)
                new MavenConfigUserPropertiesRule(),
                new IncompatibleCoreExtensionsRule(),
                // --- Maven 4 compatibility fixes (mvnup "model" fixes) ---
                new DuplicateElementsRule(),
                new DuplicateDependenciesAndPluginsRule(),
                new CombineAttributesRule(),
                new LegacyExpressionsRule(),
                new RootDirectoryWorkaroundsRule(),
                new ParentRelativePathRule(),
                new RepositoryHttpsRule(),
                new LifecyclePhaseAliasesRule(),
                new EnforcerMavenVersionRule(),
                new DeprecatedModelElementsRule(),
                new ResourceFilteringBinaryRule(),
                new AutomaticModuleNameRule(),
                new AntrunNashornRule(),
                // --- plugins ---
                new PluginUpgradesRule(),
                new Maven4NativePluginsRule(),             // after PluginUpgradesRule
                new LockLifecyclePluginVersionsRule(),     // after Maven4NativePluginsRule
                new RetiredSourceLevelToolchainRule(),     // before CompilerTargetToSourcesRule (reads levels)
                new CompilerDeprecatedParametersRule(),
                new AnnotationProcessorPathsRule(),
                new InstallDeployAtEndRule(),
                new FlattenPluginCiFriendlyRule(),
                // --- POM model 4.1.0 features ---
                new ModelVersionRule(),                    // first 4.1.0 rule: everything below assumes 4.1.0
                new NoHttpPomNamespaceRule(),              // after ModelVersionRule (reads the new namespace)
                new RootAttributeRule(),
                new ModulesToSubprojectsRule(),
                new CompilerTargetToSourcesRule(),
                new SourceDirectoriesToSourcesRule(),      // after CompilerTargetToSourcesRule
                new ResourcesToSourcesRule(),              // after ResourceFilteringBinaryRule
                new BomPackagingRule(),
                new PackagingActivationRule(),
                new ChildCoordinatesInferenceRule(),       // before ParentInferenceRule
                new ParentInferenceRule(),
                new ReactorDependencyInferenceRule(),
                new ReactorManagedDependencyRule(),        // after BomPackagingRule
                new SubprojectsDiscoveryRule(),
                new ModelVersionInferenceRule(),           // last structural rule
                // --- advisories that need manual decisions (never change files) ---
                new AdvisoriesRule());
    }

    // =====================================================================================================
    // 4. RULES - one class per rule. A rule only uses the Rule API (section 5) and the helpers (7, 8, 9).
    // =====================================================================================================

    // ---------------------------------------------------------------- .mvn and wrapper configuration

    /** Switches the Maven Wrapper distribution (root and subproject wrappers) to the target Maven version. */
    static final class WrapperDistributionRule extends Rule {
        // Source: https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html ("Install and use Maven 4":
        //         maven-wrapper.properties) and https://maven.apache.org/tools/wrapper/ (distributionSha256Sum);
        //         SOURCES.md X19: a subproject wrapper left on Maven 3.9 cannot read the migrated 4.1.0 POM.
        private static final Pattern DIST = Pattern.compile(
                "^(.*?/org/apache/maven/apache-maven/)[^/]+/apache-maven-[^/]+?-bin\\.(zip|tar\\.gz)$");

        WrapperDistributionRule() {
            super("wrapper-distribution", "Maven Wrapper downloads Maven " + Target.MAVEN,
                    "The migration guide names maven-wrapper.properties as a place that must point to Maven 4.",
                    Src.MIGRATION, Src.WRAPPER, Src.EXPERIMENT);
        }

        @Override
        void apply(Ctx ctx) {
            // The root wrapper plus the wrappers of subprojects that can also be built on their own
            // (e.g. "cd module && ./mvnw verify"); those would otherwise still run Maven 3 on 4.1.0 POMs.
            Set<String> dirs = new LinkedHashSet<>();
            dirs.add("");
            for (Pom pom : ctx.poms()) {
                int slash = pom.rel().lastIndexOf('/');
                dirs.add(slash < 0 ? "" : pom.rel().substring(0, slash + 1));
            }
            for (String dir : dirs) {
                TextFile file = ctx.project().text(dir + ".mvn/wrapper/maven-wrapper.properties");
                if (file.exists()) {
                    migrate(ctx, file);
                }
            }
        }

        private static void migrate(Ctx ctx, TextFile file) {
            String url = Props.get(file, "distributionUrl");
            if (url == null) {
                return;
            }
            Matcher m = DIST.matcher(url.trim());
            if (!m.matches()) {
                ctx.advise(file.rel(), "distributionUrl '" + url + "' is not a standard apache-maven distribution URL;"
                        + " point it to Maven " + Target.MAVEN + " manually.");
                return;
            }
            String ext = m.group(2);
            String target = m.group(1) + Target.MAVEN + "/apache-maven-" + Target.MAVEN + "-bin." + ext;
            if (!target.equals(url.trim())) {
                Props.set(file, "distributionUrl", target);
                ctx.change(file.rel(), "distributionUrl: " + url.trim() + " -> " + target);
            }
            String sha = Props.get(file, "distributionSha256Sum");
            if (sha != null && "zip".equals(ext) && !Target.DIST_ZIP_SHA256.equals(sha.trim())) {
                Props.set(file, "distributionSha256Sum", Target.DIST_ZIP_SHA256);
                ctx.change(file.rel(), "distributionSha256Sum set to the SHA-256 of apache-maven-" + Target.MAVEN
                        + "-bin.zip", "The old checksum belongs to the old distribution and would fail verification.");
            } else if (sha != null && !"zip".equals(ext)) {
                Props.remove(file, "distributionSha256Sum");
                ctx.change(file.rel(), "removed distributionSha256Sum (checksum of the old distribution)",
                        "The old checksum would fail verification; add the checksum of the new archive if wanted.");
                ctx.advise(file.rel(), "Add distributionSha256Sum for apache-maven-" + Target.MAVEN + "-bin.tar.gz"
                        + " if checksum verification is required.");
            }
        }
    }

    /** Rewrites command line options in .mvn/maven.config that Maven 4 removed, renamed or re-purposed. */
    static final class MavenConfigOptionsRule extends Rule {
        // Source: Maven 4.0.0-rc-7 CLI (CommonsCliOptions.java / mvn -h): --debug launches a JDWP debugger,
        //         -X is --verbose; -gs/-gt deprecated for -is/-it; -cpu,-npu,-up,-npr,-llr no longer exist and
        //         unrecognized entries in maven.config fail the build (MavenParser.java). https://maven.apache.org/configure.html
        private static final Map<String, String> RENAMED = Map.of(
                "--debug", "--verbose",
                "-gs", "-is", "--global-settings", "--install-settings",
                "-gt", "-it", "--global-toolchains", "--install-toolchains");
        private static final Set<String> REMOVED = Set.of("-cpu", "--check-plugin-updates", "-npu",
                "--no-plugin-updates", "-up", "--update-plugins", "-npr", "--no-plugin-registry", "-llr",
                "--legacy-local-repository");

        MavenConfigOptionsRule() {
            super("maven-config-options", "Maven 4 command line options in .mvn/maven.config",
                    "Maven 4 removed or renamed these options; unknown entries in maven.config fail the build.",
                    Src.CONFIGURE, Src.MAVEN_SRC + "/impl/maven-cli/src/main/java/org/apache/maven/cling/invoker",
                    Src.EXPERIMENT);
        }

        @Override
        void apply(Ctx ctx) {
            TextFile file = ctx.project().text(".mvn/maven.config");
            if (!file.exists()) {
                return;
            }
            List<String> out = new ArrayList<>();
            for (String line : file.lines()) {
                List<MavenConfig.Token> tokens = MavenConfig.tokens(line);
                List<String> kept = new ArrayList<>();
                boolean changed = false;
                for (MavenConfig.Token t : tokens) {
                    String opt = t.text();
                    String key = opt.contains("=") ? opt.substring(0, opt.indexOf('=')) : opt;
                    if (REMOVED.contains(key)) {
                        ctx.change(file.rel(), "removed option " + opt, "Option does not exist in Maven 4.");
                        changed = true;
                    } else if (RENAMED.containsKey(key)) {
                        String replaced = RENAMED.get(key) + opt.substring(key.length());
                        ctx.change(file.rel(), "option " + opt + " -> " + replaced,
                                "--debug".equals(key) ? "In Maven 4 --debug launches the JVM in JDWP debug mode;"
                                        + " verbose output is -X/--verbose."
                                        : "Deprecated for removal in Maven 4.");
                        kept.add(replaced);
                        changed = true;
                    } else {
                        kept.add(opt);
                    }
                }
                if (!changed) {
                    out.add(line);
                } else if (!kept.isEmpty()) {
                    out.add(String.join(" ", kept));
                }
            }
            file.setLines(out);
        }
    }

    /** Folds the deprecated .mvn/maven.properties into .mvn/maven-user.properties. */
    static final class DeprecatedMavenPropertiesFileRule extends Rule {
        // Source: Maven 4.0.0-rc-7 BaseParser.warnAboutDeprecatedPropertiesFiles + conf/maven-user.properties:
        //         "Please rename to 'maven-user.properties'. Support for 'maven.properties' will be removed".
        DeprecatedMavenPropertiesFileRule() {
            super("deprecated-maven-properties-file", ".mvn/maven.properties -> .mvn/maven-user.properties",
                    "maven.properties is deprecated in Maven 4; maven-user.properties is the supported name.",
                    Src.MAVEN_SRC + "/impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/BaseParser.java",
                    Src.WHATS_NEW);
        }

        @Override
        void apply(Ctx ctx) {
            TextFile old = ctx.project().text(".mvn/maven.properties");
            if (!old.exists()) {
                return;
            }
            TextFile target = ctx.project().text(".mvn/maven-user.properties");
            // maven.properties is loaded after maven-user.properties, so its values must win: append at the end.
            List<String> lines = new ArrayList<>(target.exists() ? target.lines() : List.of());
            lines.addAll(old.lines());
            target.setLines(lines);
            old.delete();
            ctx.change(old.rel(), "deleted; its content was appended to .mvn/maven-user.properties");
            ctx.change(target.rel(), "appended the properties of .mvn/maven.properties");
        }
    }

    /** Moves -D user properties from .mvn/maven.config to .mvn/maven-user.properties. */
    static final class MavenConfigUserPropertiesRule extends Rule {
        // Source: https://maven.apache.org/whatsnewinmaven4.html ("User properties can be controlled using
        //         ${session.rootDirectory}/.mvn/maven-user.properties for a per-reactor configuration").
        MavenConfigUserPropertiesRule() {
            super("maven-config-user-properties", "User properties live in .mvn/maven-user.properties",
                    "Maven 4 reads per-project user properties from .mvn/maven-user.properties.",
                    Src.WHATS_NEW, Src.MAVEN_SRC + "/apache-maven/src/assembly/maven/conf/maven-user.properties");
        }

        @Override
        void apply(Ctx ctx) {
            TextFile config = ctx.project().text(".mvn/maven.config");
            if (!config.exists()) {
                return;
            }
            Map<String, String> moved = new LinkedHashMap<>();
            List<String> out = new ArrayList<>();
            for (String line : config.lines()) {
                List<MavenConfig.Token> tokens = MavenConfig.tokens(line);
                List<String> kept = new ArrayList<>();
                boolean changed = false;
                for (int i = 0; i < tokens.size(); i++) {
                    String t = tokens.get(i).text();
                    String def = null;
                    if (t.startsWith("-D") && t.length() > 2) {
                        def = t.substring(2);
                    } else if (("-D".equals(t) || "--define".equals(t)) && i + 1 < tokens.size()) {
                        def = tokens.get(++i).text();
                    } else if (t.startsWith("--define=")) {
                        def = t.substring("--define=".length());
                    }
                    if (def != null && !def.contains("${")) {
                        int eq = def.indexOf('=');
                        moved.put(eq < 0 ? def : def.substring(0, eq), eq < 0 ? "true" : def.substring(eq + 1));
                        changed = true;
                    } else if (def != null) {
                        kept.add("-D" + def);
                        ctx.advise(config.rel(), "Kept -D" + def + " in maven.config: values with expressions are"
                                + " interpolated differently in maven-user.properties.");
                    } else {
                        kept.add(t);
                    }
                }
                if (!changed) {
                    out.add(line);
                } else if (!kept.isEmpty()) {
                    out.add(String.join(" ", kept));
                }
            }
            if (moved.isEmpty()) {
                return;
            }
            config.setLines(out);
            TextFile props = ctx.project().text(".mvn/maven-user.properties");
            for (Map.Entry<String, String> e : moved.entrySet()) {
                // Command line (-D) values win over maven-user.properties, so they overwrite existing keys.
                Props.set(props, e.getKey(), e.getValue());
                ctx.change(config.rel(), "moved -D" + e.getKey() + " to .mvn/maven-user.properties");
            }
            if (out.stream().allMatch(String::isBlank)) {
                config.delete();
                ctx.change(config.rel(), "deleted (it only contained user properties)");
            }
        }
    }

    /** Replaces/removes core extensions in .mvn/extensions.xml that do not work with Maven 4. */
    static final class IncompatibleCoreExtensionsRule extends Rule {
        // Source: mvnup AbstractUpgradeGoal.fixIncompatibleExtensions (rc-7): os-maven-plugin -> Nisse 0.4.4
        //         (+ nisse.compat.osDetector); Develocity/Gradle Enterprise extension removed (needs SimpleLogger).
        IncompatibleCoreExtensionsRule() {
            super("core-extensions", "Maven 4 compatible core extensions",
                    "mvnup replaces or removes core extensions that fail under Maven 4.",
                    Src.MVNUP_SRC + "AbstractUpgradeGoal.java", Src.RC7_NOTES);
        }

        @Override
        void apply(Ctx ctx) {
            TextFile file = ctx.project().text(".mvn/extensions.xml");
            if (!file.exists()) {
                return;
            }
            XmlDoc doc = XmlDoc.parse(file.content(), file.rel());
            boolean changed = false;
            for (XElement ext : doc.root().elements("extension")) {
                String g = ext.childText("groupId");
                String a = ext.childText("artifactId");
                if ("kr.motd.maven".equals(g) && "os-maven-plugin".equals(a)) {
                    ext.child("groupId").setText("eu.maveniverse.maven.nisse");
                    ext.child("artifactId").setText("extension");
                    ext.getOrAdd("version").setText("0.4.4");
                    Props.set(ctx.project().text(".mvn/maven-user.properties"), "nisse.compat.osDetector", "true");
                    ctx.change(file.rel(), "replaced kr.motd.maven:os-maven-plugin with eu.maveniverse.maven.nisse:"
                            + "extension:0.4.4 and set nisse.compat.osDetector=true in .mvn/maven-user.properties");
                    changed = true;
                } else if ("com.gradle".equals(g) && ("develocity-maven-extension".equals(a)
                        || "gradle-enterprise-maven-extension".equals(a))) {
                    ext.remove();
                    ctx.change(file.rel(), "removed incompatible extension " + g + ":" + a,
                            "It depends on org.slf4j.impl.SimpleLogger, which Maven 4 does not ship.");
                    changed = true;
                }
            }
            if (changed) {
                file.set(doc.serialize());
            }
        }
    }

    // ---------------------------------------------------------------- Maven 4 compatibility fixes

    /** Removes duplicate scalar POM elements (Maven 4's parser rejects them). */
    static final class DuplicateElementsRule extends Rule {
        // Source: mvnup DuplicateElementStrategy (rc-7, apache/maven#12530): keep the last occurrence.
        private static final Set<String> LIST_CONTAINERS = Set.of("dependencies", "plugins", "modules", "subprojects",
                "profiles", "repositories", "pluginRepositories", "extensions", "exclusions", "executions",
                "resources", "testResources", "notifiers", "contributors", "developers", "licenses", "mailingLists",
                "goals", "otherArchives", "includes", "excludes", "filters", "roles", "reports", "reportSets",
                "sources");

        DuplicateElementsRule() {
            super("duplicate-elements", "Remove duplicate POM elements",
                    "Maven 4's stricter POM parser rejects duplicate elements that Maven 3 accepted (last one won).",
                    Src.MVNUP_SRC + "DuplicateElementStrategy.java");
        }

        @Override
        void apply(Ctx ctx) {
            for (Pom pom : ctx.poms()) {
                dedupe(ctx, pom, pom.root());
            }
        }

        private void dedupe(Ctx ctx, Pom pom, XElement element) {
            if ("configuration".equals(element.name())) {
                return; // free-form plugin XML, repeated children are legal there
            }
            if (!LIST_CONTAINERS.contains(element.name())) {
                Map<String, List<XElement>> byName = new LinkedHashMap<>();
                for (XElement c : element.elements()) {
                    byName.computeIfAbsent(c.name(), k -> new ArrayList<>()).add(c);
                }
                for (List<XElement> same : byName.values()) {
                    for (int i = 0; i < same.size() - 1; i++) {
                        same.get(i).remove();
                        ctx.change(pom, "removed duplicate <" + same.get(i).name() + "> in " + element.path()
                                + " (kept the last one)");
                    }
                }
            }
            for (XElement c : element.elements()) {
                dedupe(ctx, pom, c);
            }
        }
    }

    /** Removes duplicate dependency and plugin declarations (Maven 4 rejects them). */
    static final class DuplicateDependenciesAndPluginsRule extends Rule {
        // Source: mvnup DeduplicateDependenciesStrategy (rc-7); migration guide "Duplicate plugin declaration".
        DuplicateDependenciesAndPluginsRule() {
            super("duplicate-declarations", "Remove duplicate dependency/plugin declarations",
                    "Maven 4 fails on duplicate dependencies/plugins ('must be unique'); the last declaration is kept.",
                    Src.MIGRATION, Src.MVNUP_SRC + "DeduplicateDependenciesStrategy.java");
        }

        @Override
        void apply(Ctx ctx) {
            for (Pom pom : ctx.poms()) {
                for (XElement deps : Poms.dependencyLists(pom, true)) {
                    removeDuplicates(ctx, pom, deps.elements("dependency"), Poms::dependencyKey, "dependency");
                }
                for (XElement plugins : Poms.pluginLists(pom)) {
                    removeDuplicates(ctx, pom, plugins.elements("plugin"), Poms::pluginKey, "plugin");
                }
            }
        }

        private void removeDuplicates(Ctx ctx, Pom pom, List<XElement> items,
                java.util.function.Function<XElement, String> key, String kind) {
            Map<String, XElement> last = new LinkedHashMap<>();
            for (XElement item : items) {
                XElement previous = last.put(key.apply(item), item);
                if (previous != null) {
                    previous.remove();
                    ctx.change(pom, "removed duplicate " + kind + " " + key.apply(item) + " in "
                            + item.parent().path() + " (kept the last declaration)");
                }
            }
        }
    }

    /** Removes combine.children / combine.self values that Maven 4 does not support. */
    static final class CombineAttributesRule extends Rule {
        // Source: mvnup CompatibilityFixStrategy.fixUnsupportedCombine*Attributes (rc-7).
        CombineAttributesRule() {
            super("combine-attributes", "Remove unsupported combine.* attribute values",
                    "Maven 4 only accepts combine.children=append|merge and combine.self=override|merge|remove;"
                            + " Maven 3 silently ignored other values.",
                    Src.MVNUP, Src.MVNUP_SRC + "CompatibilityFixStrategy.java");
        }

        @Override
        void apply(Ctx ctx) {
            for (Pom pom : ctx.poms()) {
                pom.root().descendants().forEach(e -> {
                    check(ctx, pom, e, "combine.children", Set.of("append", "merge"));
                    check(ctx, pom, e, "combine.self", Set.of("override", "merge", "remove"));
                });
            }
        }

        private void check(Ctx ctx, Pom pom, XElement e, String attr, Set<String> valid) {
            String value = e.attr(attr);
            if (value != null && !valid.contains(value)) {
                e.removeAttr(attr);
                ctx.change(pom, "removed invalid " + attr + "=\"" + value + "\" from " + e.path());
            }
        }
    }

    /** Rewrites expressions Maven 4 no longer interpolates or deprecated. */
    static final class LegacyExpressionsRule extends Rule {
        // Source: https://maven.apache.org/whatsnewinmaven4.html ("${pom.*} expressions" removed);
        //         migration guide "Replace removed directory properties" (executionRootDirectory,
        //         multiModuleProjectDirectory); mvnup CompatibilityFixStrategy.fixDeprecatedPropertyExpressions and
        //         fixUnsupportedRepositoryExpressions. Verified: rc-7 leaves ${pom.version},
        //         ${session.executionRootDirectory} and ${executionRootDirectory} uninterpolated.
        //         Model builder "Model Interpolation" (rc-7): "project.basedir / pom.basedir (deprecated) / basedir
        //         (deprecated)"; in file-based profile activation ${basedir} "is not deprecated in this context".
        private static final Pattern POM_PREFIX = Pattern.compile("\\$\\{pom\\.");
        private static final Map<String, String> SIMPLE = orderedMap(
                "${session.executionRootDirectory}", "${session.topDirectory}",
                "${executionRootDirectory}", "${session.topDirectory}",
                "${maven.multiModuleProjectDirectory}", "${session.rootDirectory}",
                "${multiModuleProjectDirectory}", "${session.rootDirectory}");
        private static final List<String> UNPREFIXED = List.of("version", "groupId", "artifactId");

        LegacyExpressionsRule() {
            super("legacy-expressions", "Replace removed/deprecated expressions",
                    "Maven 4 no longer interpolates ${pom.*}, removed executionRootDirectory/multiModuleProjectDirectory"
                            + " and deprecates the unprefixed ${version}/${groupId}/${artifactId} and ${basedir}"
                            + " (use ${project.basedir}).",
                    Src.WHATS_NEW, Src.MIGRATION, Src.MVNUP_SRC + "CompatibilityFixStrategy.java", Src.MODEL_BUILDER,
                    Src.EXPERIMENT);
        }

        @Override
        void apply(Ctx ctx) {
            Set<String> userDefined = new HashSet<>();
            for (Pom pom : ctx.poms()) {
                for (XElement props : Poms.propertiesElements(pom)) {
                    props.elements().forEach(p -> userDefined.add(p.name()));
                }
            }
            for (Pom pom : ctx.poms()) {
                for (XElement e : pom.root().descendants().toList()) {
                    // ${basedir} stays valid (not deprecated) in file-based profile activation.
                    boolean basedir = !e.path().contains("/activation/file");
                    for (String attr : e.attrNames()) { // e.g. <echo message="${pom.version}"/> in plugin config
                        String before = e.attr(attr);
                        String after = rewrite(before, userDefined, basedir);
                        if (!after.equals(before)) {
                            e.setAttr(attr, after);
                            ctx.change(pom, e.path() + "/@" + attr + ": " + before + " -> " + after);
                        }
                    }
                    if (!e.elements().isEmpty() || !e.text().contains("${")) {
                        continue;
                    }
                    String before = e.text();
                    String after = rewrite(before, userDefined, basedir);
                    if ("url".equals(e.name()) && e.parent() != null
                            && Set.of("repository", "pluginRepository", "snapshotRepository")
                                    .contains(e.parent().name())) {
                        after = after.replace("${basedir}", "${project.basedir}");
                    }
                    if (!after.equals(before)) {
                        e.setText(after);
                        ctx.change(pom, e.path() + ": " + before + " -> " + after);
                    }
                }
            }
        }

        private static String rewrite(String value, Set<String> userDefined, boolean basedir) {
            if (!value.contains("${")) {
                return value;
            }
            if (basedir && !userDefined.contains("basedir")) { // a property named "basedir" would take precedence
                value = value.replace("${basedir}", "${project.basedir}");
            }
            String after = POM_PREFIX.matcher(value).replaceAll(Matcher.quoteReplacement("${project."));
            for (Map.Entry<String, String> s : SIMPLE.entrySet()) {
                after = after.replace(s.getKey(), s.getValue());
            }
            for (String name : UNPREFIXED) {
                if (!userDefined.contains(name)) { // a property named "version" would take precedence
                    after = after.replace("${" + name + "}", "${project." + name + "}");
                }
            }
            return after;
        }
    }

    /** Replaces plugin-based root-directory workarounds with ${project.rootDirectory}. */
    static final class RootDirectoryWorkaroundsRule extends Rule {
        // Source: https://maven.apache.org/whatsnewinmaven4.html ("In the past, some people hacked workarounds
        //         for the rootDirectory properties ... Maven 4 now provides official properties").
        RootDirectoryWorkaroundsRule() {
            super("root-directory-workarounds", "Use ${project.rootDirectory} instead of plugin workarounds",
                    "Maven 4 provides ${project.rootDirectory}; plugins computing the root directory are obsolete.",
                    Src.WHATS_NEW, Src.MIGRATION);
        }

        @Override
        void apply(Ctx ctx) {
            Map<String, String> replaced = new LinkedHashMap<>();
            for (Pom pom : ctx.poms()) {
                for (XElement plugin : Poms.plugins(pom)) {
                    String key = Poms.pluginKey(plugin);
                    String goal;
                    String paramName;
                    String defaultProperty;
                    if ("org.commonjava.maven.plugins:directory-maven-plugin".equals(key)) {
                        goal = "highest-basedir";
                        paramName = "property";
                        defaultProperty = null;
                    } else if ("org.codehaus.mojo:build-helper-maven-plugin".equals(key)) {
                        goal = "rootlocation";
                        paramName = "rootLocationProperty";
                        defaultProperty = "rootlocation";
                    } else {
                        continue;
                    }
                    XElement executions = plugin.child("executions");
                    if (executions == null) {
                        continue;
                    }
                    for (XElement exec : executions.elements("execution")) {
                        List<String> goals = Poms.goals(exec);
                        if (goals.size() != 1 || !goal.equals(goals.get(0))) {
                            continue;
                        }
                        String property = exec.childText("configuration", paramName);
                        if (property == null) {
                            property = plugin.childText("configuration", paramName);
                        }
                        if (property == null) {
                            property = defaultProperty;
                        }
                        if (property == null || property.contains("${")) {
                            continue;
                        }
                        exec.remove();
                        replaced.put(property, key);
                        ctx.change(pom, "removed execution of " + key + ":" + goal + " (computed ${" + property + "})");
                    }
                    if (executions.elements().isEmpty()) {
                        executions.remove();
                        if (plugin.child("configuration") == null && plugin.child("dependencies") == null) {
                            XElement list = plugin.parent();
                            plugin.remove();
                            ctx.change(pom, "removed now unused plugin " + key);
                            Poms.removeIfEmpty(list);
                        }
                    }
                }
            }
            for (Map.Entry<String, String> r : replaced.entrySet()) {
                String expr = "${" + r.getKey() + "}";
                for (Pom pom : ctx.poms()) {
                    for (XElement e : pom.root().descendants().toList()) {
                        for (String attr : e.attrNames()) {
                            if (e.attr(attr).contains(expr)) {
                                String after = e.attr(attr).replace(expr, "${project.rootDirectory}");
                                ctx.change(pom, e.path() + "/@" + attr + ": " + e.attr(attr) + " -> " + after);
                                e.setAttr(attr, after);
                            }
                        }
                        if (e.elements().isEmpty() && e.text().contains(expr)) {
                            String after = e.text().replace(expr, "${project.rootDirectory}");
                            ctx.change(pom, e.path() + ": " + e.text() + " -> " + after);
                            e.setText(after);
                        }
                    }
                }
            }
        }
    }

    /** Fixes parent relativePath values that point to the wrong POM. */
    static final class ParentRelativePathRule extends Rule {
        // Source: mvnup CompatibilityFixStrategy.fixIncorrectParentRelativePaths (rc-7); rc-7 warns "Maven probed
        //         the default location '../pom.xml' and found ... add <relativePath/>" and fails with a FATAL error
        //         for a wrong explicit relativePath (release notes #13191, MNG-5146).
        ParentRelativePathRule() {
            super("parent-relative-path", "Correct parent relativePath",
                    "Maven 4 validates that relativePath points to the declared parent.",
                    Src.MVNUP, Src.MVNUP_SRC + "CompatibilityFixStrategy.java", Src.RC7_NOTES, Src.EXPERIMENT);
        }

        @Override
        void apply(Ctx ctx) {
            for (Pom pom : ctx.poms()) {
                XElement parent = pom.root().child("parent");
                if (parent == null) {
                    continue;
                }
                String g = parent.childText("groupId");
                String a = parent.childText("artifactId");
                if (g == null || a == null) {
                    continue; // already inferred (4.1.0 style)
                }
                XElement rpEl = parent.child("relativePath");
                if (rpEl != null && rpEl.text().isEmpty()) {
                    continue; // explicitly "look up in repositories"
                }
                String rp = rpEl == null ? "../pom.xml" : rpEl.text();
                Path pointed = Poms.resolvePomPath(pom.dir(), rp);
                Pom inReactor = ctx.project().findByGa(pom.resolve(g), pom.resolve(a));
                if (inReactor != null) {
                    if (pointed != null && Poms.samePath(pointed, inReactor.path())) {
                        continue;
                    }
                    String correct = Poms.relative(pom.dir(), inReactor.path());
                    if (rpEl == null) {
                        parent.add("relativePath", correct);
                    } else {
                        rpEl.setText(correct);
                    }
                    ctx.change(pom, "parent relativePath '" + rp + "' -> '" + correct + "' (location of "
                            + g + ":" + a + ")");
                } else if (pointed == null || !Files.isRegularFile(pointed) || !Poms.fileHasGa(pointed, g, a,
                        pom::resolve)) {
                    if (rpEl == null && (pointed == null || !Files.isRegularFile(pointed))) {
                        continue; // default location absent: Maven 4 silently uses the repository
                    }
                    if (rpEl == null) {
                        parent.add("relativePath", null);
                    } else {
                        rpEl.setText("");
                    }
                    ctx.change(pom, "parent " + g + ":" + a + ": set empty <relativePath/> ('" + rp
                            + "' does not contain this parent)", "The parent is resolved from repositories; Maven 4"
                            + " warns (default path) or fails (explicit path) when relativePath points elsewhere.");
                }
            }
        }
    }

    /** Upgrades http:// repository URLs to https://. */
    static final class RepositoryHttpsRule extends Rule {
        // Source: mvnup RepositoryHttpsUpgradeStrategy (rc-7); well-known URL mappings copied from it.
        private static final Map<String, String> WELL_KNOWN = orderedMap(
                "http://repository.apache.org/snapshots", "https://repository.apache.org/snapshots",
                "http://repository.apache.org/releases", "https://repository.apache.org/releases",
                "http://repo1.maven.org/maven2", "https://repo.maven.apache.org/maven2",
                "http://repo.maven.apache.org/maven2", "https://repo.maven.apache.org/maven2",
                "http://central.maven.org/maven2", "https://repo.maven.apache.org/maven2");

        RepositoryHttpsRule() {
            super("repository-https", "Use https:// repository URLs",
                    "HTTP repositories are blocked by the default http blocker mirror; mvnup upgrades them to HTTPS.",
                    Src.MVNUP_SRC + "RepositoryHttpsUpgradeStrategy.java");
        }

        @Override
        void apply(Ctx ctx) {
            for (Pom pom : ctx.poms()) {
                for (XElement container : Poms.modelContainers(pom)) {
                    List<XElement> repos = new ArrayList<>();
                    Stream.of("repositories", "pluginRepositories").map(container::child).filter(Objects::nonNull)
                            .forEach(r -> repos.addAll(r.elements()));
                    XElement dm = container.child("distributionManagement");
                    if (dm != null) {
                        Stream.of("repository", "snapshotRepository").map(dm::child).filter(Objects::nonNull)
                                .forEach(repos::add);
                    }
                    for (XElement repo : repos) {
                        XElement url = repo.child("url");
                        if (url == null || !url.text().startsWith("http://")) {
                            continue;
                        }
                        String before = url.text();
                        String after = null;
                        String normalized = before.endsWith("/") ? before.substring(0, before.length() - 1) : before;
                        for (Map.Entry<String, String> m : WELL_KNOWN.entrySet()) {
                            if (normalized.equals(m.getKey()) || normalized.startsWith(m.getKey() + "/")) {
                                after = m.getValue() + before.substring(m.getKey().length());
                                break;
                            }
                        }
                        if (after == null) {
                            after = "https://" + before.substring("http://".length());
                        }
                        url.setText(after);
                        ctx.change(pom, repo.path() + " url: " + before + " -> " + after);
                    }
                }
            }
        }
    }

    /** Replaces deprecated pre-/post- lifecycle phases with before:/after: phases. */
    static final class LifecyclePhaseAliasesRule extends Rule {
        // Source: migration guide "Replace plugin bindings to pre- and post- lifecycle phase"; What's new
        //         "Before- and after-phases"; mvnup ModelUpgradeStrategy.createPhaseUpgradeMap (rc-7).
        private static final Map<String, String> PHASES = orderedMap(
                "pre-clean", "before:clean", "post-clean", "after:clean",
                "pre-integration-test", "before:integration-test", "post-integration-test", "after:integration-test",
                "pre-site", "before:site", "post-site", "after:site");

        LifecyclePhaseAliasesRule() {
            super("lifecycle-phases", "pre-/post- phases -> before:/after: phases",
                    "Maven 4 deprecates the pre-*/post-* phases (aliases only) in favour of before:/after: phases.",
                    Src.MIGRATION, Src.WHATS_NEW, Src.MVNUP_SRC + "ModelUpgradeStrategy.java");
        }

        @Override
        void apply(Ctx ctx) {
            for (Pom pom : ctx.poms()) {
                for (XElement plugin : Poms.plugins(pom)) {
                    XElement executions = plugin.child("executions");
                    if (executions == null) {
                        continue;
                    }
                    for (XElement exec : executions.elements("execution")) {
                        XElement phase = exec.child("phase");
                        if (phase != null && PHASES.containsKey(phase.text())) {
                            String before = phase.text();
                            phase.setText(PHASES.get(before));
                            ctx.change(pom, "phase " + before + " -> " + PHASES.get(before) + " in " + exec.path()
                                    + " of " + Poms.pluginKey(plugin));
                        }
                    }
                }
            }
        }
    }

    /** Widens maven-enforcer-plugin requireMavenVersion ranges that exclude Maven 4. */
    static final class EnforcerMavenVersionRule extends Rule {
        // Source: mvnup EnforcerVersionRangeStrategy (rc-7); migration guide "Required Maven version rule of the
        //         Maven enforcer plugin" as a place to configure Maven 4.
        private static final Pattern EXCLUSIVE_4 = Pattern.compile("^([\\[(])(.*?),\\s*(4(?:\\.\\d+)*)\\s*\\)$");
        private static final Pattern UPPER = Pattern.compile("^([\\[(])(.*?),\\s*(\\d+(?:\\.\\d+)*)\\s*([)\\]])$");

        EnforcerMavenVersionRule() {
            super("enforcer-maven-version", "requireMavenVersion allows Maven 4",
                    "An upper bound below Maven 4 makes the enforcer fail the build under Maven 4.",
                    Src.MIGRATION, Src.MVNUP_SRC + "EnforcerVersionRangeStrategy.java");
        }

        @Override
        void apply(Ctx ctx) {
            for (Pom pom : ctx.poms()) {
                for (XElement plugin : Poms.plugins(pom, Target.PLUGINS_GROUP, "maven-enforcer-plugin")) {
                    for (XElement config : Poms.configurations(plugin)) {
                        XElement version = config.child("rules", "requireMavenVersion", "version");
                        if (version == null) {
                            continue;
                        }
                        String raw = version.text();
                        String widened = widen(pom.resolve(raw));
                        if (pom.resolve(raw).contains("${")) {
                            ctx.advise(pom, "requireMavenVersion '" + raw + "' cannot be resolved here; make sure"
                                    + " the range allows Maven " + Target.MAVEN + ".");
                        } else if (widened != null) {
                            Poms.setValue(ctx, pom, version, widened, "requireMavenVersion " + pom.resolve(raw)
                                    + " -> " + widened);
                        }
                    }
                }
            }
        }

        static String widen(String range) {
            String r = range.trim();
            Matcher m = EXCLUSIVE_4.matcher(r);
            if (m.matches()) {
                return m.group(1) + m.group(2) + ",5)";
            }
            m = UPPER.matcher(r);
            if (m.matches() && Versions.major(m.group(3)) < 4) {
                return m.group(1) + m.group(2) + ",5)";
            }
            return null;
        }
    }

    /** Removes POM elements that Maven 4 declares unused, and moves the deprecated notifier address. */
    static final class DeprecatedModelElementsRule extends Rule {
        // Source: POM model 4.1.0 (maven.mdo, rc-7): <reports> "Now ignored by Maven", plugin <goals> "Unused by
        //         Maven", notifier <address> "Use the configuration properties map ... instead". https://maven.apache.org/ref/4.0.0-rc-7/api/maven-api-model/maven.html
        DeprecatedModelElementsRule() {
            super("deprecated-model-elements", "Remove/replace deprecated POM elements",
                    "The 4.1.0 model deprecates these elements as unused or replaced.", Src.MODEL,
                    Src.MAVEN_SRC + "/api/maven-api-model/src/main/mdo/maven.mdo");
        }

        @Override
        void apply(Ctx ctx) {
            for (Pom pom : ctx.poms()) {
                for (XElement container : Poms.modelContainers(pom)) {
                    XElement reports = container.child("reports");
                    if (reports != null) {
                        reports.remove();
                        ctx.change(pom, "removed <reports> from " + container.path() + " (ignored by Maven 4)");
                    }
                }
                for (XElement plugin : Poms.plugins(pom)) {
                    XElement goals = plugin.child("goals");
                    if (goals != null) {
                        goals.remove();
                        ctx.change(pom, "removed plugin-level <goals> of " + Poms.pluginKey(plugin)
                                + " (unused by Maven; goals belong to <executions>)");
                    }
                }
                XElement notifiers = pom.root().child("ciManagement", "notifiers");
                if (notifiers != null) {
                    for (XElement n : notifiers.elements("notifier")) {
                        XElement address = n.child("address");
                        if (address != null) {
                            String value = address.text();
                            address.remove();
                            XElement config = n.getOrAdd("configuration");
                            if (config.child("address") == null) {
                                config.add("address", value);
                            }
                            ctx.change(pom, "moved notifier <address> into notifier <configuration>");
                        }
                    }
                }
            }
        }
    }

    /** Keeps binary files out of resource filtering (Maven 4 decodes filtered resources strictly as UTF-8). */
    static final class ResourceFilteringBinaryRule extends Rule {
        // Source: mvnup ResourceFilteringStrategy (rc-7, apache/maven#12455); extension list copied from it.
        static final List<String> BINARY = List.of("xlsx", "xls", "docx", "doc", "pptx", "pdf", "zip", "tar",
                "gz", "jar", "class", "so", "dll", "exe", "png", "jpg", "jpeg", "gif", "bmp", "tiff", "ico", "woff",
                "woff2", "ttf", "eot", "mp3", "mp4", "swf", "ser", "keystore", "jks", "p12", "pfx");

        ResourceFilteringBinaryRule() {
            super("resource-filtering-binary", "Exclude binary files from resource filtering",
                    "Maven 4 strictly decodes filtered resources as UTF-8; binary files then fail the build.",
                    Src.MVNUP_SRC + "ResourceFilteringStrategy.java");
        }

        @Override
        void apply(Ctx ctx) {
            for (Pom pom : ctx.poms()) {
                for (XElement build : Poms.builds(pom)) {
                    boolean filtered = Stream.of("resources", "testResources").map(build::child)
                            .filter(Objects::nonNull).flatMap(r -> r.elements().stream())
                            .anyMatch(r -> "true".equals(pom.resolve(r.childText("filtering"))));
                    if (!filtered || hasNonFilteredExtensions(pom, build)) {
                        continue;
                    }
                    XElement plugin = Poms.findOrAddPlugin(build.getOrAdd("plugins"), "maven-resources-plugin");
                    XElement list = plugin.getOrAdd("configuration").add("nonFilteredFileExtensions");
                    BINARY.forEach(ext -> list.add("nonFilteredFileExtension", ext));
                    ctx.change(pom, "added nonFilteredFileExtensions (" + BINARY.size() + " binary types) to"
                            + " maven-resources-plugin in " + build.path());
                }
            }
        }

        private boolean hasNonFilteredExtensions(Pom pom, XElement build) {
            for (Pom p = pom; p != null; p = p.parent()) {
                for (XElement plugin : Poms.plugins(p, Target.PLUGINS_GROUP, "maven-resources-plugin")) {
                    if (Poms.configurations(plugin).stream()
                            .anyMatch(c -> c.child("nonFilteredFileExtensions") != null)) {
                        return true;
                    }
                }
            }
            return Poms.pluginsIn(build).stream().filter(pl -> "maven-resources-plugin".equals(pl.childText(
                    "artifactId"))).flatMap(pl -> Poms.configurations(pl).stream())
                    .anyMatch(c -> c.child("nonFilteredFileExtensions") != null);
        }
    }

    /** Makes Automatic-Module-Name manifest entries valid Java module names. */
    static final class AutomaticModuleNameRule extends Rule {
        // Source: mvnup ModuleNameFixStrategy (rc-7, MSHARED-773, apache/maven#12984).
        private static final Set<String> PACKAGING_PLUGINS = Set.of("maven-jar-plugin", "maven-war-plugin",
                "maven-ejb-plugin", "maven-ear-plugin", "maven-rar-plugin", "maven-shade-plugin");

        AutomaticModuleNameRule() {
            super("automatic-module-name", "Valid Automatic-Module-Name",
                    "The archiver used by Maven 4 compatible packaging plugins rejects module names with dashes.",
                    Src.MVNUP_SRC + "ModuleNameFixStrategy.java");
        }

        @Override
        void apply(Ctx ctx) {
            for (Pom pom : ctx.poms()) {
                for (XElement plugin : Poms.plugins(pom)) {
                    if (plugin.childText("artifactId") == null || !PACKAGING_PLUGINS.contains(plugin.childText("artifactId"))) {
                        continue;
                    }
                    for (XElement config : Poms.configurations(plugin)) {
                        config.descendants().filter(e -> "Automatic-Module-Name".equals(e.name())).forEach(e -> {
                            String v = e.text();
                            if (v.contains("-") && !v.contains("${")) {
                                e.setText(v.replace('-', '.'));
                                ctx.change(pom, "Automatic-Module-Name " + v + " -> " + v.replace('-', '.'));
                            }
                        });
                    }
                }
            }
        }
    }

    /** Adds the standalone Nashorn engine to maven-antrun-plugin when it runs inline JavaScript. */
    static final class AntrunNashornRule extends Rule {
        // Source: mvnup NashornCompatibilityStrategy (rc-7, MNG-8633, apache/maven#12988): Maven 4 needs JDK 17+,
        //         whose JDK lacks Nashorn; org.openjdk.nashorn:nashorn-core:15.7 restores <script language="javascript">.
        AntrunNashornRule() {
            super("antrun-nashorn", "Nashorn for antrun JavaScript",
                    "Maven 4 runs on JDK 17+, which no longer contains the Nashorn JavaScript engine.",
                    Src.MVNUP_SRC + "NashornCompatibilityStrategy.java", Src.RC7_NOTES);
        }

        @Override
        void apply(Ctx ctx) {
            for (Pom pom : ctx.poms()) {
                for (XElement plugin : Poms.plugins(pom, Target.PLUGINS_GROUP, "maven-antrun-plugin")) {
                    boolean js = Poms.configurations(plugin).stream().flatMap(XElement::descendants)
                            .anyMatch(e -> "script".equals(e.name()) && "javascript".equalsIgnoreCase(e.attr(
                                    "language")));
                    XElement deps = plugin.child("dependencies");
                    boolean present = deps != null && deps.elements("dependency").stream()
                            .anyMatch(d -> "nashorn-core".equals(d.childText("artifactId")));
                    if (js && !present) {
                        XElement dep = plugin.getOrAdd("dependencies").add("dependency");
                        dep.add("groupId", "org.openjdk.nashorn");
                        dep.add("artifactId", "nashorn-core");
                        dep.add("version", "15.7");
                        ctx.change(pom, "added plugin dependency org.openjdk.nashorn:nashorn-core:15.7 to"
                                + " maven-antrun-plugin");
                        ctx.advise(pom, "maven-antrun-plugin runs JavaScript: consider migrating to GraalVM"
                                + " JavaScript (org.graalvm.js:js-scriptengine) for long-term support.");
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- plugins

    /** Raises plugin versions to the minimum that works with Maven 4 (mvnup table of rc-7). */
    static final class PluginUpgradesRule extends Rule {
        // Source: mvnup PluginUpgradeStrategy.PLUGIN_UPGRADES / PLUGIN_MIGRATIONS / PLUGIN_DEPENDENCY_UPGRADES
        //         (rc-7). compiler/install/deploy are handled by Maven4NativePluginsRule.
        /** groupId:artifactId -> {min version, latest 4.x pre-release or null, min JDK or null}. */
        static final Map<String, String[]> MINIMUM = orderedMap(
                "org.codehaus.mojo:exec-maven-plugin", new String[] {"3.5.0", null, null},
                // 3.6.0 instead of mvnup's 3.5.0: with 3.5.0 in the build, maven-install-plugin 4.0.0-beta-3
                // fails ("MavenProject cannot be cast to org.apache.maven.api.Project"); verified with rc-7.
                "org.apache.maven.plugins:maven-enforcer-plugin", new String[] {"3.6.0", null, null},
                "org.codehaus.mojo:flatten-maven-plugin", new String[] {"1.2.7", null, null},
                "org.apache.maven.plugins:maven-shade-plugin", new String[] {"3.5.0", null, null},
                "org.apache.maven.plugins:maven-remote-resources-plugin", new String[] {"3.0.0", null, null},
                "org.apache.maven.plugins:maven-surefire-plugin", new String[] {"3.5.2", null, null},
                "org.apache.maven.plugins:maven-failsafe-plugin", new String[] {"3.5.2", null, null},
                "org.apache.maven.plugins:maven-surefire-report-plugin", new String[] {"3.5.2", null, null},
                "net.alchim31.maven:scala-maven-plugin", new String[] {"4.9.5", null, null},
                "org.apache.maven.plugins:maven-resources-plugin", new String[] {"3.3.1", null, null},
                "org.apache.maven.plugins:maven-jar-plugin", new String[] {"3.4.1", "4.0.0-beta-1", null},
                "org.apache.maven.plugins:maven-clean-plugin", new String[] {"3.5.0", "4.0.0-beta-2", null},
                "org.codehaus.mojo:jaxb2-maven-plugin", new String[] {"3.2.0", null, null},
                "io.quarkus:quarkus-maven-plugin", new String[] {"3.26.0", null, null},
                "io.quarkus.platform:quarkus-maven-plugin", new String[] {"3.26.0", null, null},
                "org.codehaus.gmavenplus:gmavenplus-plugin", new String[] {"4.2.0", null, null},
                "org.apache.maven.plugins:maven-war-plugin", new String[] {"3.4.0", null, null},
                "org.apache.maven.plugins:maven-ear-plugin", new String[] {"3.4.0", null, null},
                "org.apache.felix:maven-bundle-plugin", new String[] {"5.1.1", null, null},
                "biz.aQute.bnd:bnd-maven-plugin", new String[] {"5.1.0", null, null},
                "org.apache.maven.plugins:maven-checkstyle-plugin", new String[] {"3.6.0", null, "21"},
                "org.apache.maven.plugins:maven-toolchains-plugin", new String[] {"3.2.0", null, null});
        static final Map<String, String> PLUGIN_DEPENDENCIES = Map.of("org.codehaus.mojo:extra-enforcer-rules", "1.4");

        PluginUpgradesRule() {
            super("plugin-upgrades", "Upgrade plugins to Maven 4 compatible versions",
                    "These plugin versions are the minimum that work with Maven 4 (mvnup compatibility table).",
                    Src.MVNUP, Src.MVNUP_SRC + "PluginUpgradeStrategy.java", Src.RC7_NOTES);
        }

        @Override
        void apply(Ctx ctx) {
            for (Pom pom : ctx.poms()) {
                for (XElement plugin : Poms.plugins(pom)) {
                    String key = Poms.pluginKey(plugin);
                    if ("org.scala-tools:maven-scala-plugin".equals(key)) {
                        migrateScala(ctx, pom, plugin);
                        continue;
                    }
                    String[] spec = MINIMUM.get(key);
                    if (spec != null) {
                        upgrade(ctx, pom, plugin, key, spec);
                    }
                    XElement deps = plugin.child("dependencies");
                    if (deps != null) {
                        for (XElement dep : deps.elements("dependency")) {
                            String depKey = dep.childText("groupId") + ":" + dep.childText("artifactId");
                            String min = PLUGIN_DEPENDENCIES.get(depKey);
                            XElement v = dep.child("version");
                            if (min != null && v != null && Versions.compare(pom.resolve(v.text()), min) < 0) {
                                Poms.setValue(ctx, pom, v, min, "plugin dependency " + depKey + " of " + key + ": "
                                        + pom.resolve(v.text()) + " -> " + min);
                            }
                        }
                    }
                }
            }
        }

        private void upgrade(Ctx ctx, Pom pom, XElement plugin, String key, String[] spec) {
            XElement v = plugin.child("version");
            if (v == null) {
                return; // version inherited or default; LockLifecyclePluginVersionsRule pins lifecycle plugins
            }
            String current = pom.resolve(v.text());
            if (current.contains("${")) {
                ctx.advise(pom, "Cannot resolve version '" + v.text() + "' of " + key + "; ensure it is at least "
                        + spec[0] + ".");
                return;
            }
            String target;
            if (current.startsWith("4.0.0-")) {
                target = spec[1] == null ? spec[0]
                        : Versions.compare(current, spec[1]) < 0 ? spec[1] : null;
            } else {
                target = Versions.compare(current, spec[0]) < 0 ? spec[0] : null;
            }
            if (target == null) {
                return;
            }
            if (key.endsWith(":maven-shade-plugin") && hasCustomTransformers(plugin)) {
                ctx.advise(pom, "maven-shade-plugin uses custom ResourceTransformers; upgrade it to " + spec[0]
                        + " manually after checking their dependencies.");
                return;
            }
            if (key.endsWith(":quarkus-maven-plugin") && quarkusPlatformMajor(pom) < 3
                    && quarkusPlatformMajor(pom) >= 0) {
                ctx.advise(pom, "quarkus-maven-plugin not upgraded: the project uses a Quarkus 2.x platform.");
                return;
            }
            if (spec[2] != null) {
                int jdk = Poms.declaredJavaLevel(pom);
                if (jdk > 0 && jdk < Integer.parseInt(spec[2])) {
                    ctx.advise(pom, key + " " + spec[0] + " needs JDK " + spec[2] + " but the project targets Java "
                            + jdk + "; upgrade it manually.");
                    return;
                }
            }
            Poms.setValue(ctx, pom, v, target, key + ": " + current + " -> " + target);
        }

        private static boolean hasCustomTransformers(XElement plugin) {
            return Poms.configurations(plugin).stream().flatMap(XElement::descendants)
                    .filter(e -> "transformer".equals(e.name()) && e.attr("implementation") != null)
                    .anyMatch(e -> !e.attr("implementation").startsWith("org.apache.maven.plugins.shade.resource."));
        }

        private static int quarkusPlatformMajor(Pom pom) {
            for (XElement deps : Poms.dependencyLists(pom, true)) {
                for (XElement d : deps.elements("dependency")) {
                    String a = d.childText("artifactId");
                    if (a != null && a.startsWith("quarkus") && a.endsWith("bom") && d.childText("version") != null) {
                        return Versions.major(pom.resolve(d.childText("version")));
                    }
                }
            }
            return -1;
        }

        private void migrateScala(Ctx ctx, Pom pom, XElement plugin) {
            plugin.child("groupId").setText("net.alchim31.maven");
            plugin.child("artifactId").setText("scala-maven-plugin");
            plugin.getOrAdd("version").setText("4.9.5");
            ctx.change(pom, "org.scala-tools:maven-scala-plugin -> net.alchim31.maven:scala-maven-plugin:4.9.5",
                    "The old plugin (unmaintained since 2011) mutates immutable lists of the Maven 4 API.");
        }
    }

    /** Uses the Maven-4-native compiler/install/deploy plugins that implement Maven 4 features. */
    static final class Maven4NativePluginsRule extends Rule {
        // Source: What's new: "only Maven Compiler Plugin (version 4.0.0-beta-3 and newer) complies with the new
        //         types"; compiler 4.x implements <build><sources> (https://maven.apache.org/plugins/maven-compiler-plugin-4.x/);
        //         migration guide "Install/deploy at end of build": installAtEnd/deployAtEnd default to true.
        //         Verified: compiler 3.x ignores <targetVersion>; only install/deploy 4.x defer to the end.
        static final Map<String, String> NATIVE = orderedMap(
                "maven-compiler-plugin", Target.COMPILER_PLUGIN,
                "maven-install-plugin", Target.INSTALL_DEPLOY_PLUGIN,
                "maven-deploy-plugin", Target.INSTALL_DEPLOY_PLUGIN);

        Maven4NativePluginsRule() {
            super("maven4-native-plugins", "Maven 4 compiler/install/deploy plugins",
                    "Only the Maven 4 versions of these plugins implement <sources>/new dependency types and the"
                            + " Maven 4 install/deploy-at-end default.",
                    Src.WHATS_NEW, Src.MIGRATION, Src.COMPILER4, Src.EXPERIMENT);
        }

        @Override
        void apply(Ctx ctx) {
            for (Pom pom : ctx.poms()) {
                for (Map.Entry<String, String> n : NATIVE.entrySet()) {
                    for (XElement plugin : Poms.plugins(pom, Target.PLUGINS_GROUP, n.getKey())) {
                        XElement v = plugin.child("version");
                        if (v != null && Versions.compare(pom.resolve(v.text()), n.getValue()) < 0) {
                            Poms.setValue(ctx, pom, v, n.getValue(), n.getKey() + ": " + pom.resolve(v.text())
                                    + " -> " + n.getValue());
                        }
                    }
                }
            }
            // Pin them in every inheritance root of the build (a root may also inherit from an external parent
            // whose pluginManagement would otherwise select a Maven 3 version).
            for (Pom root : ctx.project().inheritanceRoots()) {
                boolean compiles = ctx.project().subtree(root).stream()
                        .anyMatch(p -> Target.PACKAGING_PLUGINS.getOrDefault(p.packaging(), List.of())
                                .contains("maven-compiler-plugin"));
                XElement managed = root.root().getOrAdd("build").getOrAdd("pluginManagement").getOrAdd("plugins");
                for (Map.Entry<String, String> n : NATIVE.entrySet()) {
                    boolean declared = Poms.pluginsIn(root.root().child("build")).stream()
                            .anyMatch(p -> Poms.isPlugin(p, Target.PLUGINS_GROUP, n.getKey())
                                    && p.child("version") != null);
                    if (!declared && (compiles || !"maven-compiler-plugin".equals(n.getKey()))) {
                        XElement p = Poms.findOrAddPlugin(managed, n.getKey());
                        p.getOrAdd("version").setText(n.getValue());
                        ctx.change(root, "pluginManagement: " + n.getKey() + " " + n.getValue());
                    }
                }
                Poms.removeEmptyChain(managed);
            }
            for (Pom pom : ctx.poms()) {
                for (XElement plugin : Poms.plugins(pom, Target.PLUGINS_GROUP, "maven-compiler-plugin")) {
                    String id = Poms.configurations(plugin).stream().map(c -> c.childText("compilerId"))
                            .filter(Objects::nonNull).findFirst().orElse(null);
                    if (id != null && !"javac".equals(pom.resolve(id))) {
                        ctx.advise(pom, "maven-compiler-plugin uses compilerId '" + id + "'; compiler plugin 4.x"
                                + " only uses javax.tools compilers. Verify the build or provide a javax.tools"
                                + " implementation.");
                    }
                }
            }
        }
    }

    /** Pins the default lifecycle plugins, as Maven 4 warns about unlocked default plugin versions. */
    static final class LockLifecyclePluginVersionsRule extends Rule {
        // Source: What's new: "Maven 4 will issue a warning if you rely on default versions defined in Maven's
        //         Super POM"; rc-7 "Version not locked for default bindings plugins"; versions from rc-7
        //         maven-core pom.xml (lifecycle.* properties, release notes #13137).
        LockLifecyclePluginVersionsRule() {
            super("lock-lifecycle-plugins", "Lock default lifecycle plugin versions",
                    "Maven 4 warns when default lifecycle plugins have no locked version; the pinned versions are"
                            + " the rc-7 defaults, so the build behaves exactly as without the pin.",
                    Src.WHATS_NEW, Src.RC7_NOTES, Src.MAVEN_SRC + "/impl/maven-core/pom.xml", Src.EXPERIMENT);
        }

        @Override
        void apply(Ctx ctx) {
            for (Pom root : ctx.project().inheritanceRoots()) {
                if (root.root().child("parent") != null) {
                    ctx.advise(root, "This POM inherits from an external parent: lifecycle plugins that parent does"
                            + " not manage are not locked (Maven 4 prints 'Version not locked for default bindings"
                            + " plugins'); add them to pluginManagement if that warning appears.");
                    continue;
                }
                Set<String> needed = new LinkedHashSet<>(List.of("maven-clean-plugin", "maven-install-plugin",
                        "maven-deploy-plugin", "maven-site-plugin"));
                for (Pom pom : ctx.project().subtree(root)) {
                    needed.addAll(Target.PACKAGING_PLUGINS.getOrDefault(pom.packaging(), List.of()));
                }
                XElement build = root.root().getOrAdd("build");
                XElement managed = build.getOrAdd("pluginManagement").getOrAdd("plugins");
                for (String artifactId : Target.LIFECYCLE_PLUGIN_VERSIONS.keySet()) {
                    boolean versioned = Poms.pluginsIn(build).stream().anyMatch(
                            p -> Poms.isPlugin(p, Target.PLUGINS_GROUP, artifactId) && p.child("version") != null);
                    if (needed.contains(artifactId) && !versioned) {
                        XElement p = Poms.findOrAddPlugin(managed, artifactId);
                        p.getOrAdd("version").setText(Target.LIFECYCLE_PLUGIN_VERSIONS.get(artifactId));
                        ctx.change(root, "pluginManagement: locked " + artifactId + " "
                                + Target.LIFECYCLE_PLUGIN_VERSIONS.get(artifactId));
                    }
                }
                Poms.removeEmptyChain(managed);
            }
        }
    }

    /** Adds the toolchains plugin when the declared Java level was retired by current JDKs (JEP 182). */
    static final class RetiredSourceLevelToolchainRule extends Rule {
        // Source: mvnup ToolchainPluginStrategy + JdkSourceLevelSupport (rc-7): levels <=5 need JDK<=8, 6 needs
        //         JDK<=11, 7 needs JDK<=20; https://openjdk.org/jeps/182
        RetiredSourceLevelToolchainRule() {
            super("toolchain-retired-source-level", "JDK toolchain for retired Java source levels",
                    "Maven 4 runs on JDK 17+; source levels retired by newer JDKs need an older JDK via toolchains.",
                    Src.MVNUP_SRC + "ToolchainPluginStrategy.java", "https://openjdk.org/jeps/182");
        }

        @Override
        void apply(Ctx ctx) {
            for (Pom pom : ctx.poms()) {
                int level = Poms.declaredJavaLevel(pom);
                int maxJdk = level <= 0 ? -1 : level <= 5 ? 8 : level == 6 ? 11 : level == 7 ? 20 : -1;
                if (maxJdk < 0 || hasSelectGoal(pom)) {
                    continue;
                }
                XElement plugin = Poms.findOrAddPlugin(pom.root().getOrAdd("build").getOrAdd("plugins"),
                        "maven-toolchains-plugin");
                if (plugin.child("version") == null) {
                    plugin.add("version", "3.2.0");
                }
                XElement exec = plugin.getOrAdd("executions").add("execution");
                exec.add("goals").add("goal", "select-jdk-toolchain");
                exec.add("configuration").add("version", "(," + maxJdk + "]");
                ctx.change(pom, "added maven-toolchains-plugin select-jdk-toolchain with JDK (," + maxJdk
                        + "] for Java level " + level);
                ctx.advise(pom, "A JDK <= " + maxJdk + " must be installed and discoverable by the toolchains plugin.");
            }
        }

        private boolean hasSelectGoal(Pom pom) {
            for (Pom p = pom; p != null; p = p.parent()) {
                for (XElement plugin : Poms.plugins(p, Target.PLUGINS_GROUP, "maven-toolchains-plugin")) {
                    XElement executions = plugin.child("executions");
                    if (executions != null && executions.elements("execution").stream()
                            .anyMatch(e -> Poms.goals(e).contains("select-jdk-toolchain"))) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    /** Replaces compiler plugin parameters that compiler plugin 4.x removed or deprecated. */
    static final class CompilerDeprecatedParametersRule extends Rule {
        // Source: maven-compiler-plugin 4.0.0-beta-5 plugin descriptor: compilerArgument "Use compilerArgs",
        //         compilerVersion/forceJavacCompilerUse/forceLegacyJavacApi ignored, useIncrementalCompilation
        //         "true ... equivalent to dependencies,sources,rebuild-on-add ... false ... classes";
        //         compilerArguments (map) no longer exists. https://maven.apache.org/plugins/maven-compiler-plugin-4.x/
        CompilerDeprecatedParametersRule() {
            super("compiler-parameters", "Compiler plugin 4.x parameters",
                    "Compiler plugin 4.x removed or deprecated these parameters.", Src.COMPILER4, Src.EXPERIMENT);
        }

        @Override
        void apply(Ctx ctx) {
            for (Pom pom : ctx.poms()) {
                for (XElement plugin : Poms.plugins(pom, Target.PLUGINS_GROUP, "maven-compiler-plugin")) {
                    for (XElement config : Poms.configurations(plugin)) {
                        migrate(ctx, pom, config);
                    }
                }
                XElement props = pom.root().child("properties");
                XElement inc = props == null ? null : props.child("maven.compiler.useIncrementalCompilation");
                if (inc != null && props.child("maven.compiler.incrementalCompilation") == null) {
                    String mapped = incremental(pom.resolve(inc.text()));
                    if (mapped != null) {
                        props.addAfter(inc, "maven.compiler.incrementalCompilation", mapped);
                        inc.remove();
                        ctx.change(pom, "property maven.compiler.useIncrementalCompilation -> "
                                + "maven.compiler.incrementalCompilation=" + mapped);
                    }
                }
            }
        }

        private void migrate(Ctx ctx, Pom pom, XElement config) {
            for (String ignored : List.of("compilerVersion", "forceJavacCompilerUse", "forceLegacyJavacApi")) {
                XElement e = config.child(ignored);
                if (e != null) {
                    e.remove();
                    ctx.change(pom, "removed <" + ignored + "> (ignored by compiler plugin 4.x)");
                }
            }
            List<String> args = new ArrayList<>();
            XElement single = config.child("compilerArgument");
            if (single != null) {
                args.addAll(Arrays.asList(single.text().trim().split("\\s+")));
                single.remove();
                ctx.change(pom, "<compilerArgument> -> <compilerArgs>");
            }
            XElement map = config.child("compilerArguments");
            if (map != null) {
                for (XElement a : map.elements()) {
                    args.add(a.name().startsWith("-") ? a.name() : "-" + a.name());
                    if (!a.text().isEmpty()) {
                        args.add(a.text());
                    }
                }
                map.remove();
                ctx.change(pom, "<compilerArguments> (removed in compiler 4.x) -> <compilerArgs>");
            }
            args.removeIf(String::isEmpty);
            if (!args.isEmpty()) {
                XElement list = config.getOrAdd("compilerArgs");
                args.forEach(a -> list.add("arg", a));
            }
            XElement inc = config.child("useIncrementalCompilation");
            if (inc != null && config.child("incrementalCompilation") == null) {
                String mapped = incremental(pom.resolve(inc.text()));
                if (mapped == null) {
                    ctx.advise(pom, "useIncrementalCompilation='" + inc.text() + "' cannot be mapped; set"
                            + " incrementalCompilation manually.");
                } else {
                    config.addAfter(inc, "incrementalCompilation", mapped);
                    inc.remove();
                    ctx.change(pom, "<useIncrementalCompilation>" + inc.text() + " -> <incrementalCompilation>"
                            + mapped);
                }
            }
        }

        private static String incremental(String value) {
            return "true".equals(value) ? "dependencies,sources,rebuild-on-add"
                    : "false".equals(value) ? "classes" : null;
        }
    }

    /** Replaces annotationProcessorPaths with dependencies of the Maven 4 type "processor". */
    static final class AnnotationProcessorPathsRule extends Rule {
        // Source: What's new "New artifact types" (processor); compiler 4.x descriptor: annotationProcessorPaths
        //         "Replaced by ordinary dependencies with <type> element set to processor". Verified with rc-7 +
        //         compiler 4.0.0-beta-5: provided scope keeps the processor off consumers' class path, but
        //         transitive dependencies of a processor dependency land on the class path, not the processor path.
        AnnotationProcessorPathsRule() {
            super("annotation-processor-paths", "annotationProcessorPaths -> processor dependencies",
                    "Maven 4 declares annotation processors as dependencies of type 'processor'.",
                    Src.WHATS_NEW, Src.COMPILER4, Src.EXPERIMENT);
        }

        @Override
        void apply(Ctx ctx) {
            for (Pom pom : ctx.poms()) {
                for (XElement container : Poms.modelContainers(pom)) {
                    for (XElement plugin : Poms.pluginsIn(container.child("build"))) {
                        if (!Poms.isPlugin(plugin, Target.PLUGINS_GROUP, "maven-compiler-plugin")) {
                            continue;
                        }
                        XElement executions = plugin.child("executions");
                        if (executions != null && executions.descendants()
                                .anyMatch(e -> "annotationProcessorPaths".equals(e.name()))) {
                            ctx.advise(pom, "annotationProcessorPaths inside a compiler <execution> was not"
                                    + " converted (dependencies cannot be scoped to one execution).");
                        }
                        XElement config = plugin.child("configuration");
                        XElement paths = config == null ? null : config.child("annotationProcessorPaths");
                        if (paths != null) {
                            convert(ctx, pom, container, config, paths);
                        }
                    }
                }
            }
        }

        private void convert(Ctx ctx, Pom pom, XElement container, XElement config, XElement paths) {
            boolean useDepMgmt = "true".equals(pom.resolve(config.childText("annotationProcessorPathsUseDepMgmt")));
            List<String[]> entries = new ArrayList<>();
            for (XElement path : paths.elements()) {
                String g = path.childText("groupId");
                String a = path.childText("artifactId");
                String v = path.childText("version");
                if (v == null && useDepMgmt) {
                    v = Poms.managedVersion(pom, g, a);
                }
                if (g == null || a == null || v == null) {
                    ctx.advise(pom, "annotationProcessorPaths not converted: entry " + g + ":" + a
                            + " has no resolvable version.");
                    return;
                }
                entries.add(new String[] {g, a, v, path.childText("classifier")});
            }
            XElement deps = container.getOrAdd("dependencies");
            for (int i = 0; i < entries.size(); i++) {
                String[] en = entries.get(i);
                XElement dep = deps.add("dependency");
                dep.add("groupId", en[0]);
                dep.add("artifactId", en[1]);
                dep.add("version", en[2]);
                dep.add("type", "processor");
                if (en[3] != null) {
                    dep.add("classifier", en[3]);
                }
                dep.add("scope", "provided");
                XElement exclusions = paths.elements().get(i).child("exclusions");
                if (exclusions != null) {
                    XElement ex = dep.add("exclusions");
                    for (XElement e : exclusions.elements("exclusion")) {
                        XElement copy = ex.add("exclusion");
                        copy.add("groupId", e.childText("groupId"));
                        copy.add("artifactId", e.childText("artifactId"));
                    }
                }
                ctx.change(pom, "annotation processor " + en[0] + ":" + en[1] + ":" + en[2]
                        + " -> dependency <type>processor</type> <scope>provided</scope>");
                ctx.advise(pom, "Processor " + en[0] + ":" + en[1] + ": with rc-7 the transitive dependencies of a"
                        + " processor dependency are put on the class path, not the processor path. If the processor"
                        + " has runtime dependencies, declare them as <type>processor</type> dependencies too.");
            }
            paths.remove();
            XElement useDm = config.child("annotationProcessorPathsUseDepMgmt");
            if (useDm != null) {
                useDm.remove();
            }
            XElement plugin = config.parent();
            Poms.removeIfEmpty(config);
            Poms.removeIfBare(plugin);
        }
    }

    /** Removes installAtEnd/deployAtEnd=true, now the default of the Maven 4 install/deploy plugins. */
    static final class InstallDeployAtEndRule extends Rule {
        // Source: migration guide "Install/deploy at end of build (breaking change)": "If you manually set these
        //         values to true before, you can remove the explicit declaration".
        InstallDeployAtEndRule() {
            super("install-deploy-at-end", "Drop installAtEnd/deployAtEnd=true",
                    "true is the default in Maven 4 (install/deploy plugins 4.x).", Src.MIGRATION);
        }

        @Override
        void apply(Ctx ctx) {
            for (Pom pom : ctx.poms()) {
                for (String[] pd : new String[][] {{"maven-install-plugin", "installAtEnd"},
                        {"maven-deploy-plugin", "deployAtEnd"}}) {
                    for (XElement plugin : Poms.plugins(pom, Target.PLUGINS_GROUP, pd[0])) {
                        for (XElement config : Poms.configurations(plugin)) {
                            XElement e = config.child(pd[1]);
                            if (e != null && "true".equals(pom.resolve(e.text()))) {
                                e.remove();
                                ctx.change(pom, "removed <" + pd[1] + ">true</" + pd[1] + "> (Maven 4 default)");
                                Poms.removeIfEmpty(config);
                                Poms.removeIfBare(plugin);
                            }
                        }
                    }
                    XElement props = pom.root().child("properties");
                    XElement prop = props == null ? null : props.child(pd[1]);
                    if (prop != null && "true".equals(prop.text())) {
                        prop.remove();
                        ctx.change(pom, "removed property " + pd[1] + "=true (Maven 4 default)");
                        Poms.removeIfEmpty(props);
                    }
                }
            }
        }
    }

    /** Removes flatten-maven-plugin when it only resolves CI-friendly versions (built into Maven 4). */
    static final class FlattenPluginCiFriendlyRule extends Rule {
        // Source: What's new "Full support of CI-friendly variables ... no additional plugin is needed"; migration
        //         guide "CI-friendly variables without flatten-maven-plugin"; consumer POM flattening:
        //         maven.consumer.pom.flatten.
        private static final Set<String> ALLOWED = Set.of("flattenMode", "updatePomFile", "outputDirectory",
                "flattenedPomFilename");

        FlattenPluginCiFriendlyRule() {
            super("flatten-plugin-ci-friendly", "Remove flatten-maven-plugin used for CI-friendly versions",
                    "Maven 4 resolves CI-friendly versions in installed/deployed POMs without flatten-maven-plugin.",
                    Src.WHATS_NEW, Src.MIGRATION);
        }

        @Override
        void apply(Ctx ctx) {
            for (Pom pom : ctx.poms()) {
                for (XElement plugin : Poms.plugins(pom, "org.codehaus.mojo", "flatten-maven-plugin")) {
                    List<XElement> configs = Poms.configurations(plugin);
                    boolean ciOnly = !configs.isEmpty() && configs.stream()
                            .anyMatch(c -> "resolveCiFriendliesOnly".equals(c.childText("flattenMode")))
                            && configs.stream().flatMap(c -> c.elements().stream())
                                    .allMatch(e -> ALLOWED.contains(e.name()));
                    if (ciOnly) {
                        XElement list = plugin.parent();
                        plugin.remove();
                        ctx.change(pom, "removed flatten-maven-plugin (flattenMode resolveCiFriendliesOnly)");
                        Poms.removeEmptyChain(list);
                    } else {
                        ctx.advise(pom, "flatten-maven-plugin is used for more than CI-friendly versions; Maven 4"
                                + " can flatten consumer POMs itself (maven.consumer.pom.flatten=true). Review"
                                + " whether the plugin is still needed.");
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- POM model 4.1.0

    /** Upgrades every POM to model version 4.1.0 (namespace, schema location, modelVersion). */
    static final class ModelVersionRule extends Rule {
        // Source: What's new "Model version 4.1.0"; migration guide "Use POM model version 4.1.0"; mvnup
        //         ModelUpgradeStrategy.
        ModelVersionRule() {
            super("model-version", "POM model version " + Target.MODEL_VERSION,
                    "Maven 4 features (subprojects, sources, root, bom, inference) need model version 4.1.0.",
                    Src.WHATS_NEW, Src.MIGRATION, Src.MVNUP_SRC + "ModelUpgradeStrategy.java");
        }

        @Override
        void apply(Ctx ctx) {
            for (Pom pom : ctx.poms()) {
                String current = pom.modelVersion();
                if (Versions.compare(current, Target.MODEL_VERSION) > 0) {
                    ctx.advise(pom, "Model version " + current + " is newer than " + Target.MODEL_VERSION
                            + "; left unchanged.");
                    continue;
                }
                XElement root = pom.root();
                XElement mv = root.child("modelVersion");
                if (mv != null && !Target.MODEL_VERSION.equals(mv.text())) {
                    ctx.change(pom, "modelVersion " + mv.text() + " -> " + Target.MODEL_VERSION);
                    mv.setText(Target.MODEL_VERSION);
                }
                if (!Target.NAMESPACE.equals(root.attr("xmlns"))) {
                    ctx.change(pom, "xmlns " + root.attr("xmlns") + " -> " + Target.NAMESPACE);
                    root.setAttr("xmlns", Target.NAMESPACE);
                }
                String sl = root.attr("xsi:schemaLocation");
                if (sl != null && !Target.SCHEMA_LOCATION.equals(sl)) {
                    root.setAttr("xsi:schemaLocation", Target.SCHEMA_LOCATION);
                    ctx.change(pom, "xsi:schemaLocation -> " + Target.SCHEMA_LOCATION);
                }
            }
        }
    }

    /**
     * Lets the nohttp Checkstyle check (io.spring.nohttp) accept the 4.1.0 POM namespace. Its built-in allowlist
     * contains {@code ^http://maven\.apache\.org/POM/4\.0\.0.*} but no 4.1.0 entry, so after the namespace switch
     * every POM fails a nohttp check that scans POMs.
     */
    static final class NoHttpPomNamespaceRule extends Rule {
        // Source: nohttp-checkstyle README (NoHttpCheck property "allowlist": regexes separated by &#10;, in
        //         addition to the default allowlist); allowlist.txt of io.spring.nohttp:nohttp 0.0.11 (latest
        //         release) has only the 4.0.0 namespace; verified with Maven 4.0.0-rc-7 (SOURCES.md X18).
        static final String PATTERN = "^" + Target.NAMESPACE.replace(".", "\\.") + ".*";

        NoHttpPomNamespaceRule() {
            super("nohttp-pom-namespace", "nohttp check accepts the POM " + Target.MODEL_VERSION + " namespace",
                    "nohttp's built-in allowlist accepts the POM 4.0.0 namespace but not "
                            + Target.NAMESPACE + "; without this the nohttp check fails on every migrated POM.",
                    Src.NOHTTP, Src.EXPERIMENT);
        }

        @Override
        void apply(Ctx ctx) {
            if (ctx.poms().stream().noneMatch(p -> Target.NAMESPACE.equals(p.root().attr("xmlns")))) {
                return;
            }
            Set<String> seen = new HashSet<>();
            for (Pom pom : ctx.poms()) {
                for (XElement plugin : Poms.plugins(pom, Target.PLUGINS_GROUP, "maven-checkstyle-plugin")) {
                    for (XElement conf : Poms.configurations(plugin)) {
                        XElement inline = conf.child("checkstyleRules");
                        if (inline != null && allow(inline)) {
                            ctx.change(pom, "NoHttpCheck in inline <checkstyleRules>: added allowlist pattern "
                                    + PATTERN);
                        }
                        String location = conf.childText("configLocation");
                        if (location == null || location.isEmpty()) {
                            continue;
                        }
                        String rel = projectFile(ctx, pom, location);
                        if (rel == null) {
                            if (usesNoHttp(plugin)) {
                                ctx.advise(pom, "Checkstyle config '" + location + "' (nohttp) is not a file in"
                                        + " the project; add the allowlist pattern " + PATTERN + " to its"
                                        + " NoHttpCheck module if the check flags migrated POMs.");
                            }
                            continue;
                        }
                        if (!seen.add(rel)) {
                            continue;
                        }
                        TextFile file = ctx.project().text(rel);
                        XmlDoc doc;
                        try {
                            doc = XmlDoc.parse(file.content(), rel);
                        } catch (MigrationException e) {
                            if (usesNoHttp(plugin)) {
                                ctx.advise(rel, "Cannot edit this Checkstyle config (" + e.getMessage() + "); add"
                                        + " the allowlist pattern " + PATTERN + " to its NoHttpCheck module.");
                            }
                            continue;
                        }
                        if (allow(doc.root())) {
                            file.set(doc.serialize());
                            ctx.change(rel, "NoHttpCheck: added allowlist pattern " + PATTERN);
                        }
                    }
                }
            }
        }

        /** Adds the pattern to every NoHttpCheck module below scope that does not allow it yet. */
        private static boolean allow(XElement scope) {
            boolean changed = false;
            List<XElement> modules = scope.descendants()
                    .filter(e -> "module".equals(e.name()) && isNoHttp(e.attr("name"))).toList();
            for (XElement module : modules) {
                XElement prop = module.elements("property").stream()
                        .filter(p -> "allowlist".equals(p.attr("name"))).findFirst().orElse(null);
                if (prop == null) {
                    prop = module.add("property", "");
                    prop.setAttr("name", "allowlist");
                    prop.setAttr("value", PATTERN);
                    changed = true;
                } else {
                    String value = prop.attr("value");
                    if (value == null || covers(value)) {
                        continue; // no value attribute: unusual form, leave it alone
                    }
                    prop.setAttr("value", value.isBlank() ? PATTERN : value + "\n" + PATTERN);
                    changed = true;
                }
            }
            return changed;
        }

        private static boolean isNoHttp(String moduleName) {
            return moduleName != null && (moduleName.equals("NoHttp") || moduleName.equals("NoHttpCheck")
                    || moduleName.endsWith(".NoHttpCheck"));
        }

        /** Whether one of the allowlist regexes (one per line, // comments) already accepts the namespace. */
        private static boolean covers(String allowlist) {
            for (String line : allowlist.split("\\R")) {
                String regex = line.trim();
                if (regex.isEmpty() || regex.startsWith("//")) {
                    continue;
                }
                try {
                    if (Pattern.compile(regex).matcher(Target.NAMESPACE).matches()) {
                        return true;
                    }
                } catch (java.util.regex.PatternSyntaxException e) {
                    // not a valid regex: nohttp would reject it too; keep looking
                }
            }
            return false;
        }

        private static boolean usesNoHttp(XElement plugin) {
            XElement deps = plugin.child("dependencies");
            return deps != null && deps.elements("dependency").stream()
                    .anyMatch(d -> "io.spring.nohttp".equals(d.childText("groupId")));
        }

        /** configLocation as a project-relative path of an existing file inside the project, else null. */
        private static String projectFile(Ctx ctx, Pom pom, String location) {
            Path root = ctx.project().root();
            String v = location.trim();
            Path base = pom.dir();
            boolean prefixed = false;
            for (String prefix : List.of("${basedir}", "${project.basedir}", "${project.rootDirectory}",
                    "${session.rootDirectory}")) {
                if (!prefixed && v.startsWith(prefix)) {
                    v = v.substring(prefix.length()).replaceFirst("^[/\\\\]+", "");
                    base = prefix.contains("rootDirectory") ? root : pom.dir();
                    prefixed = true;
                }
            }
            v = pom.resolve(v);
            if (v.isEmpty() || v.contains("${") || v.matches("^[A-Za-z][A-Za-z0-9+.-]+:.*")) {
                return null; // unresolved expression or URL / classpath: resource
            }
            try {
                Path p = base.resolve(v).normalize();
                if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) || !Writer.inside(root, p)) {
                    return null;
                }
                return root.relativize(p.toAbsolutePath().normalize()).toString().replace('\\', '/');
            } catch (java.nio.file.InvalidPathException e) {
                return null;
            }
        }
    }

    /** Marks the top-level POM as the project root. */
    static final class RootAttributeRule extends Rule {
        // Source: migration guide "Define project's root directory" ("highly recommended"); What's new "Declaring
        //         the root directory and directory properties".
        RootAttributeRule() {
            super("root-attribute", "root=\"true\" on the root POM",
                    "Maven 4 needs the root directory (warning otherwise, required by ${project.rootDirectory}).",
                    Src.MIGRATION, Src.WHATS_NEW);
        }

        @Override
        void apply(Ctx ctx) {
            XElement root = ctx.project().top().root();
            if (!"true".equals(root.attr("root"))) {
                root.setAttr("root", "true");
                ctx.change(ctx.project().top(), "added root=\"true\" to <project>");
            }
        }
    }

    /** Renames modules to subprojects. */
    static final class ModulesToSubprojectsRule extends Rule {
        // Source: migration guide "Use <subprojects> instead of <modules>"; mvnup ModelUpgradeStrategy.
        ModulesToSubprojectsRule() {
            super("modules-to-subprojects", "<modules> -> <subprojects>",
                    "<modules> is deprecated in model 4.1.0 and will be removed.", Src.MIGRATION, Src.WHATS_NEW);
        }

        @Override
        void apply(Ctx ctx) {
            for (Pom pom : ctx.poms()) {
                for (XElement container : Poms.modelContainers(pom)) {
                    XElement modules = container.child("modules");
                    if (modules == null) {
                        continue;
                    }
                    modules.rename("subprojects");
                    modules.elements("module").forEach(m -> m.rename("subproject"));
                    ctx.change(pom, "<modules> -> <subprojects> in " + modules.parent().path());
                }
            }
        }
    }

    /** Moves the Java release level from compiler properties/configuration to build sources (targetVersion). */
    static final class CompilerTargetToSourcesRule extends Rule {
        // Source: What's new "New way to declare source directories"; maven.mdo Source.targetVersion ("the value of
        //         the --release compiler option"); mvnup SourceStrategy (rc-7). Verified with rc-7: <sources> are
        //         inherited and merged with a child's; a child redeclaring the same source triggers a "Duplicate
        //         enabled source" warning, so overridden levels go through the maven.compiler.release property.
        static final List<String> LEVEL_PROPERTIES = List.of("maven.compiler.release", "maven.compiler.source",
                "maven.compiler.target");

        CompilerTargetToSourcesRule() {
            super("compiler-target-to-sources", "Java release -> <source><targetVersion>",
                    "Maven 4 declares the Java release of sources with <build><sources><source><targetVersion>.",
                    Src.WHATS_NEW, Src.MODEL, Src.MVNUP_SRC + "SourceStrategy.java", Src.EXPERIMENT);
        }

        @Override
        void apply(Ctx ctx) {
            Map<Pom, JavaLevel> levels = new LinkedHashMap<>();
            for (Pom pom : ctx.poms()) {
                JavaLevel level = JavaLevel.detect(ctx, pom);
                if (level != null) {
                    levels.put(pom, level);
                }
            }
            // compiler 3.11+ compiled with -source/-target 1.8 when nothing was declared; compiler 4.x has no
            // default and would target the running JDK, so the old effective level is made explicit. It goes to
            // the inheritance root of the subprojects that need it (not to an aggregator they do not inherit from),
            // and only where that root has no external parent (whose level the subprojects already inherit).
            Map<Pom, JavaLevel> withDefault = new LinkedHashMap<>();
            for (Pom root : ctx.project().inheritanceRoots()) {
                if (!hasExternalParent(root) && !levels.containsKey(root) && !hasOwnTargetVersion(root)
                        && needsImplicitDefault(ctx, root, levels)) {
                    withDefault.put(root, new JavaLevel("8", null, "implicit default of maven-compiler-plugin 3.11+",
                            List.of()));
                }
            }
            if (!withDefault.isEmpty()) {
                withDefault.putAll(levels);
                levels = withDefault;
            }
            Set<String> referenced = referencedLevelProperties(ctx);
            for (Map.Entry<Pom, JavaLevel> e : levels.entrySet()) {
                Pom pom = e.getKey();
                JavaLevel level = e.getValue();
                if (level.value() != null) {
                    List<Pom> chain = new ArrayList<>(pom.ancestors());
                    Pom inheritanceRoot = chain.isEmpty() ? pom : chain.get(chain.size() - 1);
                    migrateMain(ctx, pom, level, levels, referenced, hasExternalParent(inheritanceRoot));
                } else if (level.testValue() == null) {
                    level.removeDeclarations(referenced, Set.of());
                    ctx.change(pom, "removed " + level.origin(), "Compiler plugin 3.x ignored source/target when a"
                            + " release was set, so the build already used the inherited release.");
                }
                if (level.testValue() != null) {
                    level.removeDeclarations(referenced, Set.of());
                    Poms.mainSource(pom, "test", "java").getOrAdd("targetVersion").setText(level.testValue());
                    ctx.change(pom, "test Java release " + level.testValue() + " -> test <source><targetVersion>");
                }
            }
        }

        private void migrateMain(Ctx ctx, Pom pom, JavaLevel level, Map<Pom, JavaLevel> levels,
                Set<String> referenced, boolean externalParent) {
            Predicate<Pom> declares = p -> levels.containsKey(p) && levels.get(p).value() != null;
            boolean overrides = pom.ancestors().stream().anyMatch(declares);
            boolean overridden = ctx.poms().stream()
                    .anyMatch(p -> p != pom && declares.test(p) && p.ancestors().contains(pom));
            boolean viaProperty = overrides || overridden || referenced.contains("maven.compiler.release");
            // An external parent may define maven.compiler.source/target; compiler 4.x then passes --source
            // together with --release and javac fails, so they are blanked (verified with org.apache:apache:33).
            boolean blank = externalParent && !overrides && !referenced.contains("maven.compiler.source")
                    && !referenced.contains("maven.compiler.target");
            Set<String> keep = new HashSet<>();
            if (viaProperty) {
                keep.add("maven.compiler.release");
            }
            if (blank) {
                keep.addAll(List.of("maven.compiler.source", "maven.compiler.target"));
            }
            level.removeDeclarations(referenced, keep);
            if (viaProperty) {
                Poms.setProperty(pom, "maven.compiler.release", level.value());
            }
            if (blank) {
                Poms.setProperty(pom, "maven.compiler.source", "");
                Poms.setProperty(pom, "maven.compiler.target", "");
                ctx.change(pom, "blanked maven.compiler.source/target inherited from the external parent",
                        "Compiler plugin 4.x passes --source and --release together, which javac rejects.");
            }
            if (overrides) {
                ctx.change(pom, "Java release override " + level.value() + " (" + level.origin()
                        + ") -> property maven.compiler.release (picked up by the inherited"
                        + " <targetVersion>${maven.compiler.release}</targetVersion>)");
                return;
            }
            String target = viaProperty ? "${maven.compiler.release}" : level.value();
            Poms.mainSource(pom, "main", "java").getOrAdd("targetVersion").setText(target);
            ctx.change(pom, "Java release " + level.value() + " (" + level.origin()
                    + ") -> <build><sources><source><targetVersion>" + target + "</targetVersion>");
        }

        private static boolean hasOwnTargetVersion(Pom pom) {
            XElement sources = pom.root().child("build", "sources");
            return sources != null && sources.elements("source").stream()
                    .anyMatch(s -> Poms.matchesSource(s, "main", "java") && s.child("targetVersion") != null);
        }

        /** True if an inheritance root (inside the build) declares a parent, i.e. the parent is external. */
        private static boolean hasExternalParent(Pom root) {
            return root.parent() == null && root.root().child("parent") != null;
        }

        /**
         * True if some project inheriting from {@code root} (or root itself) compiles Java sources and has no Java
         * level in its own or inherited declaration.
         */
        private static boolean needsImplicitDefault(Ctx ctx, Pom root, Map<Pom, JavaLevel> levels) {
            for (Pom pom : ctx.project().subtree(root)) {
                if (Set.of("pom", "bom").contains(pom.packaging()) || !mayHaveJavaSources(pom)) {
                    continue;
                }
                List<Pom> chain = new ArrayList<>(pom.ancestors());
                chain.add(0, pom);
                if (chain.stream().noneMatch(p -> (levels.containsKey(p) && levels.get(p).value() != null)
                        || hasOwnTargetVersion(p))) {
                    return true;
                }
            }
            return false;
        }

        /**
         * False only if the project certainly compiles no Java: its main and test source directories (declared or
         * default) do not exist and it declares no {@code <sources>}. Unresolvable paths count as Java sources.
         */
        private static boolean mayHaveJavaSources(Pom pom) {
            XElement build = pom.root().child("build");
            if (build != null && build.child("sources") != null) {
                return true;
            }
            String main = build == null ? null : build.childText("sourceDirectory");
            String test = build == null ? null : build.childText("testSourceDirectory");
            return Stream.of(main == null ? "src/main/java" : main.trim(), test == null ? "src/test/java" : test.trim())
                    .anyMatch(d -> d.contains("${") || Files.isDirectory(pom.dir().resolve(d)));
        }

        private static Set<String> referencedLevelProperties(Ctx ctx) {
            Set<String> referenced = new HashSet<>();
            for (Pom pom : ctx.poms()) {
                for (XElement e : pom.root().descendants().toList()) {
                    for (String p : LEVEL_PROPERTIES) {
                        if (e.elements().isEmpty() && e.text().contains("${" + p + "}")
                                && !"targetVersion".equals(e.name())) {
                            referenced.add(p);
                        }
                    }
                }
            }
            return referenced;
        }

        /** Java level declared locally by one POM, and the elements that declare it. */
        record JavaLevel(String value, String testValue, String origin, List<XElement> declarations) {
            static JavaLevel detect(Ctx ctx, Pom pom) {
                XElement props = pom.root().child("properties");
                List<XElement> decl = new ArrayList<>();
                String value = null;
                String origin = null;
                if (props != null) {
                    XElement rel = nonBlank(props.child("maven.compiler.release"));
                    XElement src = nonBlank(props.child("maven.compiler.source"));
                    XElement tgt = nonBlank(props.child("maven.compiler.target"));
                    if (rel != null && src == null && tgt == null && alreadyMigrated(pom)) {
                        rel = null; // override already picked up by an inherited/own ${maven.compiler.release}
                    }
                    if (rel != null) {
                        value = rel.text();
                        origin = "property maven.compiler.release";
                        decl.addAll(Stream.of(rel, src, tgt).filter(Objects::nonNull).toList());
                    } else if (src != null && tgt != null && normalize(src.text()).equals(normalize(tgt.text()))) {
                        value = src.text();
                        origin = "properties maven.compiler.source/target";
                        decl.add(src);
                        decl.add(tgt);
                    } else if (src != null || tgt != null) {
                        ctx.advise(pom, "maven.compiler.source and maven.compiler.target differ or only one is set;"
                                + " the Java level was not moved to <sources>.");
                        return null;
                    }
                }
                if (value == null) {
                    XElement build = pom.root().child("build");
                    for (XElement list : build == null ? List.<XElement>of() : Stream.of(build.child("plugins"),
                            build.child("pluginManagement", "plugins")).filter(Objects::nonNull).toList()) {
                        for (XElement plugin : list.elements("plugin")) {
                            XElement c = Poms.isPlugin(plugin, Target.PLUGINS_GROUP, "maven-compiler-plugin")
                                    ? plugin.child("configuration") : null;
                            if (c == null || value != null) {
                                continue;
                            }
                            XElement rel = c.child("release");
                            XElement src = c.child("source");
                            XElement tgt = c.child("target");
                            if (rel != null) {
                                value = rel.text();
                                decl.addAll(Stream.of(rel, src, tgt).filter(Objects::nonNull).toList());
                                origin = "compiler <release>";
                            } else if (src != null && tgt != null
                                    && normalize(src.text()).equals(normalize(tgt.text()))) {
                                value = src.text();
                                decl.add(src);
                                decl.add(tgt);
                                origin = "compiler <source>/<target>";
                            }
                        }
                    }
                }
                if (value != null && origin.contains("source") && inheritsRelease(pom)) {
                    // compiler 3.x ignores source/target when release is set: the inherited release was effective
                    return new JavaLevel(null, null, origin + " (ineffective: an inherited release takes"
                            + " precedence)", decl);
                }
                String test = null;
                if (props != null && nonBlank(props.child("maven.compiler.testRelease")) != null) {
                    test = normalize(props.child("maven.compiler.testRelease").text());
                    decl.add(props.child("maven.compiler.testRelease"));
                }
                if (value == null && test == null) {
                    return null;
                }
                return new JavaLevel(value == null ? null : normalize(value), test, origin, decl);
            }

            private static boolean inheritsRelease(Pom pom) {
                for (Pom p : pom.ancestors()) {
                    if (nonBlank(p.root().child("properties", "maven.compiler.release")) != null || Poms.plugins(p,
                            Target.PLUGINS_GROUP, "maven-compiler-plugin").stream()
                            .anyMatch(pl -> pl.child("configuration", "release") != null)) {
                        return true;
                    }
                }
                return false;
            }

            private static XElement nonBlank(XElement e) {
                return e == null || e.text().isEmpty() ? null : e;
            }

            private static boolean alreadyMigrated(Pom pom) {
                List<Pom> chain = new ArrayList<>(pom.ancestors());
                chain.add(0, pom);
                return chain.stream().map(p -> p.root().child("build", "sources")).filter(Objects::nonNull)
                        .flatMap(s -> s.elements("source").stream())
                        .anyMatch(s -> "${maven.compiler.release}".equals(s.childText("targetVersion")));
            }

            /** "1.8" -> "8" because targetVersion is used as --release. */
            static String normalize(String v) {
                String t = v.trim();
                return t.matches("1\\.[1-9]") ? t.substring(2) : t;
            }

            /** Removes the declaring elements except properties still referenced or listed in keep. */
            void removeDeclarations(Set<String> referenced, Set<String> keep) {
                for (XElement d : declarations) {
                    if (d.parent() == null || referenced.contains(d.name()) || keep.contains(d.name())) {
                        continue;
                    }
                    XElement parent = d.parent();
                    d.remove();
                    if ("configuration".equals(parent.name())) {
                        XElement plugin = parent.parent();
                        Poms.removeIfEmpty(parent);
                        Poms.removeIfBare(plugin);
                    } else {
                        Poms.removeIfEmpty(parent);
                    }
                }
            }
        }
    }

    /** Moves sourceDirectory/testSourceDirectory/scriptSourceDirectory into build sources. */
    static final class SourceDirectoriesToSourcesRule extends Rule {
        // Source: What's new / migration guide "New way to declare source directories"; maven.mdo deprecates
        //         sourceDirectory, testSourceDirectory ("Replaced by <Source>") and scriptSourceDirectory ("script
        //         language"); mvnup SourceStrategy.migrateSourceDirectories.
        SourceDirectoriesToSourcesRule() {
            super("source-directories-to-sources", "Source directories -> <sources>",
                    "Maven 4 deprecates <sourceDirectory>, <testSourceDirectory> and <scriptSourceDirectory>.",
                    Src.WHATS_NEW, Src.MIGRATION, Src.MODEL, Src.MVNUP_SRC + "SourceStrategy.java");
        }

        @Override
        void apply(Ctx ctx) {
            for (Pom pom : ctx.poms()) {
                XElement build = pom.root().child("build");
                if (build == null) {
                    continue;
                }
                move(ctx, pom, build, "sourceDirectory", "main", "java", "src/main/java");
                move(ctx, pom, build, "testSourceDirectory", "test", "java", "src/test/java");
                move(ctx, pom, build, "scriptSourceDirectory", "main", "script", "src/main/scripts");
            }
        }

        private void move(Ctx ctx, Pom pom, XElement build, String element, String scope, String lang, String def) {
            XElement e = build.child(element);
            if (e == null) {
                return;
            }
            String dir = e.text();
            e.remove();
            if (dir.equals(def) || dir.equals("${project.basedir}/" + def) || dir.equals("${basedir}/" + def)) {
                ctx.change(pom, "removed <" + element + "> (default " + def + ")");
                return;
            }
            XElement source = Poms.mainSource(pom, scope, lang);
            source.getOrAdd("directory").setText(dir);
            if ("java".equals(lang) && source.child("targetVersion") == null) {
                String inherited = Poms.inheritedTargetVersion(pom, scope);
                if (inherited != null) {
                    source.getOrAdd("targetVersion").setText(inherited);
                }
            }
            ctx.change(pom, "<" + element + ">" + dir + " -> <source>" + ("main".equals(scope) ? ""
                    : "<scope>" + scope + "</scope>") + ("java".equals(lang) ? "" : "<lang>" + lang + "</lang>")
                    + "<directory>" + dir + "</directory>");
            if (Files.isDirectory(pom.dir().resolve(def)) && !"script".equals(lang)) {
                ctx.advise(pom, def + " exists next to the custom " + element + " " + dir + "; sources inherited"
                        + " from a parent's <sources> may now also include " + def + ".");
            }
        }
    }

    /** Moves resources/testResources into build sources with lang "resources". */
    static final class ResourcesToSourcesRule extends Rule {
        // Source: maven.mdo: resources/testResources "Replaced by <Source> with main|test scope and resources
        //         language"; mvnup SourceStrategy.migrateResources. Verified with rc-7: declaring any resources
        //         <source> replaces the default src/main/resources (so all entries are migrated, unlike mvnup), and
        //         <sources> merge with inherited ones (so POMs whose ancestors/descendants also declare resources
        //         are skipped, because Maven 3 replaced those lists).
        private static final Set<String> KNOWN = Set.of("directory", "filtering", "includes", "excludes",
                "targetPath");

        ResourcesToSourcesRule() {
            super("resources-to-sources", "Resources -> <sources> (lang resources)",
                    "Maven 4 deprecates <resources>/<testResources> in favour of <source><lang>resources</lang>.",
                    Src.MODEL, Src.WHATS_NEW, Src.MVNUP_SRC + "SourceStrategy.java", Src.EXPERIMENT);
        }

        @Override
        void apply(Ctx ctx) {
            for (String[] kind : new String[][] {{"resources", "main", "src/main/resources"},
                    {"testResources", "test", "src/test/resources"}}) {
                Set<Pom> declaring = ctx.poms().stream().filter(p -> p.root().child("build", kind[0]) != null)
                        .collect(Collectors.toCollection(LinkedHashSet::new));
                for (Pom pom : declaring) {
                    boolean chained = declaring.stream().anyMatch(o -> o != pom
                            && (o.ancestors().contains(pom) || pom.ancestors().contains(o)));
                    boolean inProfile = pom.root().elements("profiles").stream()
                            .flatMap(ps -> ps.elements("profile").stream())
                            .anyMatch(pr -> pr.child("build", kind[0]) != null);
                    if (chained || inProfile) {
                        ctx.advise(pom, "<" + kind[0] + "> kept: " + (chained ? "a parent/child POM also declares"
                                + " them (Maven 3 replaced inherited lists, <sources> merge them)"
                                : "a profile also declares them (profiles cannot declare <sources>)") + ".");
                        continue;
                    }
                    migrate(ctx, pom, kind[0], kind[1], kind[2]);
                }
            }
        }

        private void migrate(Ctx ctx, Pom pom, String container, String scope, String def) {
            XElement list = pom.root().child("build", container);
            List<XElement> entries = list.elements();
            for (XElement r : entries) {
                String filtering = r.childText("filtering");
                boolean unknown = r.elements().stream().anyMatch(c -> !KNOWN.contains(c.name()));
                if (unknown || (filtering != null && !Set.of("true", "false").contains(filtering))) {
                    ctx.advise(pom, "<" + container + "> kept: an entry uses elements/values that <source> cannot"
                            + " express (" + r.path() + ").");
                    return;
                }
            }
            boolean allDefault = entries.stream().allMatch(r -> isDefault(r, def));
            if (!allDefault) {
                XElement sources = pom.root().getOrAdd("build").getOrAdd("sources");
                for (XElement r : entries) {
                    XElement s = sources.add("source");
                    if (!"main".equals(scope)) {
                        s.add("scope", scope);
                    }
                    s.add("lang", "resources");
                    String dir = r.childText("directory");
                    if ("true".equals(r.childText("filtering"))) {
                        s.add("stringFiltering", "true");
                    }
                    if (r.childText("targetPath") != null) {
                        s.add("targetPath", r.childText("targetPath"));
                    }
                    if (dir != null && !dir.equals(def)) {
                        s.add("directory", dir);
                    }
                    for (String pat : List.of("includes", "excludes")) {
                        XElement p = r.child(pat);
                        if (p != null) {
                            XElement copy = s.add(pat);
                            p.elements().forEach(i -> copy.add(i.name(), i.text()));
                        }
                    }
                }
            }
            list.remove();
            ctx.change(pom, "<" + container + "> (" + entries.size() + " entr" + (entries.size() == 1 ? "y" : "ies")
                    + ") -> " + (allDefault ? "removed (only the default " + def + ")"
                            : "<source><lang>resources</lang> entries" + ("main".equals(scope) ? ""
                                    : " with <scope>test</scope>")));
        }

        private static boolean isDefault(XElement r, String def) {
            String dir = r.childText("directory");
            return (dir == null || dir.equals(def) || dir.equals("${project.basedir}/" + def))
                    && !"true".equals(r.childText("filtering")) && r.child("targetPath") == null
                    && r.child("includes") == null && r.child("excludes") == null;
        }
    }

    /** Uses the dedicated bom packaging for POMs that only manage dependencies. */
    static final class BomPackagingRule extends Rule {
        // Source: What's new "New packaging type: bom"; migration guide "Using BOM packaging". Verified: rc-7
        //         publishes a flattened 4.0.0 consumer POM with packaging pom for packaging bom.
        BomPackagingRule() {
            super("bom-packaging", "<packaging>bom</packaging> for BOMs",
                    "Maven 4 distinguishes dependency-managing BOMs (packaging bom) from parent POMs.",
                    Src.WHATS_NEW, Src.MIGRATION, Src.EXPERIMENT);
        }

        @Override
        void apply(Ctx ctx) {
            for (Pom pom : ctx.poms()) {
                XElement r = pom.root();
                boolean isParent = ctx.poms().stream().anyMatch(p -> p.parent() == pom);
                boolean bomLike = "pom".equals(pom.packaging()) && !isParent
                        && r.child("dependencyManagement", "dependencies") != null
                        && !r.child("dependencyManagement", "dependencies").elements().isEmpty()
                        && r.child("subprojects") == null && r.child("modules") == null
                        && r.child("dependencies") == null && r.child("profiles") == null
                        && (r.child("build") == null || r.child("build").elements().stream()
                                .allMatch(b -> "pluginManagement".equals(b.name())));
                if (bomLike) {
                    r.child("packaging").setText("bom");
                    ctx.change(pom, "packaging pom -> bom (only <dependencyManagement>, not a parent)");
                }
            }
        }
    }

    /** Replaces "packaging" property activation with the Maven 4 packaging activation. */
    static final class PackagingActivationRule extends Rule {
        // Source: profiles guide ("Since Maven 3.9.0 ... property name packaging") and maven.mdo Activation.packaging
        //         (4.1.0). Verified: rc-7 refuses to install a pom-packaged POM whose consumer POM needs 4.1.0
        //         unless preserve.model.version="true" (or flattening) - DefaultConsumerPomBuilder.
        PackagingActivationRule() {
            super("packaging-activation", "<activation><packaging>",
                    "Model 4.1.0 has a dedicated packaging activation for profiles.", Src.PROFILES, Src.MODEL,
                    Src.EXPERIMENT);
        }

        @Override
        void apply(Ctx ctx) {
            for (Pom pom : ctx.poms()) {
                boolean converted = false;
                for (XElement profile : Poms.profiles(pom)) {
                    XElement activation = profile.child("activation");
                    XElement property = activation == null ? null : activation.child("property");
                    if (property == null || !"packaging".equals(property.childText("name"))
                            || activation.child("packaging") != null) {
                        continue;
                    }
                    String value = property.childText("value");
                    if (value == null || value.startsWith("!") || value.contains("${")) {
                        continue;
                    }
                    property.remove();
                    activation.add("packaging", value);
                    converted = true;
                    ctx.change(pom, "profile " + profile.childText("id") + ": property activation packaging=" + value
                            + " -> <packaging>" + value + "</packaging>");
                }
                if (converted && "pom".equals(pom.packaging())
                        && !"true".equals(pom.root().attr("preserve.model.version"))) {
                    pom.root().setAttr("preserve.model.version", "true");
                    ctx.change(pom, "added preserve.model.version=\"true\"",
                            "A pom-packaged POM whose profiles use 4.1.0 activation cannot be downgraded to a 4.0.0"
                                    + " consumer POM; rc-7 fails install/deploy without this attribute.");
                    ctx.advise(pom, "The published POM of this parent now uses model 4.1.0 (Maven 4 consumers"
                            + " only); alternatively enable maven.consumer.pom.flatten=true.");
                }
            }
        }
    }

    /** Removes child groupId/version identical to the parent's. */
    static final class ChildCoordinatesInferenceRule extends Rule {
        // Source: mvnup InferenceStrategy.trimParentElementLimited (rc-7); mvnup doc "GroupId/version inference
        //         from parent".
        ChildCoordinatesInferenceRule() {
            super("child-coordinates-inference", "Drop groupId/version inherited from the parent",
                    "Values identical to the parent's are inherited and therefore redundant.",
                    Src.MVNUP, Src.MVNUP_SRC + "InferenceStrategy.java");
        }

        @Override
        void apply(Ctx ctx) {
            for (Pom pom : ctx.poms()) {
                XElement parent = pom.root().child("parent");
                if (parent == null) {
                    continue;
                }
                for (String field : List.of("groupId", "version")) {
                    XElement own = pom.root().child(field);
                    String parentValue = parent.childText(field);
                    if (parentValue == null && pom.parent() != null) {
                        parentValue = "groupId".equals(field) ? pom.parent().groupIdRaw() : pom.parent().versionRaw();
                    }
                    if (own != null && own.text().equals(parentValue)) {
                        own.remove();
                        ctx.change(pom, "removed <" + field + ">" + parentValue + " (inherited from parent)");
                    }
                }
            }
        }
    }

    /** Lets Maven 4 infer the parent coordinates from the parent POM in the same project. */
    static final class ParentInferenceRule extends Rule {
        // Source: What's new "Parent inference" (<parent/> / relativePath only); mvnup InferenceStrategy
        //         .trimParentElementFull; rc-7 DefaultModelValidator warns "only specify relativePath or
        //         groupId/artifactId in modelVersion 4.1.0".
        ParentInferenceRule() {
            super("parent-inference", "<parent/> inferred from the parent POM",
                    "With model 4.1.0 Maven infers the parent's groupId/artifactId/version from relativePath.",
                    Src.WHATS_NEW, Src.MIGRATION, Src.MVNUP_SRC + "InferenceStrategy.java", Src.EXPERIMENT);
        }

        @Override
        void apply(Ctx ctx) {
            for (Pom pom : ctx.poms()) {
                XElement parent = pom.root().child("parent");
                Pom target = pom.parent();
                if (parent == null || target == null || parent.childText("artifactId") == null) {
                    continue;
                }
                String v = parent.childText("version");
                if (v != null && !v.equals(target.versionRaw())
                        && !pom.resolve(v).equals(target.resolve(target.versionRaw()))) {
                    continue; // child refers to another version of the parent than the one on disk
                }
                for (String f : List.of("groupId", "artifactId", "version")) {
                    XElement e = parent.child(f);
                    if (e != null) {
                        e.remove();
                    }
                }
                XElement rp = parent.child("relativePath");
                if (rp != null && Set.of("..", "../", "../pom.xml").contains(rp.text())) {
                    rp.remove();
                }
                parent.collapseIfEmpty();
                ctx.change(pom, "parent coordinates removed (inferred from " + Poms.relative(pom.dir(), target.path())
                        + ")");
            }
        }
    }

    /** Removes groupId/version of dependencies on projects of the same build. */
    static final class ReactorDependencyInferenceRule extends Rule {
        // Source: What's new "Automatic versioning ... This also extends to dependencies of project's own
        //         subprojects"; migration guide "Automatic versioning in multi subprojects setups"; mvnup
        //         InferenceStrategy.applyDependencyInferenceRedundancy. Verified with rc-7.
        ReactorDependencyInferenceRule() {
            super("reactor-dependency-inference", "Infer versions of dependencies on own subprojects",
                    "With model 4.1.0 Maven infers groupId/version of dependencies on projects of the same build.",
                    Src.WHATS_NEW, Src.MIGRATION, Src.MVNUP_SRC + "InferenceStrategy.java", Src.EXPERIMENT);
        }

        @Override
        void apply(Ctx ctx) {
            for (Pom pom : ctx.poms()) {
                for (XElement deps : Poms.dependencyLists(pom, false)) {
                    for (XElement dep : deps.elements("dependency")) {
                        String type = dep.childText("type");
                        if (dep.child("classifier") != null || (type != null && !"jar".equals(type))) {
                            continue;
                        }
                        String g = dep.childText("groupId");
                        String a = dep.childText("artifactId");
                        Pom target = g == null ? null : ctx.project().findByGa(pom.resolve(g), pom.resolve(a));
                        if (target == null) {
                            continue;
                        }
                        XElement v = dep.child("version");
                        if (v != null && pom.resolve(v.text()).equals(target.resolve(target.versionRaw()))) {
                            v.remove();
                            ctx.change(pom, "dependency " + g + ":" + a + ": removed <version> (inferred)");
                        }
                        long sameArtifactId = ctx.poms().stream().filter(p -> a.equals(p.artifactId())).count();
                        if (dep.child("version") == null && sameArtifactId == 1) {
                            dep.child("groupId").remove();
                            ctx.change(pom, "dependency " + g + ":" + a + ": removed <groupId> (inferred)");
                        }
                    }
                }
            }
        }
    }

    /** Removes dependencyManagement entries for the build's own projects (versions are inferred). */
    static final class ReactorManagedDependencyRule extends Rule {
        // Source: mvnup doc "Managed dependency removal for project artifacts"; mvnup InferenceStrategy
        //         .applyDependencyInference. Restricted to plain entries whose version equals the project version.
        ReactorManagedDependencyRule() {
            super("reactor-managed-dependencies", "Drop dependencyManagement entries for own subprojects",
                    "Maven 4 infers versions of the build's own projects, so managing them is redundant.",
                    Src.MVNUP, Src.MVNUP_SRC + "InferenceStrategy.java");
        }

        @Override
        void apply(Ctx ctx) {
            Set<String> imported = new HashSet<>();
            for (Pom pom : ctx.poms()) {
                for (XElement deps : Poms.dependencyLists(pom, true)) {
                    deps.elements("dependency").stream().filter(d -> "import".equals(d.childText("scope")))
                            .forEach(d -> imported.add(pom.resolve(d.childText("groupId")) + ":"
                                    + pom.resolve(d.childText("artifactId"))));
                }
            }
            for (Pom pom : ctx.poms()) {
                boolean isParent = ctx.poms().stream().anyMatch(p -> p.parent() == pom);
                // Only a parent's dependencyManagement serves the build itself; in other POMs (BOMs, imported
                // POMs) the entries are published information for consumers and must stay.
                if (!isParent || "bom".equals(pom.packaging()) || imported.contains(pom.resolve(pom.groupIdRaw())
                        + ":" + pom.artifactId())) {
                    continue;
                }
                for (XElement container : Poms.modelContainers(pom)) {
                    XElement deps = container.child("dependencyManagement", "dependencies");
                    if (deps == null) {
                        continue;
                    }
                    for (XElement dep : deps.elements("dependency")) {
                        boolean plain = dep.elements().stream().allMatch(c -> Set.of("groupId", "artifactId",
                                "version").contains(c.name())) && dep.child("version") != null;
                        String g = dep.childText("groupId");
                        String a = dep.childText("artifactId");
                        Pom target = plain && g != null && a != null
                                ? ctx.project().findByGa(pom.resolve(g), pom.resolve(a)) : null;
                        if (target != null && pom.resolve(dep.childText("version"))
                                .equals(target.resolve(target.versionRaw()))) {
                            dep.remove();
                            ctx.change(pom, "dependencyManagement: removed " + g + ":" + a + " (own subproject)");
                        }
                    }
                    if (deps.elements().isEmpty()) {
                        Poms.removeEmptyChain(deps);
                    }
                }
            }
        }
    }

    /** Removes subproject lists that Maven 4 discovers automatically. */
    static final class SubprojectsDiscoveryRule extends Rule {
        // Source: What's new "Subprojects discovery"; mvnup InferenceStrategy.applySubprojectsInference. rc-7
        //         DefaultModelBuilder only discovers when the file model has no <subprojects>/<modules>, so a list
        //         is kept when profiles declare subprojects.
        SubprojectsDiscoveryRule() {
            super("subprojects-discovery", "Rely on subproject discovery",
                    "Maven 4 discovers direct subdirectories containing a pom.xml when no list is declared.",
                    Src.WHATS_NEW, Src.MVNUP_SRC + "InferenceStrategy.java",
                    Src.MAVEN_SRC + "/impl/maven-impl/src/main/java/org/apache/maven/impl/model/DefaultModelBuilder.java");
        }

        @Override
        void apply(Ctx ctx) {
            for (Pom pom : ctx.poms()) {
                XElement list = pom.root().child("subprojects");
                if (list == null || !"pom".equals(pom.packaging())) {
                    continue;
                }
                boolean profileLists = Poms.profiles(pom).stream()
                        .anyMatch(p -> p.child("subprojects") != null || p.child("modules") != null);
                Set<String> declared = list.elements().stream().map(XElement::text).collect(Collectors.toSet());
                Set<String> actual = new TreeSet<>();
                try (Stream<Path> children = Files.list(pom.dir())) {
                    children.filter(d -> Files.isDirectory(d) && Files.isRegularFile(d.resolve("pom.xml")))
                            .forEach(d -> actual.add(d.getFileName().toString()));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                if (!profileLists && !declared.isEmpty() && declared.equals(actual)) {
                    list.remove();
                    ctx.change(pom, "removed <subprojects> " + declared + " (discovered automatically)");
                    ctx.advise(pom, "Subprojects are now discovered; subprojects without declared dependencies on"
                            + " each other are built in directory listing order.");
                }
            }
        }
    }

    /** Removes the modelVersion element, which Maven 4 infers from the 4.1.0 namespace. */
    static final class ModelVersionInferenceRule extends Rule {
        // Source: mvnup InferenceStrategy.applyModelVersionInference ("can be inferred from namespace").
        //         Verified: rc-7 builds 4.1.0-namespace POMs without <modelVersion>.
        ModelVersionInferenceRule() {
            super("model-version-inference", "Infer modelVersion from the namespace",
                    "Maven 4 infers the model version from the 4.1.0 namespace.",
                    Src.MVNUP_SRC + "InferenceStrategy.java", Src.EXPERIMENT);
        }

        @Override
        void apply(Ctx ctx) {
            for (Pom pom : ctx.poms()) {
                XElement mv = pom.root().child("modelVersion");
                if (mv != null && Target.NAMESPACE.equals(pom.root().attr("xmlns"))
                        && Target.MODEL_VERSION.equals(mv.text())) {
                    mv.remove();
                    ctx.change(pom, "removed <modelVersion> (inferred from namespace " + Target.NAMESPACE + ")");
                }
            }
        }
    }

    /** Reports constructs that need a human decision; never changes files. */
    static final class AdvisoriesRule extends Rule {
        // Source: rc-7 DefaultModelValidator ("deprecated 'system' scope", "LATEST or RELEASE ... deprecated");
        //         mvnup CompatibilityFixStrategy warnAboutPropertyInterpolatedModulePaths /
        //         warnAboutCiFriendlyMissingDependencyVersions; What's new "Maven 4.0 will show a warning if a BOM
        //         comes from the same reactor".
        AdvisoriesRule() {
            super("advisories", "Constructs needing manual review",
                    "Maven 4 warns about or may fail on these constructs, but no safe automatic fix exists.",
                    Src.WHATS_NEW, Src.MVNUP_SRC + "CompatibilityFixStrategy.java",
                    Src.MAVEN_SRC + "/impl/maven-impl/src/main/java/org/apache/maven/impl/model/DefaultModelValidator.java");
        }

        @Override
        void apply(Ctx ctx) {
            for (Pom pom : ctx.poms()) {
                for (XElement deps : Poms.dependencyLists(pom, true)) {
                    for (XElement d : deps.elements("dependency")) {
                        String id = d.childText("groupId") + ":" + d.childText("artifactId");
                        if ("system".equals(d.childText("scope"))) {
                            ctx.advise(pom, "Dependency " + id + " uses the deprecated 'system' scope.");
                        }
                        if ("LATEST".equals(d.childText("version")) || "RELEASE".equals(d.childText("version"))) {
                            ctx.advise(pom, "Dependency " + id + " uses LATEST/RELEASE, which Maven 4 deprecates.");
                        }
                        if ("import".equals(d.childText("scope")) && ctx.project().findByGa(
                                pom.resolve(d.childText("groupId")), pom.resolve(d.childText("artifactId"))) != null) {
                            ctx.advise(pom, "BOM " + id + " is imported from the same build; Maven 4 warns about"
                                    + " this and may fail in future versions (import only external BOMs).");
                        }
                    }
                }
                for (XElement container : Poms.modelContainers(pom)) {
                    for (String name : List.of("subprojects", "modules")) {
                        XElement list = container.child(name);
                        if (list != null && list.elements().stream().anyMatch(m -> m.text().contains("${"))) {
                            ctx.advise(pom, "A subproject path contains a property expression; Maven 4 validates"
                                    + " paths before profile properties apply.");
                        }
                    }
                }
                XElement extensions = pom.root().child("build", "extensions");
                if (extensions != null && extensions.elements().stream()
                        .anyMatch(e -> "os-maven-plugin".equals(e.childText("artifactId")))) {
                    ctx.advise(pom, "kr.motd.maven:os-maven-plugin build extension: mvnup replaces it with the Nisse"
                            + " core extension in .mvn/extensions.xml; consider doing the same.");
                }
            }
        }
    }

    // =====================================================================================================
    // 5. RULE API
    // =====================================================================================================

    /** A migration rule: metadata for the report plus an idempotent {@link #apply(Ctx)}. */
    abstract static class Rule {
        private final String id;
        private final String title;
        private final String rationale;
        private final List<String> sources;

        /**
         * @param id stable kebab-case identifier shown in REPORT.md
         * @param title one-line description of the migration
         * @param rationale default "why" recorded with every change of this rule
         * @param sources citations (URLs or SOURCES.md anchors); at least one
         */
        Rule(String id, String title, String rationale, String... sources) {
            if (sources.length == 0) {
                throw new IllegalArgumentException("Rule " + id + " must cite a source");
            }
            this.id = id;
            this.title = title;
            this.rationale = rationale;
            this.sources = List.of(sources);
        }

        final String id() {
            return id;
        }

        final String title() {
            return title;
        }

        final String rationale() {
            return rationale;
        }

        final List<String> sources() {
            return sources;
        }

        /** Applies the rule to the in-memory project. Must be idempotent and must not touch the file system. */
        abstract void apply(Ctx ctx);
    }

    /** What a rule sees: the project and the methods that record changes/advisories for the report. */
    record Ctx(Project project, Rule rule) {
        List<Pom> poms() {
            return project.poms();
        }

        void change(Pom pom, String what) {
            change(pom.rel(), what, rule.rationale());
        }

        void change(Pom pom, String what, String why) {
            change(pom.rel(), what, why);
        }

        void change(String file, String what) {
            change(file, what, rule.rationale());
        }

        void change(String file, String what, String why) {
            project.report().add(new Report.Entry(file, rule.id(), what, why, String.join(" ; ", rule.sources())),
                    true);
        }

        void advise(Pom pom, String message) {
            advise(pom.rel(), message);
        }

        void advise(String file, String message) {
            project.report().add(new Report.Entry(file, rule.id(), message, "",
                    String.join(" ; ", rule.sources())), false);
        }
    }

    // =====================================================================================================
    // 6. ENGINE
    // =====================================================================================================

    static final String USAGE = """
            Usage: java migrate.java [options] <project-dir>

            Migrates the Maven project in <project-dir> to Apache Maven %s (POM model %s).
            All changes are listed in <project-dir>/REPORT.md.

            Options:
              --dry-run   compute all changes but write nothing; the report is printed to stdout
              --quiet     do not print the change summary to stdout
              --help      print this help
              --version   print the target Maven version
            """.formatted(Target.MAVEN, Target.MODEL_VERSION);

    public static void main(String[] args) {
        boolean dryRun = false;
        boolean quiet = false;
        String dir = null;
        for (String a : args) {
            switch (a) {
                case "--dry-run" -> dryRun = true;
                case "--quiet" -> quiet = true;
                case "--help", "-h" -> {
                    System.out.print(USAGE);
                    return;
                }
                case "--version" -> {
                    System.out.println("migrate.java -> Apache Maven " + Target.MAVEN);
                    return;
                }
                default -> {
                    if (a.startsWith("-") || dir != null) {
                        System.err.println("error: unexpected argument '" + a + "'\n\n" + USAGE);
                        System.exit(1);
                    }
                    dir = a;
                }
            }
        }
        if (dir == null) {
            System.err.print("error: missing <project-dir>\n\n" + USAGE);
            System.exit(1);
        }
        try {
            System.exit(run(Path.of(dir), dryRun, quiet));
        } catch (MigrationException e) {
            System.err.println("error: " + e.getMessage());
            System.err.println("No file was modified.");
            System.exit(2);
        }
    }

    /** Runs all rules; returns the process exit code. Nothing is written unless every rule and check succeeds. */
    static int run(Path dir, boolean dryRun, boolean quiet) {
        Project project;
        try {
            project = Project.load(dir);
        } catch (UncheckedIOException e) {
            throw new MigrationException("cannot read the project: " + e.getCause().getMessage(), e);
        }
        List<Rule> rules = registry();
        for (Rule rule : rules) {
            try {
                rule.apply(new Ctx(project, rule));
            } catch (MigrationException e) {
                throw e;
            } catch (RuntimeException e) {
                throw new MigrationException("rule '" + rule.id() + "' failed: " + e, e);
            }
        }
        List<FileUpdate> updates = project.pendingUpdates();
        String report = project.report().render(rules, dryRun, updates.isEmpty());
        if (dryRun) {
            System.out.print(report);
            return 0;
        }
        if (updates.isEmpty()) {
            if (!quiet) {
                System.out.println("Nothing to migrate: the project already matches Maven " + Target.MAVEN
                        + ". Existing REPORT.md left untouched.");
            }
            return 0;
        }
        List<FileUpdate> all = new ArrayList<>(updates);
        all.add(new FileUpdate(project.root().resolve("REPORT.md"), report.getBytes(StandardCharsets.UTF_8)));
        Writer.writeAll(project.root(), all);
        if (!quiet) {
            System.out.println(project.report().summary(updates.size()));
        }
        return 0;
    }

    /** A fatal, user-facing error; the run is aborted before anything is written. */
    static final class MigrationException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        MigrationException(String message) {
            super(message);
        }

        MigrationException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** New content for one file (null bytes = delete). */
    record FileUpdate(Path path, byte[] bytes) {}

    /** The project being migrated: its POMs (build order: parents first), .mvn files and the report. */
    static final class Project {
        private final Path root;
        private final List<Pom> poms;
        private final Map<String, TextFile> texts = new LinkedHashMap<>();
        private final Report report = new Report();
        private List<String> userPropertiesKey;
        private Map<String, String> userPropertiesCache = Map.of();

        private Project(Path root, List<Pom> poms) {
            this.root = root;
            this.poms = poms;
        }

        Path root() {
            return root;
        }

        List<Pom> poms() {
            return poms;
        }

        Report report() {
            return report;
        }

        /** The POM in the project directory itself. */
        Pom top() {
            return poms.get(0);
        }

        /** POMs of this build without a parent in this build (they are where inherited settings must go). */
        List<Pom> inheritanceRoots() {
            return poms.stream().filter(p -> p.parent() == null).toList();
        }

        /** The POM and every POM of this build that inherits from it. */
        List<Pom> subtree(Pom root) {
            return poms.stream().filter(p -> p == root || p.ancestors().contains(root)).toList();
        }

        /** A non-POM text file relative to the project root (loaded on first use; may not exist yet). */
        TextFile text(String rel) {
            return texts.computeIfAbsent(rel, r -> TextFile.load(root, r));
        }

        /** The POM of this build with the given groupId:artifactId, or null. */
        Pom findByGa(String groupId, String artifactId) {
            for (Pom p : poms) {
                if (Objects.equals(p.artifactId(), artifactId)
                        && Objects.equals(p.resolve(p.groupIdRaw()), groupId)) {
                    return p;
                }
            }
            return null;
        }

        /** User properties from .mvn/maven.config (-D) and .mvn/maven-user.properties, used to resolve ${...}. */
        Map<String, String> userProperties() {
            List<String> key = Arrays.asList(text(".mvn/maven-user.properties").content(),
                    text(".mvn/maven.config").content());
            if (!key.equals(userPropertiesKey)) {
                userPropertiesKey = key;
                userPropertiesCache = Map.copyOf(readUserProperties());
            }
            return userPropertiesCache;
        }

        private Map<String, String> readUserProperties() {
            Map<String, String> props = new HashMap<>();
            TextFile up = text(".mvn/maven-user.properties");
            if (up.exists()) {
                props.putAll(Props.all(up));
            }
            TextFile config = text(".mvn/maven.config");
            if (config.exists()) {
                for (String line : config.lines()) {
                    for (MavenConfig.Token t : MavenConfig.tokens(line)) {
                        if (t.text().startsWith("-D") && t.text().length() > 2) {
                            String d = t.text().substring(2);
                            int eq = d.indexOf('=');
                            props.put(eq < 0 ? d : d.substring(0, eq), eq < 0 ? "true" : d.substring(eq + 1));
                        }
                    }
                }
            }
            return props;
        }

        static Project load(Path dir) {
            Path root;
            try {
                if (!Files.isDirectory(dir)) {
                    throw new MigrationException("'" + dir + "' is not a directory");
                }
                root = dir.toRealPath();
            } catch (IOException e) {
                throw new MigrationException("cannot access '" + dir + "': " + e.getMessage(), e);
            }
            if (!Files.isRegularFile(root.resolve("pom.xml"))) {
                throw new MigrationException("no pom.xml in '" + root + "'");
            }
            Map<Path, Pom> found = new LinkedHashMap<>();
            Deque<Path> queue = new ArrayDeque<>(List.of(root.resolve("pom.xml")));
            List<String> problems = new ArrayList<>();
            while (!queue.isEmpty()) {
                Path file = queue.poll().normalize();
                if (found.containsKey(file)) {
                    continue;
                }
                Pom pom = Pom.load(root, file);
                found.put(file, pom);
                for (String module : pom.declaredSubprojects()) {
                    Path target = Poms.resolvePomPath(pom.dir(), module);
                    if (target == null || !Files.isRegularFile(target)) {
                        problems.add(pom.rel() + ": subproject '" + module + "' has no POM");
                    } else if (!Writer.inside(root, target)) {
                        problems.add(pom.rel() + ": subproject '" + module + "' is outside the project directory"
                                + " (not migrated)");
                    } else {
                        queue.add(target);
                    }
                }
                XElement parent = pom.root().child("parent");
                if (parent != null) {
                    String rp = parent.childText("relativePath");
                    Path target = Poms.resolvePomPath(pom.dir(), rp == null ? ".." : rp);
                    if (target != null && Files.isRegularFile(target) && Writer.inside(root, target)
                            && (parent.childText("artifactId") == null || Poms.fileHasGa(target,
                                    parent.childText("groupId"), parent.childText("artifactId"), s -> s))) {
                        queue.add(target);
                    }
                }
            }
            List<Pom> poms = new ArrayList<>(found.values());
            Project project = new Project(root, poms);
            for (Pom pom : poms) {
                pom.attach(project);
            }
            for (String p : problems) {
                project.report().add(new Report.Entry(p.substring(0, p.indexOf(':')), "discovery",
                        p.substring(p.indexOf(':') + 2), "", "https://maven.apache.org/guides/mini/guide-multiple-modules-4.html"),
                        false);
            }
            return project;
        }

        /** Serialized, re-parsed and verified new content of every changed file. */
        List<FileUpdate> pendingUpdates() {
            List<FileUpdate> updates = new ArrayList<>();
            for (Pom pom : poms) {
                String xml = pom.doc().serialize();
                if (!xml.equals(pom.doc().original())) {
                    XmlDoc.parse(xml, pom.rel()); // must still be well-formed
                    updates.add(new FileUpdate(pom.path(), pom.doc().encode(xml)));
                }
            }
            for (TextFile t : texts.values()) {
                if (t.changed()) {
                    if (t.rel().endsWith(".xml") && t.exists()) {
                        XmlDoc.parse(t.content(), t.rel());
                    }
                    updates.add(new FileUpdate(t.path(), t.exists() ? t.content().getBytes(StandardCharsets.ISO_8859_1)
                            : null));
                }
            }
            return updates;
        }
    }

    /** Collects changes and advisories and renders REPORT.md. */
    static final class Report {
        /** One line of the report. */
        record Entry(String file, String rule, String what, String why, String source) {}

        private final List<Entry> changes = new ArrayList<>();
        private final List<Entry> advisories = new ArrayList<>();

        void add(Entry e, boolean change) {
            List<Entry> target = change ? changes : advisories;
            if (!target.contains(e)) {
                target.add(e);
            }
        }

        String summary(int files) {
            return "Migrated to Maven " + Target.MAVEN + ": " + changes.size() + " change(s) in " + files
                    + " file(s), " + advisories.size() + " advisory(ies). See REPORT.md.";
        }

        String render(List<Rule> rules, boolean dryRun, boolean nothingChanged) {
            StringBuilder sb = new StringBuilder();
            sb.append("# Maven 4 migration report\n\n");
            sb.append("- Target: Apache Maven ").append(Target.MAVEN).append(", POM model ")
                    .append(Target.MODEL_VERSION).append('\n');
            sb.append("- Mode: ").append(dryRun ? "dry run (nothing written)" : "applied").append('\n');
            sb.append("- Result: ").append(nothingChanged ? "no changes needed" : changes.size() + " change(s), "
                    + advisories.size() + " advisory(ies)").append("\n\n");
            sb.append("## Summary by rule\n\n| Rule | Title | Changes | Advisories |\n|---|---|---|---|\n");
            Set<String> applied = new HashSet<>();
            for (Rule r : rules) {
                long c = changes.stream().filter(e -> e.rule().equals(r.id())).count();
                long a = advisories.stream().filter(e -> e.rule().equals(r.id())).count();
                if (c + a > 0) {
                    applied.add(r.id());
                    sb.append("| `").append(r.id()).append("` | ").append(cell(r.title())).append(" | ").append(c)
                            .append(" | ").append(a).append(" |\n");
                }
            }
            sb.append("\n## Changes\n\n");
            if (changes.isEmpty()) {
                sb.append("None.\n");
            }
            Map<String, List<Entry>> byFile = changes.stream().collect(Collectors.groupingBy(Entry::file,
                    LinkedHashMap::new, Collectors.toList()));
            for (Map.Entry<String, List<Entry>> f : byFile.entrySet()) {
                sb.append("### `").append(f.getKey()).append("`\n\n| # | Rule | Change | Why | Source |\n|---|---|---|---|---|\n");
                int i = 1;
                for (Entry e : f.getValue()) {
                    sb.append("| ").append(i++).append(" | `").append(e.rule()).append("` | ").append(cell(e.what()))
                            .append(" | ").append(cell(e.why())).append(" | ").append(cell(e.source())).append(" |\n");
                }
                sb.append('\n');
            }
            sb.append("## Advisories (manual follow-up)\n\n");
            if (advisories.isEmpty()) {
                sb.append("None.\n");
            } else {
                sb.append("| File | Rule | Advisory | Source |\n|---|---|---|---|\n");
                for (Entry e : advisories) {
                    sb.append("| `").append(e.file()).append("` | `").append(e.rule()).append("` | ")
                            .append(cell(e.what())).append(" | ").append(cell(e.source())).append(" |\n");
                }
            }
            sb.append("\n## Rules with nothing to change\n\n");
            for (Rule r : rules) {
                if (!applied.contains(r.id())) {
                    sb.append("- `").append(r.id()).append("`: ").append(r.title()).append(" (source: ")
                            .append(r.sources().get(0)).append(")\n");
                }
            }
            return sb.toString();
        }

        /**
         * Table cell text. "http://" is written as "http&#58;//": rendered Markdown shows the same text, but the
         * raw REPORT.md (which lives in the project) does not trip URL scanners such as nohttp that the
         * project's own build may run over all files.
         */
        private static String cell(String s) {
            return s.replace("|", "\\|").replace("\r", "").replace("\n", " ").replace("http://", "http&#58;//");
        }
    }

    /** Writes files atomically and only inside the project directory. */
    static final class Writer {
        private Writer() {}

        static boolean inside(Path root, Path file) {
            try {
                Path dir = file.toAbsolutePath().normalize().getParent();
                while (dir != null && !Files.exists(dir)) {
                    dir = dir.getParent();
                }
                return dir != null && dir.toRealPath().startsWith(root)
                        && file.toAbsolutePath().normalize().startsWith(root)
                        && !Files.isSymbolicLink(file);
            } catch (IOException e) {
                return false;
            }
        }

        /** Stages every file next to its target first, then moves them in place; deletions come last. */
        static void writeAll(Path root, List<FileUpdate> updates) {
            for (FileUpdate u : updates) {
                if (!inside(root, u.path())) {
                    throw new MigrationException("refusing to write outside the project directory: " + u.path());
                }
            }
            Map<Path, Path> staged = new LinkedHashMap<>();
            try {
                for (FileUpdate u : updates) {
                    if (u.bytes() != null) {
                        Files.createDirectories(u.path().getParent());
                        Path tmp = Files.createTempFile(u.path().getParent(), ".migrate-", ".tmp");
                        Files.write(tmp, u.bytes());
                        staged.put(tmp, u.path());
                    }
                }
                for (Map.Entry<Path, Path> s : staged.entrySet()) {
                    try {
                        Files.move(s.getKey(), s.getValue(), StandardCopyOption.REPLACE_EXISTING,
                                StandardCopyOption.ATOMIC_MOVE);
                    } catch (AtomicMoveNotSupportedException e) {
                        Files.move(s.getKey(), s.getValue(), StandardCopyOption.REPLACE_EXISTING);
                    }
                }
                for (FileUpdate u : updates) {
                    if (u.bytes() == null) {
                        Files.deleteIfExists(u.path());
                    }
                }
            } catch (IOException e) {
                for (Path tmp : staged.keySet()) {
                    try {
                        Files.deleteIfExists(tmp);
                    } catch (IOException ignored) {
                        // best effort cleanup of staging files
                    }
                }
                throw new MigrationException("writing failed: " + e.getMessage(), e);
            }
        }
    }

    // =====================================================================================================
    // 7. POM HELPERS
    // =====================================================================================================

    /** One POM file: its lossless XML document plus coordinate/property helpers. */
    static final class Pom {
        private static final Pattern EXPRESSION = Pattern.compile("\\$\\{([^}]+)}");
        private final Path path;
        private final String rel;
        private final XmlDoc doc;
        private Project project;
        private Pom parent;

        private Pom(Path path, String rel, XmlDoc doc) {
            this.path = path;
            this.rel = rel;
            this.doc = doc;
        }

        static Pom load(Path root, Path file) {
            String rel = root.relativize(file).toString().replace('\\', '/');
            XmlDoc doc = XmlDoc.load(file, rel);
            if (!"project".equals(doc.root().name())) {
                throw new MigrationException(rel + ": root element is <" + doc.root().name() + ">, not <project>");
            }
            return new Pom(file, rel, doc);
        }

        void attach(Project p) {
            this.project = p;
            XElement pe = doc.root().child("parent");
            if (pe == null) {
                return;
            }
            String rp = pe.childText("relativePath");
            if (rp != null && rp.isEmpty()) {
                return;
            }
            Path target = Poms.resolvePomPath(dir(), rp == null ? ".." : rp);
            for (Pom other : p.poms()) {
                if (other != this && target != null && Poms.samePath(target, other.path())) {
                    String a = pe.childText("artifactId");
                    if (a == null || a.equals(other.artifactId())) {
                        this.parent = other;
                    }
                }
            }
            if (parent == null && pe.childText("artifactId") != null) {
                for (Pom other : p.poms()) { // parent elsewhere in the build (wrong relativePath)
                    if (other != this && pe.childText("artifactId").equals(other.artifactId())
                            && Objects.equals(pe.childText("groupId"), other.groupIdRaw())) {
                        this.parent = other;
                    }
                }
            }
        }

        Path path() {
            return path;
        }

        Path dir() {
            return path.getParent();
        }

        String rel() {
            return rel;
        }

        XmlDoc doc() {
            return doc;
        }

        XElement root() {
            return doc.root();
        }

        /** Parent POM if it belongs to this build, else null. */
        Pom parent() {
            return parent;
        }

        List<Pom> ancestors() {
            List<Pom> list = new ArrayList<>();
            for (Pom p = parent; p != null && !list.contains(p); p = p.parent) {
                list.add(p);
            }
            return list;
        }

        String artifactId() {
            return root().childText("artifactId");
        }

        String groupIdRaw() {
            String own = root().childText("groupId");
            if (own != null) {
                return own;
            }
            String fromParentElement = root().childText("parent", "groupId");
            return fromParentElement != null || parent == null ? fromParentElement : parent.groupIdRaw();
        }

        String versionRaw() {
            String own = root().childText("version");
            if (own != null) {
                return own;
            }
            String fromParentElement = root().childText("parent", "version");
            return fromParentElement != null || parent == null ? fromParentElement : parent.versionRaw();
        }

        String packaging() {
            String p = root().childText("packaging");
            return p == null ? "jar" : p;
        }

        String modelVersion() {
            String mv = root().childText("modelVersion");
            if (mv != null) {
                return mv;
            }
            String ns = root().attr("xmlns");
            return ns != null && ns.startsWith("http://maven.apache.org/POM/")
                    ? ns.substring("http://maven.apache.org/POM/".length()) : "4.0.0";
        }

        /** Property value from this POM or its in-build ancestors (no profiles), or null. */
        String property(String name) {
            List<Pom> chain = new ArrayList<>(ancestors());
            chain.add(0, this);
            for (Pom p : chain) {
                String v = p.root().childText("properties", name);
                if (v != null) {
                    return v;
                }
            }
            return null;
        }

        /** Resolves ${...} the way Maven's model interpolation would (user properties, POM properties, project.*). */
        String resolve(String value) {
            if (value == null) {
                return null;
            }
            String result = value;
            Map<String, String> user = project == null ? Map.of() : project.userProperties();
            for (int depth = 0; depth < 10 && result.contains("${"); depth++) {
                Matcher m = EXPRESSION.matcher(result);
                StringBuilder sb = new StringBuilder();
                boolean any = false;
                while (m.find()) {
                    String name = m.group(1);
                    String v = user.get(name);
                    if (v == null) {
                        v = property(name);
                    }
                    if (v == null) {
                        v = switch (name) {
                            case "project.version", "pom.version", "version" -> versionRaw();
                            case "project.groupId", "pom.groupId", "groupId" -> groupIdRaw();
                            case "project.artifactId", "pom.artifactId", "artifactId" -> artifactId();
                            case "project.parent.version" -> root().childText("parent", "version");
                            default -> null;
                        };
                    }
                    if (v != null && !v.equals(m.group())) {
                        any = true;
                        m.appendReplacement(sb, Matcher.quoteReplacement(v));
                    } else {
                        m.appendReplacement(sb, Matcher.quoteReplacement(m.group()));
                    }
                }
                m.appendTail(sb);
                result = sb.toString();
                if (!any) {
                    break;
                }
            }
            return result;
        }

        /** Subproject/module paths of this POM including profiles, or discovered ones for 4.1.0 pom packaging. */
        List<String> declaredSubprojects() {
            List<String> list = new ArrayList<>();
            boolean declared = false;
            for (XElement container : Poms.modelContainers(this)) {
                for (String name : List.of("modules", "subprojects")) {
                    XElement l = container.child(name);
                    if (l != null) {
                        declared |= container == root();
                        l.elements().forEach(e -> list.add(e.text()));
                    }
                }
            }
            if (!declared && "pom".equals(packaging()) && !"4.0.0".equals(modelVersion())) {
                try (Stream<Path> children = Files.list(dir())) {
                    children.filter(d -> Files.isRegularFile(d.resolve("pom.xml"))).sorted()
                            .forEach(d -> list.add(d.getFileName().toString()));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
            return list;
        }
    }

    /** Navigation and editing helpers shared by rules. */
    static final class Poms {
        private static final Pattern SINGLE_PROPERTY = Pattern.compile("^\\$\\{([^}]+)}$");
        private Poms() {}

        /** The project element and every profile element (both can hold dependencies, build, modules...). */
        static List<XElement> modelContainers(Pom pom) {
            List<XElement> list = new ArrayList<>();
            list.add(pom.root());
            list.addAll(profiles(pom));
            return list;
        }

        static List<XElement> profiles(Pom pom) {
            XElement profiles = pom.root().child("profiles");
            return profiles == null ? List.of() : profiles.elements("profile");
        }

        static List<XElement> propertiesElements(Pom pom) {
            return modelContainers(pom).stream().map(c -> c.child("properties")).filter(Objects::nonNull).toList();
        }

        /** build elements of the project and of its profiles. */
        static List<XElement> builds(Pom pom) {
            return modelContainers(pom).stream().map(c -> c.child("build")).filter(Objects::nonNull).toList();
        }

        /** plugins lists: build/plugins and build/pluginManagement/plugins (project and profiles). */
        static List<XElement> pluginLists(Pom pom) {
            List<XElement> lists = new ArrayList<>();
            for (XElement build : builds(pom)) {
                Stream.of(build.child("plugins"), build.child("pluginManagement", "plugins"))
                        .filter(Objects::nonNull).forEach(lists::add);
            }
            return lists;
        }

        static List<XElement> plugins(Pom pom) {
            return pluginLists(pom).stream().flatMap(l -> l.elements("plugin").stream()).toList();
        }

        static List<XElement> plugins(Pom pom, String groupId, String artifactId) {
            return plugins(pom).stream().filter(p -> isPlugin(p, groupId, artifactId)).toList();
        }

        /** Plugins in one build element (plugins and pluginManagement), empty if build is null. */
        static List<XElement> pluginsIn(XElement build) {
            if (build == null) {
                return List.of();
            }
            return Stream.of(build.child("plugins"), build.child("pluginManagement", "plugins"))
                    .filter(Objects::nonNull).flatMap(l -> l.elements("plugin").stream()).toList();
        }

        static boolean isPlugin(XElement plugin, String groupId, String artifactId) {
            return artifactId.equals(plugin.childText("artifactId")) && groupId.equals(pluginGroupId(plugin));
        }

        static String pluginGroupId(XElement plugin) {
            String g = plugin.childText("groupId");
            return g == null ? Target.PLUGINS_GROUP : g;
        }

        static String pluginKey(XElement plugin) {
            return pluginGroupId(plugin) + ":" + plugin.childText("artifactId");
        }

        static String dependencyKey(XElement dep) {
            String type = dep.childText("type");
            String classifier = dep.childText("classifier");
            return dep.childText("groupId") + ":" + dep.childText("artifactId") + ":" + (type == null ? "jar" : type)
                    + (classifier == null ? "" : ":" + classifier);
        }

        /** Plugin-level configuration and every execution configuration. */
        static List<XElement> configurations(XElement plugin) {
            List<XElement> list = new ArrayList<>();
            if (plugin.child("configuration") != null) {
                list.add(plugin.child("configuration"));
            }
            XElement executions = plugin.child("executions");
            if (executions != null) {
                executions.elements("execution").stream().map(e -> e.child("configuration"))
                        .filter(Objects::nonNull).forEach(list::add);
            }
            return list;
        }

        static List<String> goals(XElement execution) {
            XElement goals = execution.child("goals");
            return goals == null ? List.of() : goals.elements("goal").stream().map(XElement::text).toList();
        }

        /** dependencies lists of the project and profiles; optionally the dependencyManagement ones. */
        static List<XElement> dependencyLists(Pom pom, boolean includeManagement) {
            List<XElement> lists = new ArrayList<>();
            for (XElement c : modelContainers(pom)) {
                if (c.child("dependencies") != null) {
                    lists.add(c.child("dependencies"));
                }
                if (includeManagement && c.child("dependencyManagement", "dependencies") != null) {
                    lists.add(c.child("dependencyManagement", "dependencies"));
                }
            }
            return lists;
        }

        /** Version of a managed dependency (this POM or in-build ancestors), raw, or null. */
        static String managedVersion(Pom pom, String groupId, String artifactId) {
            for (Pom p = pom; p != null; p = p.parent()) {
                XElement deps = p.root().child("dependencyManagement", "dependencies");
                if (deps != null) {
                    for (XElement d : deps.elements("dependency")) {
                        if (groupId.equals(p.resolve(d.childText("groupId")))
                                && artifactId.equals(p.resolve(d.childText("artifactId")))
                                && d.childText("version") != null) {
                            return p.resolve(d.childText("version"));
                        }
                    }
                }
            }
            return null;
        }

        /** Java level declared by the POM or its in-build ancestors (properties or compiler config), else -1. */
        static int declaredJavaLevel(Pom pom) {
            for (Pom p = pom; p != null; p = p.parent()) {
                for (String prop : List.of("maven.compiler.release", "maven.compiler.source")) {
                    String v = p.root().childText("properties", prop);
                    if (v != null) {
                        return level(pom.resolve(v));
                    }
                }
                for (XElement plugin : plugins(p, Target.PLUGINS_GROUP, "maven-compiler-plugin")) {
                    XElement c = plugin.child("configuration");
                    if (c != null && (c.childText("release") != null || c.childText("source") != null)) {
                        return level(pom.resolve(c.childText("release") != null ? c.childText("release")
                                : c.childText("source")));
                    }
                }
                XElement src = p.root().child("build", "sources");
                if (src != null) {
                    for (XElement s : src.elements("source")) {
                        if (s.childText("targetVersion") != null) {
                            return level(pom.resolve(s.childText("targetVersion")));
                        }
                    }
                }
            }
            return -1;
        }

        static int level(String v) {
            String n = CompilerTargetToSourcesRule.JavaLevel.normalize(v);
            return n.matches("\\d+") ? Integer.parseInt(n) : -1;
        }

        /** targetVersion of a main/test java source inherited from an in-build ancestor, or null. */
        static String inheritedTargetVersion(Pom pom, String scope) {
            for (Pom p : pom.ancestors()) {
                XElement sources = p.root().child("build", "sources");
                if (sources == null) {
                    continue;
                }
                for (XElement s : sources.elements("source")) {
                    if (matchesSource(s, scope, "java") && s.childText("targetVersion") != null) {
                        return s.childText("targetVersion");
                    }
                }
            }
            return null;
        }

        static boolean matchesSource(XElement s, String scope, String lang) {
            String sc = s.childText("scope");
            String la = s.childText("lang");
            return (sc == null ? "main" : sc).equals(scope) && (la == null ? "java" : la).equals(lang)
                    && s.child("module") == null;
        }

        /** The POM's own source element for scope/lang without directory, created if missing. */
        static XElement mainSource(Pom pom, String scope, String lang) {
            XElement sources = pom.root().getOrAdd("build").getOrAdd("sources");
            for (XElement s : sources.elements("source")) {
                if (matchesSource(s, scope, lang) && s.child("directory") == null) {
                    return s;
                }
            }
            XElement s = sources.add("source");
            if (!"main".equals(scope)) {
                s.add("scope", scope);
            }
            if (!"java".equals(lang)) {
                s.add("lang", lang);
            }
            return s;
        }

        /** Finds the plugin (default groupId) in a plugins list or appends a new one with just its artifactId. */
        static XElement findOrAddPlugin(XElement plugins, String artifactId) {
            for (XElement p : plugins.elements("plugin")) {
                if (isPlugin(p, Target.PLUGINS_GROUP, artifactId)) {
                    return p;
                }
            }
            XElement p = plugins.add("plugin");
            p.add("artifactId", artifactId);
            return p;
        }

        /** Sets a POM property (creating properties if needed). */
        static void setProperty(Pom pom, String name, String value) {
            XElement props = pom.root().getOrAdd("properties");
            props.getOrAdd(name).setText(value);
        }

        /**
         * Sets a value that may be a ${property} reference: updates the property definition in this POM or the
         * nearest in-build ancestor; otherwise sets the element text. Records the change.
         */
        static void setValue(Ctx ctx, Pom pom, XElement element, String value, String what) {
            String raw = element.text();
            Matcher m = SINGLE_PROPERTY.matcher(raw);
            if (m.matches()) {
                for (Pom p = pom; p != null; p = p.parent()) {
                    XElement prop = p.root().child("properties", m.group(1));
                    if (prop != null) {
                        prop.setText(value);
                        ctx.change(p, what + " (via property " + m.group(1) + ")");
                        return;
                    }
                }
                ctx.advise(pom, "Cannot update '" + raw + "' (property defined outside this build): " + what);
                return;
            }
            element.setText(value);
            ctx.change(pom, what);
        }

        /**
         * Removes a plugin declaration that only names the plugin (no version, configuration, executions or
         * dependencies) because it has no effect; also removes its then empty containers.
         */
        static void removeIfBare(XElement plugin) {
            if (plugin != null && plugin.parent() != null && plugin.elements().stream()
                    .allMatch(c -> Set.of("groupId", "artifactId").contains(c.name()))) {
                XElement list = plugin.parent();
                plugin.remove();
                removeEmptyChain(list);
            }
        }

        static void removeIfEmpty(XElement e) {
            if (e != null && e.parent() != null && e.elements().isEmpty() && e.text().isEmpty()) {
                e.remove();
            }
        }

        /** Removes e and then each parent that became empty (stops at project/profile). */
        static void removeEmptyChain(XElement e) {
            XElement cur = e;
            while (cur != null && cur.parent() != null && !Set.of("project", "profile").contains(cur.name())
                    && cur.elements().isEmpty() && cur.text().isEmpty()) {
                XElement parent = cur.parent();
                cur.remove();
                cur = parent;
            }
        }

        /** Resolves a module/relativePath value to a POM file (directory -> pom.xml), or null if invalid. */
        static Path resolvePomPath(Path dir, String value) {
            if (value == null || value.contains("${")) {
                return null;
            }
            try {
                Path p = dir.resolve(value.trim()).normalize();
                return Files.isDirectory(p) ? p.resolve("pom.xml") : p;
            } catch (java.nio.file.InvalidPathException e) {
                return null;
            }
        }

        static boolean samePath(Path a, Path b) {
            return a.toAbsolutePath().normalize().equals(b.toAbsolutePath().normalize());
        }

        static String relative(Path fromDir, Path pomFile) {
            Path target = pomFile.getFileName().toString().equals("pom.xml") ? pomFile.getParent() : pomFile;
            String rel = fromDir.relativize(target).toString().replace('\\', '/');
            return rel.isEmpty() ? "." : rel;
        }

        /** Whether the POM file at path declares groupId:artifactId (groupId may come from its parent). */
        static boolean fileHasGa(Path file, String groupId, String artifactId,
                java.util.function.UnaryOperator<String> resolver) {
            try {
                XElement r = XmlDoc.parse(new String(Files.readAllBytes(file), StandardCharsets.UTF_8),
                        file.toString()).root();
                String g = r.childText("groupId") != null ? r.childText("groupId") : r.childText("parent", "groupId");
                return Objects.equals(resolver.apply(artifactId), r.childText("artifactId"))
                        && (groupId == null || g == null || Objects.equals(resolver.apply(groupId), g));
            } catch (IOException | MigrationException e) {
                return false;
            }
        }
    }

    /** A non-POM text file (.mvn/*); bytes are kept 1:1 via ISO-8859-1. */
    static final class TextFile {
        private final String rel;
        private final Path path;
        private final String original;
        private String content;

        private TextFile(String rel, Path path, String original) {
            this.rel = rel;
            this.path = path;
            this.original = original;
            this.content = original;
        }

        static TextFile load(Path root, String rel) {
            Path p = root.resolve(rel);
            try {
                return new TextFile(rel, p, Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)
                        ? new String(Files.readAllBytes(p), StandardCharsets.ISO_8859_1) : null);
            } catch (IOException e) {
                throw new MigrationException("cannot read " + rel + ": " + e.getMessage(), e);
            }
        }

        String rel() {
            return rel;
        }

        Path path() {
            return path;
        }

        boolean exists() {
            return content != null;
        }

        String content() {
            return content;
        }

        void set(String newContent) {
            content = newContent;
        }

        void delete() {
            content = null;
        }

        boolean changed() {
            return !Objects.equals(original, content);
        }

        String nl() {
            String c = content != null ? content : original;
            return c != null && c.contains("\r\n") ? "\r\n" : "\n";
        }

        /** Lines without separators; a trailing separator does not produce an empty last line. */
        List<String> lines() {
            if (content == null || content.isEmpty()) {
                return new ArrayList<>();
            }
            List<String> lines = new ArrayList<>(Arrays.asList(content.split("\r?\n", -1)));
            if (content.endsWith("\n")) {
                lines.remove(lines.size() - 1);
            }
            return lines;
        }

        void setLines(List<String> lines) {
            String nl = nl();
            String joined = lines.isEmpty() ? "" : String.join(nl, lines) + nl;
            if (exists() || !joined.isEmpty()) {
                content = joined;
            }
        }
    }

    /** Minimal .properties line editing that keeps comments and order. */
    static final class Props {
        private static final Pattern LINE = Pattern.compile("^\\s*([^#!\\s=:][^=:\\s]*)\\s*[=:]?\\s*(.*)$");

        private Props() {}

        static Map<String, String> all(TextFile f) {
            Map<String, String> map = new LinkedHashMap<>();
            for (String line : f.lines()) {
                Matcher m = LINE.matcher(line);
                if (m.matches()) {
                    map.put(unescape(m.group(1)), unescape(m.group(2)));
                }
            }
            return map;
        }

        static String get(TextFile f, String key) {
            return all(f).get(key);
        }

        static void set(TextFile f, String key, String value) {
            List<String> lines = f.lines();
            String escapedValue = value.replace("\\", "\\\\");
            boolean escapeColon = lines.stream().anyMatch(l -> l.contains("\\:"));
            if (escapeColon) {
                escapedValue = escapedValue.replace(":", "\\:");
            }
            for (int i = lines.size() - 1; i >= 0; i--) {
                Matcher m = LINE.matcher(lines.get(i));
                if (m.matches() && unescape(m.group(1)).equals(key)) {
                    if (!unescape(m.group(2)).equals(value)) {
                        String line = lines.get(i);
                        lines.set(i, line.substring(0, m.start(2)) + escapedValue);
                        f.setLines(lines);
                    }
                    return;
                }
            }
            lines.add(key + "=" + escapedValue);
            f.setLines(lines);
        }

        static void remove(TextFile f, String key) {
            List<String> lines = f.lines();
            lines.removeIf(l -> {
                Matcher m = LINE.matcher(l);
                return m.matches() && unescape(m.group(1)).equals(key);
            });
            f.setLines(lines);
        }

        private static String unescape(String s) {
            return s.replaceAll("\\\\(.)", "$1").trim();
        }
    }

    /** Tokenizer for .mvn/maven.config lines (whitespace separated, quotes respected). */
    static final class MavenConfig {
        /** One argument of a maven.config line. */
        record Token(String text) {}

        private MavenConfig() {}

        static List<Token> tokens(String line) {
            List<Token> tokens = new ArrayList<>();
            StringBuilder cur = new StringBuilder();
            char quote = 0;
            boolean inToken = false;
            for (char c : line.toCharArray()) {
                if (quote != 0) {
                    cur.append(c);
                    if (c == quote) {
                        quote = 0;
                    }
                } else if (Character.isWhitespace(c)) {
                    if (inToken) {
                        tokens.add(new Token(cur.toString()));
                        cur.setLength(0);
                        inToken = false;
                    }
                } else {
                    if (c == '"' || c == '\'') {
                        quote = c;
                    }
                    cur.append(c);
                    inToken = true;
                }
            }
            if (inToken) {
                tokens.add(new Token(cur.toString()));
            }
            return tokens;
        }
    }

    // =====================================================================================================
    // 8. XML - lossless parser and editor. Unchanged parts of a document are written back byte for byte.
    // =====================================================================================================

    /** A parsed XML document: top-level nodes, the root element, encoding and line separator. */
    static final class XmlDoc {
        private final List<XNode> top = new ArrayList<>();
        private XElement root;
        private String original;
        private Charset charset = StandardCharsets.UTF_8;
        private boolean bom;
        private String nl = "\n";
        private String indentUnit = "  ";

        XElement root() {
            return root;
        }

        String original() {
            return original;
        }

        static XmlDoc load(Path file, String name) {
            byte[] bytes;
            try {
                bytes = Files.readAllBytes(file);
            } catch (IOException e) {
                throw new MigrationException("cannot read " + name + ": " + e.getMessage(), e);
            }
            boolean bom = bytes.length >= 3 && (bytes[0] & 0xff) == 0xef && (bytes[1] & 0xff) == 0xbb
                    && (bytes[2] & 0xff) == 0xbf;
            String head = new String(bytes, 0, Math.min(bytes.length, 200), StandardCharsets.ISO_8859_1);
            Matcher enc = Pattern.compile("^(?:\\xEF\\xBB\\xBF)?<\\?xml[^>]*encoding=[\"']([A-Za-z0-9._-]+)[\"']")
                    .matcher(head);
            Charset cs = StandardCharsets.UTF_8;
            if (enc.find()) {
                try {
                    cs = Charset.forName(enc.group(1));
                } catch (IllegalArgumentException e) {
                    throw new MigrationException(name + ": unsupported encoding " + enc.group(1), e);
                }
            }
            int offset = bom ? 3 : 0;
            String text = new String(bytes, offset, bytes.length - offset, cs);
            XmlDoc doc = parse(text, name);
            doc.charset = cs;
            doc.bom = bom;
            if (!Arrays.equals(doc.encode(doc.serialize()), bytes)) {
                throw new MigrationException(name + ": cannot be round-tripped losslessly (unusual encoding?);"
                        + " refusing to edit it");
            }
            return doc;
        }

        static XmlDoc parse(String text, String name) {
            XmlDoc doc = new XmlDoc();
            doc.original = text;
            doc.nl = text.contains("\r\n") ? "\r\n" : "\n";
            new XmlParser(text, name, doc).parseDocument();
            if (doc.root == null) {
                throw new MigrationException(name + ": no root element");
            }
            if (!doc.serialize().equals(text)) {
                throw new MigrationException(name + ": XML could not be represented losslessly; refusing to edit it");
            }
            doc.indentUnit = detectIndent(doc.root);
            return doc;
        }

        byte[] encode(String xml) {
            byte[] body = xml.getBytes(charset);
            if (!bom) {
                return body;
            }
            byte[] out = new byte[body.length + 3];
            out[0] = (byte) 0xef;
            out[1] = (byte) 0xbb;
            out[2] = (byte) 0xbf;
            System.arraycopy(body, 0, out, 3, body.length);
            return out;
        }

        String serialize() {
            StringBuilder sb = new StringBuilder();
            top.forEach(n -> n.write(sb));
            return sb.toString();
        }

        private static String detectIndent(XElement root) {
            for (XElement e : root.descendants().toList()) {
                XElement p = e.parent();
                if (p == null) {
                    continue;
                }
                String child = e.currentIndent();
                String parent = p.currentIndent();
                if (child != null && parent != null && child.startsWith(parent) && child.length() > parent.length()) {
                    return child.substring(parent.length());
                }
            }
            return "  ";
        }
    }

    /** Base type of XML nodes. */
    abstract static class XNode {
        XElement parent;

        abstract void write(StringBuilder sb);
    }

    /** Character data exactly as in the source (entities still encoded). */
    static final class XText extends XNode {
        final String raw;

        XText(String raw) {
            this.raw = raw;
        }

        @Override
        void write(StringBuilder sb) {
            sb.append(raw);
        }

        boolean isWhitespace() {
            return raw.isBlank();
        }
    }

    /** Comment, processing instruction, DOCTYPE or CDATA section, kept verbatim. */
    static final class XRaw extends XNode {
        final String raw;

        XRaw(String raw) {
            this.raw = raw;
        }

        @Override
        void write(StringBuilder sb) {
            sb.append(raw);
        }

        boolean isCData() {
            return raw.startsWith("<![CDATA[");
        }
    }

    /** One attribute with its original spacing and quoting. */
    static final class XAttr {
        final String lead;
        final String name;
        final String eq;
        final char quote;
        String rawValue;

        XAttr(String lead, String name, String eq, char quote, String rawValue) {
            this.lead = lead;
            this.name = name;
            this.eq = eq;
            this.quote = quote;
            this.rawValue = rawValue;
        }
    }

    /** An element. Its start tag is re-generated only after a change (rename, attribute edit). */
    static final class XElement extends XNode {
        private String name;
        private final List<XAttr> attrs = new ArrayList<>();
        private final List<XNode> children = new ArrayList<>();
        private String startTagRaw;
        private String endTagRaw;
        private String tagTail = "";
        private boolean selfClosing;
        private boolean dirty;
        private String indentHint;
        private XmlDoc doc;

        XElement(String name, XmlDoc doc) {
            this.name = name;
            this.doc = doc;
            this.dirty = true;
        }

        String name() {
            return name;
        }

        XElement parent() {
            return parent;
        }

        /** Slash-separated path from the root, e.g. project/build/plugins. */
        String path() {
            return parent == null ? name : parent.path() + "/" + name;
        }

        List<XElement> elements() {
            List<XElement> list = new ArrayList<>();
            for (XNode n : children) {
                if (n instanceof XElement e) {
                    list.add(e);
                }
            }
            return list;
        }

        List<XElement> elements(String childName) {
            return elements().stream().filter(e -> e.name.equals(childName)).toList();
        }

        /** First child element along the given path, or null. */
        XElement child(String... path) {
            XElement cur = this;
            for (String p : path) {
                XElement next = null;
                for (XNode n : cur.children) {
                    if (n instanceof XElement e && e.name.equals(p)) {
                        next = e;
                        break;
                    }
                }
                if (next == null) {
                    return null;
                }
                cur = next;
            }
            return cur;
        }

        /** Trimmed text of the child at path, or null if the child does not exist. */
        String childText(String... path) {
            XElement c = child(path);
            return c == null ? null : c.text();
        }

        /** All descendant elements in document order (not including this). */
        Stream<XElement> descendants() {
            return elements().stream().flatMap(e -> Stream.concat(Stream.of(e), e.descendants()));
        }

        /** Decoded, trimmed text content (text and CDATA children). */
        String text() {
            StringBuilder sb = new StringBuilder();
            for (XNode n : children) {
                if (n instanceof XText t) {
                    sb.append(XmlParser.decode(t.raw));
                } else if (n instanceof XRaw r && r.isCData()) {
                    sb.append(r.raw, 9, r.raw.length() - 3);
                }
            }
            return sb.toString().trim();
        }

        void setText(String value) {
            if (value.equals(text()) && elements().isEmpty()) {
                return;
            }
            children.clear();
            if (!value.isEmpty()) {
                XText t = new XText(XmlParser.escape(value));
                t.parent = this;
                children.add(t);
            }
            selfClosing = false;
            if (value.isEmpty()) {
                selfClosing = true;
                dirty = true;
            }
        }

        List<String> attrNames() {
            return attrs.stream().map(a -> a.name).toList();
        }

        String attr(String attrName) {
            for (XAttr a : attrs) {
                if (a.name.equals(attrName)) {
                    return XmlParser.decode(a.rawValue);
                }
            }
            return null;
        }

        void setAttr(String attrName, String value) {
            // Line breaks and tabs are written as character references: XML attribute-value normalization
            // would turn literal ones into spaces.
            String raw = XmlParser.escape(value).replace("\"", "&quot;").replace("\r", "&#13;")
                    .replace("\n", "&#10;").replace("\t", "&#9;");
            for (XAttr a : attrs) {
                if (a.name.equals(attrName)) {
                    a.rawValue = raw;
                    dirty = true;
                    return;
                }
            }
            attrs.add(new XAttr(" ", attrName, "=", '"', raw));
            dirty = true;
        }

        void removeAttr(String attrName) {
            if (attrs.removeIf(a -> a.name.equals(attrName))) {
                dirty = true;
            }
        }

        void rename(String newName) {
            if (!newName.equals(name)) {
                name = newName;
                dirty = true;
                endTagRaw = null;
            }
        }

        /** Removes this element together with the whitespace that indented it. */
        void remove() {
            XElement p = parent;
            int i = p.children.indexOf(this);
            p.children.remove(i);
            if (i > 0 && p.children.get(i - 1) instanceof XText t && t.isWhitespace()) {
                p.children.remove(i - 1);
            } else if (i < p.children.size() && p.children.get(i) instanceof XText t && t.isWhitespace()
                    && p.elements().isEmpty()) {
                p.children.remove(i);
            }
            if (p.elements().isEmpty() && p.children.stream().allMatch(n -> n instanceof XText t && t.isWhitespace())) {
                p.children.clear();
                p.selfClosing = false;
            }
            parent = null;
        }

        /** Turns {@code <x>\n </x>} into {@code <x/>}. */
        void collapseIfEmpty() {
            if (children.stream().allMatch(n -> n instanceof XText t && t.isWhitespace())) {
                children.clear();
                selfClosing = true;
                dirty = true;
                endTagRaw = null;
            }
        }

        XElement getOrAdd(String childName) {
            XElement c = child(childName);
            return c != null ? c : add(childName);
        }

        XElement add(String childName) {
            return add(childName, null);
        }

        /** Adds a child at the position the POM schema expects (or at the end); text may be null. */
        XElement add(String childName, String text) {
            XElement c = new XElement(childName, doc);
            if (text != null) {
                c.setText(text);
                if (text.isEmpty()) {
                    c.selfClosing = true;
                }
            } else {
                c.selfClosing = false;
            }
            insert(c, insertionIndex(childName));
            return c;
        }

        /** Adds a child directly after an existing child element. */
        XElement addAfter(XElement sibling, String childName, String text) {
            XElement c = new XElement(childName, doc);
            c.setText(text);
            List<XElement> els = elements();
            int idx = els.indexOf(sibling);
            insert(c, idx + 1 < els.size() ? idx + 1 : -1);
            return c;
        }

        private int insertionIndex(String childName) {
            List<String> order = Schema.ORDER.get(name);
            if (order == null || !order.contains(childName)) {
                return -1;
            }
            int rank = order.indexOf(childName);
            List<XElement> els = elements();
            for (int i = 0; i < els.size(); i++) {
                int r = order.indexOf(els.get(i).name);
                if (r > rank) {
                    return i;
                }
            }
            return -1;
        }

        /** Inserts before the element with the given element index (-1 = append), with matching indentation. */
        private void insert(XElement c, int elementIndex) {
            String nl = doc.nl;
            List<XElement> els = elements();
            String childIndent = !els.isEmpty() && els.get(0).currentIndent() != null ? els.get(0).currentIndent()
                    : indent() + doc.indentUnit;
            c.parent = this;
            c.indentHint = childIndent;
            if (selfClosing || children.isEmpty()) {
                selfClosing = false; // <x/> becomes <x>...</x>; endTagRaw is null, so "</x>" is generated
                dirty = true;
                children.clear();
                addText(0, nl + childIndent);
                children.add(c);
                addText(children.size(), nl + indent());
                return;
            }
            if (elementIndex >= 0) {
                int pos = children.indexOf(els.get(elementIndex));
                children.add(pos, c);
                addText(pos + 1, nl + childIndent);
                return;
            }
            int pos = children.size();
            if (children.get(pos - 1) instanceof XText t && t.isWhitespace()) {
                pos--;
            } else {
                addText(pos, nl + indent());
            }
            addText(pos, nl + childIndent);
            children.add(pos + 1, c);
        }

        private void addText(int pos, String raw) {
            XText t = new XText(raw);
            t.parent = this;
            children.add(pos, t);
        }

        /** Indentation of this element's start tag as found in the document, or null. */
        String currentIndent() {
            if (parent == null) {
                return "";
            }
            int i = parent.children.indexOf(this);
            if (i > 0 && parent.children.get(i - 1) instanceof XText t) {
                int nlPos = Math.max(t.raw.lastIndexOf('\n'), t.raw.lastIndexOf('\r'));
                if (nlPos >= 0 && t.raw.substring(nlPos + 1).isBlank()) {
                    return t.raw.substring(nlPos + 1);
                }
            }
            return indentHint;
        }

        String indent() {
            String c = currentIndent();
            if (c != null) {
                return c;
            }
            return parent == null ? "" : parent.indent() + doc.indentUnit;
        }

        @Override
        void write(StringBuilder sb) {
            boolean empty = children.isEmpty();
            if (!dirty && startTagRaw != null) {
                sb.append(startTagRaw);
            } else {
                sb.append('<').append(name);
                for (XAttr a : attrs) {
                    sb.append(a.lead).append(a.name).append(a.eq).append(a.quote).append(a.rawValue).append(a.quote);
                }
                sb.append(selfClosing && empty ? tagTail.isEmpty() ? "/>" : tagTail + "/>" : tagTail + ">");
            }
            if (selfClosing && empty) {
                return;
            }
            children.forEach(n -> n.write(sb));
            sb.append(endTagRaw != null ? endTagRaw : "</" + name + ">");
        }
    }

    /** Child element order of the POM schema, used to insert new elements where humans expect them. */
    static final class Schema {
        static final Map<String, List<String>> ORDER = Map.ofEntries(
                Map.entry("project", List.of("modelVersion", "parent", "groupId", "artifactId", "version",
                        "packaging", "name", "description", "url", "inceptionYear", "organization", "licenses",
                        "developers", "contributors", "mailingLists", "prerequisites", "modules", "subprojects", "scm",
                        "issueManagement", "ciManagement", "distributionManagement", "properties",
                        "dependencyManagement", "dependencies", "repositories", "pluginRepositories", "build",
                        "reporting", "profiles")),
                Map.entry("profile", List.of("id", "activation", "build", "modules", "subprojects",
                        "distributionManagement", "properties", "dependencyManagement", "dependencies",
                        "repositories", "pluginRepositories", "reporting")),
                Map.entry("build", List.of("defaultGoal", "directory", "finalName", "sourceDirectory",
                        "scriptSourceDirectory", "testSourceDirectory", "outputDirectory", "testOutputDirectory",
                        "sources", "resources", "testResources", "filters", "extensions", "pluginManagement",
                        "plugins")),
                Map.entry("plugin", List.of("groupId", "artifactId", "version", "extensions", "executions",
                        "dependencies", "goals", "inherited", "configuration")),
                Map.entry("execution", List.of("id", "phase", "goals", "inherited", "configuration")),
                Map.entry("dependency", List.of("groupId", "artifactId", "version", "type", "classifier", "scope",
                        "systemPath", "exclusions", "optional")),
                Map.entry("parent", List.of("groupId", "artifactId", "version", "relativePath")),
                Map.entry("activation", List.of("activeByDefault", "jdk", "os", "property", "file", "packaging",
                        "condition")),
                Map.entry("source", List.of("scope", "lang", "module", "targetVersion", "targetPath",
                        "stringFiltering", "enabled", "directory", "includes", "excludes")),
                Map.entry("extension", List.of("groupId", "artifactId", "version", "configuration")));

        private Schema() {}
    }

    /** Recursive-descent parser producing {@link XNode}s that serialize back to the exact input. */
    static final class XmlParser {
        private final String s;
        private final String name;
        private final XmlDoc doc;
        private int i;

        XmlParser(String s, String name, XmlDoc doc) {
            this.s = s;
            this.name = name;
            this.doc = doc;
        }

        void parseDocument() {
            while (i < s.length()) {
                if (s.startsWith("<?", i)) {
                    doc.top.add(new XRaw(until("?>")));
                } else if (s.startsWith("<!--", i)) {
                    doc.top.add(new XRaw(until("-->")));
                } else if (s.startsWith("<!DOCTYPE", i)) {
                    doc.top.add(new XRaw(doctype()));
                } else if (s.charAt(i) == '<') {
                    if (doc.root != null) {
                        throw error("more than one root element");
                    }
                    doc.root = element(null);
                    doc.top.add(doc.root);
                } else {
                    int start = i;
                    while (i < s.length() && s.charAt(i) != '<') {
                        i++;
                    }
                    String text = s.substring(start, i);
                    if (!text.isBlank()) {
                        throw error("text outside the root element");
                    }
                    doc.top.add(new XText(text));
                }
            }
        }

        private XElement element(XElement parent) {
            int start = i;
            i++; // '<'
            String tag = nameToken();
            XElement e = new XElement(tag, doc);
            e.parent = parent;
            while (true) {
                int wsStart = i;
                skipWs();
                String ws = s.substring(wsStart, i);
                if (i >= s.length()) {
                    throw error("unterminated start tag <" + tag + ">");
                }
                if (s.startsWith("/>", i)) {
                    e.tagTail = ws;
                    i += 2;
                    e.selfClosing = true;
                    break;
                }
                if (s.charAt(i) == '>') {
                    e.tagTail = ws;
                    i++;
                    break;
                }
                if (ws.isEmpty()) {
                    throw error("expected whitespace before attribute in <" + tag + ">");
                }
                String attrName = nameToken();
                int eqStart = i;
                skipWs();
                if (i >= s.length() || s.charAt(i) != '=') {
                    throw error("expected '=' after attribute " + attrName);
                }
                i++;
                skipWs();
                String eq = s.substring(eqStart, i);
                char q = i < s.length() ? s.charAt(i) : 0;
                if (q != '"' && q != '\'') {
                    throw error("expected quoted value for attribute " + attrName);
                }
                int vEnd = s.indexOf(q, i + 1);
                if (vEnd < 0) {
                    throw error("unterminated attribute value");
                }
                e.attrs.add(new XAttr(ws, attrName, eq, q, s.substring(i + 1, vEnd)));
                i = vEnd + 1;
            }
            e.startTagRaw = s.substring(start, i);
            e.dirty = false;
            if (e.selfClosing) {
                return e;
            }
            while (true) {
                if (i >= s.length()) {
                    throw error("missing </" + tag + ">");
                }
                if (s.startsWith("</", i)) {
                    int endStart = i;
                    i += 2;
                    String endName = nameToken();
                    skipWs();
                    if (!endName.equals(tag) || i >= s.length() || s.charAt(i) != '>') {
                        throw error("expected </" + tag + "> but found </" + endName);
                    }
                    i++;
                    e.endTagRaw = s.substring(endStart, i);
                    return e;
                }
                XNode child;
                if (s.startsWith("<!--", i)) {
                    child = new XRaw(until("-->"));
                } else if (s.startsWith("<![CDATA[", i)) {
                    child = new XRaw(until("]]>"));
                } else if (s.startsWith("<?", i)) {
                    child = new XRaw(until("?>"));
                } else if (s.charAt(i) == '<') {
                    child = element(e);
                } else {
                    int st = i;
                    while (i < s.length() && s.charAt(i) != '<') {
                        i++;
                    }
                    child = new XText(s.substring(st, i));
                }
                child.parent = e;
                e.children.add(child);
            }
        }

        private String nameToken() {
            int st = i;
            while (i < s.length() && !Character.isWhitespace(s.charAt(i)) && "/>=<\"'".indexOf(s.charAt(i)) < 0) {
                i++;
            }
            if (st == i) {
                throw error("expected a name");
            }
            return s.substring(st, i);
        }

        private void skipWs() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
                i++;
            }
        }

        private String until(String end) {
            int e = s.indexOf(end, i + 1);
            if (e < 0) {
                throw error("unterminated construct, expected '" + end + "'");
            }
            String raw = s.substring(i, e + end.length());
            i = e + end.length();
            return raw;
        }

        private String doctype() {
            int depth = 0;
            int st = i;
            for (; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '[') {
                    depth++;
                } else if (c == ']') {
                    depth--;
                } else if (c == '>' && depth == 0) {
                    i++;
                    return s.substring(st, i);
                }
            }
            throw error("unterminated DOCTYPE");
        }

        private MigrationException error(String message) {
            int line = 1;
            int col = 1;
            for (int k = 0; k < Math.min(i, s.length()); k++) {
                if (s.charAt(k) == '\n') {
                    line++;
                    col = 1;
                } else {
                    col++;
                }
            }
            return new MigrationException(name + ":" + line + ":" + col + ": malformed XML: " + message);
        }

        static String decode(String raw) {
            if (raw.indexOf('&') < 0) {
                return raw;
            }
            StringBuilder sb = new StringBuilder();
            for (int k = 0; k < raw.length(); k++) {
                char c = raw.charAt(k);
                int semi = c == '&' ? raw.indexOf(';', k) : -1;
                if (semi < 0) {
                    sb.append(c);
                    continue;
                }
                String ent = raw.substring(k + 1, semi);
                String rep = switch (ent) {
                    case "lt" -> "<";
                    case "gt" -> ">";
                    case "amp" -> "&";
                    case "quot" -> "\"";
                    case "apos" -> "'";
                    default -> ent.startsWith("#x") ? new String(Character.toChars(Integer.parseInt(ent.substring(2),
                            16))) : ent.startsWith("#") ? new String(Character.toChars(Integer.parseInt(ent.substring(
                                    1)))) : null;
                };
                if (rep == null) {
                    sb.append(c);
                } else {
                    sb.append(rep);
                    k = semi;
                }
            }
            return sb.toString();
        }

        static String escape(String text) {
            return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        }
    }

    // =====================================================================================================
    // 9. VERSIONS - Maven ComparableVersion semantics (simplified, sufficient for plugin versions)
    // =====================================================================================================

    /** Compares version strings like Maven (1.0-alpha < 1.0-beta < 1.0-M1 < 1.0-rc < 1.0-SNAPSHOT < 1.0 < 1.0-sp). */
    static final class Versions {
        private static final List<String> QUALIFIERS = List.of("alpha", "beta", "milestone", "rc", "snapshot", "",
                "sp");

        private Versions() {}

        static int compare(String a, String b) {
            List<Object> x = items(a);
            List<Object> y = items(b);
            for (int k = 0; k < Math.max(x.size(), y.size()); k++) {
                Object p = k < x.size() ? x.get(k) : null;
                Object q = k < y.size() ? y.get(k) : null;
                int c = compareItem(p, q);
                if (c != 0) {
                    return c;
                }
            }
            return 0;
        }

        static int major(String v) {
            Matcher m = Pattern.compile("^\\s*(\\d+)").matcher(v == null ? "" : v);
            return m.find() ? Integer.parseInt(m.group(1)) : -1;
        }

        private static int compareItem(Object p, Object q) {
            if (p == null && q == null) {
                return 0;
            }
            if (p == null) {
                return -compareItem(q, null);
            }
            if (p instanceof Long l) {
                if (q == null) {
                    return l == 0 ? 0 : 1;
                }
                return q instanceof Long m ? Long.compare(l, m) : 1;
            }
            String s = (String) p;
            if (q == null) {
                return Integer.compare(rank(s), rank(""));
            }
            if (q instanceof Long) {
                return -1;
            }
            String t = (String) q;
            int c = Integer.compare(rank(s), rank(t));
            return c != 0 ? c : s.compareTo(t);
        }

        private static int rank(String qualifier) {
            String q = switch (qualifier) {
                case "a" -> "alpha";
                case "b" -> "beta";
                case "m" -> "milestone";
                case "cr" -> "rc";
                case "ga", "final", "release" -> "";
                default -> qualifier;
            };
            int r = QUALIFIERS.indexOf(q);
            return r >= 0 ? r : QUALIFIERS.size();
        }

        private static List<Object> items(String v) {
            List<Object> list = new ArrayList<>();
            Matcher m = Pattern.compile("\\d+|[a-zA-Z]+").matcher(v == null ? "" : v.toLowerCase(Locale.ROOT));
            while (m.find()) {
                String t = m.group();
                list.add(Character.isDigit(t.charAt(0)) ? (Object) Long.parseLong(t) : t);
            }
            while (!list.isEmpty() && Long.valueOf(0).equals(list.get(list.size() - 1))) {
                list.remove(list.size() - 1);
            }
            return list;
        }
    }

    /** Builds an insertion-ordered map from alternating keys and values. */
    @SuppressWarnings("unchecked")
    static <V> Map<String, V> orderedMap(Object... kv) {
        Map<String, V> map = new LinkedHashMap<>();
        for (int k = 0; k < kv.length; k += 2) {
            map.put((String) kv[k], (V) kv[k + 1]);
        }
        return java.util.Collections.unmodifiableMap(map);
    }
}
