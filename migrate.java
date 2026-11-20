/*
 * migrate.java - migrates a Maven 3 project to Maven 4.0.0-rc-7, unattended.
 *
 * Run (JDK 17 or newer, nothing else to install):   java migrate.java [options] [project-dir]
 *
 * OVERVIEW
 *   1. Load:   all reactor POMs, .mvn/**, mvnw, mvnw.cmd into an immutable in-memory ProjectState.
 *   2. Baseline: build the unmodified project once with Maven 3 (mvn on the PATH) in a scratch copy.
 *   3. Apply:  run every MigrationRule of the RuleRegistry until none finds anything (MigrationEngine).
 *   4. Fix:    build the migrated state with Maven 4 (through the configured wrapper) in scratch copies, turn the log
 *              into Problems, ask FixRules for candidates, retry (at most Target.MAX_FIX_ATTEMPTS per problem).
 *   5. Write:  the project directory is written once, file by file atomically (skipped with --dry-run).
 *   6. Report: change log, unresolved issues, pre-existing problems, suggestions, logs (text or --format json).
 *
 * FILE LAYOUT (search for "SECTION:")
 *   Target and knowledge tables    - target Maven version and all version-specific facts (edit to retarget)
 *   Files                          - lossless file model, project loading, atomic writing
 *   Lossless XML                   - offset-preserving parser and text-splicing editor
 *   POM model helpers              - Pom, Reactor, MavenVersion
 *   Rule API                       - MigrationRule, FixRule, Finding, MigrationEngine
 *   RULES - ...                    - one class per rule; RuleRegistry lists them (the only list to edit)
 *   Effective model, Environment, Trial builds, Fix loop, --verify, Report
 *
 * ADDING A RULE: write one class implementing MigrationRule (content-based) or FixRule (reacts to trial-build
 * problems) next to the other rules, give it a RuleInfo with id, title, rationale and source, and add it to
 * RuleRegistry. Nothing else changes. See docs/ARCHITECTURE.md for a worked example.
 */

package migrate;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import javax.lang.model.SourceVersion;

/**
 * Entry point: parses options, runs the migration, prints the summary and exits with its exit code.
 */
final class Migrate {
    private Migrate() {}

    /**
     * Runs the script.
     *
     * @param args command-line arguments (see {@code --help})
     */
    public static void main(String[] args) {
        Options options;
        try {
            options = Options.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println("error: " + e.getMessage());
            System.err.println(Options.USAGE);
            System.exit(2);
            return;
        }
        if (options.help()) {
            System.out.println(Options.USAGE);
            return;
        }
        try {
            int code =
                    new Migration(options, options.json() ? System.err : System.out)
                            .run(System.out);
            System.exit(code);
        } catch (MigrationAbort e) {
            System.err.println("error: " + e.getMessage());
            System.err.println(
                    "Target Maven version: " + Target.MAVEN_VERSION + " (nothing was written)");
            System.exit(2);
        }
    }
}

/** A fatal condition that stops the script before anything is written (exit code 2). */
final class MigrationAbort extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param message explanation for the user
     */
    MigrationAbort(String message) {
        super(message);
    }

    /**
     * Creates the exception with its cause.
     *
     * @param message explanation for the user
     * @param cause the underlying exception
     */
    MigrationAbort(String message, Throwable cause) {
        super(message, cause);
    }
}

/**
 * Command-line options.
 *
 * @param projectDir project directory
 * @param dryRun show diffs, write nothing
 * @param force run even with uncommitted Git changes
 * @param json JSON output
 * @param verify compare effective POMs
 * @param maven3 Maven 3 command for the baseline and --verify
 * @param maven4 Maven 4 command for --verify (null: the migrated project's wrapper)
 * @param goals trial-build goals
 * @param buildArgs extra trial-build arguments
 * @param jdks explicit JDK homes
 * @param timeout timeout per build
 * @param noBuild skip all builds (content-based migration only)
 * @param settings user settings.xml (read only)
 * @param logDir directory for build logs
 * @param help print usage
 */
record Options(
        Path projectDir,
        boolean dryRun,
        boolean force,
        boolean json,
        boolean verify,
        String maven3,
        String maven4,
        List<String> goals,
        List<String> buildArgs,
        List<Path> jdks,
        Duration timeout,
        boolean noBuild,
        Path settings,
        Path logDir,
        boolean help) {

    /** Usage text. */
    static final String USAGE =
            String.join(
                    System.lineSeparator(),
                    "Usage: java migrate.java [options] [project-dir]",
                    "Migrates the Maven 3 project in project-dir (default: .) to Maven "
                            + Target.MAVEN_VERSION
                            + ".",
                    "",
                    "Options:",
                    "  --dry-run              show a unified diff of all planned changes; write"
                            + " nothing to the project",
                    "  --force                run although the Git working tree has uncommitted"
                            + " changes",
                    "  --format text|json     output format of the summary (default text)",
                    "  --verify               compare effective POMs before (Maven 3) and after"
                            + " (Maven 4)",
                    "  --maven3 <cmd>         Maven 3 command for the baseline and --verify"
                            + " (default: mvn on the PATH)",
                    "  --maven4 <cmd>         Maven 4 command for --verify (default: the migrated"
                            + " project's ./mvnw)",
                    "  --goals \"<goals>\"      goals of baseline and trial builds (default:"
                            + " verify)",
                    "  --build-args \"<args>\"  extra arguments for baseline and trial builds, e.g."
                            + " \"-DskipTests\"",
                    "  --jdk <path>           a JDK installation to consider for trial builds"
                            + " (repeatable)",
                    "  --timeout <seconds>    timeout per build; a timeout counts as a failed"
                            + " attempt (default 3600)",
                    "  --no-build             do not run any build (changes are then only"
                            + " determined from file contents)",
                    "  --settings <file>      settings.xml with mirrors/credentials (read only;"
                            + " default ~/.m2/settings.xml)",
                    "  --log-dir <dir>        directory for build logs (default: <system"
                            + " temp>/maven4-migrate-logs/<timestamp>)",
                    "  --help                 print this help",
                    "",
                    "Exit codes: 0 migrated without unresolved issues, 1 unresolved issues remain,"
                            + " 2 usage or fatal error.");

    /**
     * Parses arguments.
     *
     * @param args raw arguments
     * @return options
     * @throws IllegalArgumentException on unknown or incomplete options
     */
    static Options parse(String... args) {
        OptionsParser p = new OptionsParser();
        int i = 0;
        while (i < args.length) {
            i = p.accept(args, i);
        }
        return p.build();
    }

    /**
     * Parses a positive number of seconds.
     *
     * @param s text
     * @return seconds
     * @throws IllegalArgumentException if not a positive number
     */
    static long parseSeconds(String s) {
        try {
            long v = Long.parseLong(s);
            if (v <= 0) {
                throw new IllegalArgumentException("--timeout must be positive");
            }
            return v;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("--timeout needs a number of seconds", e);
        }
    }
}

// =====================================================================================================================
/** Accumulates option values while the arguments are read (one value option or flag per call). */
final class OptionsParser {
    private static final Map<String, Consumer<OptionsParser>> FLAGS =
            Map.of(
                    "--dry-run",
                            p -> {
                                p.dryRun = true;
                            },
                    "--force",
                            p -> {
                                p.force = true;
                            },
                    "--verify",
                            p -> {
                                p.verify = true;
                            },
                    "--no-build",
                            p -> {
                                p.noBuild = true;
                            },
                    "--help",
                            p -> {
                                p.help = true;
                            },
                    "-h",
                            p -> {
                                p.help = true;
                            });
    private static final Map<String, BiConsumer<OptionsParser, String>> VALUES =
            Map.of(
                    "--format", OptionsParser::format,
                    "--maven3",
                            (p, v) -> {
                                p.maven3 = v;
                            },
                    "--maven4",
                            (p, v) -> {
                                p.maven4 = v;
                            },
                    "--goals",
                            (p, v) -> {
                                p.goals = split(v);
                            },
                    "--build-args",
                            (p, v) -> {
                                p.buildArgs = split(v);
                            },
                    "--jdk", (p, v) -> p.jdks.add(Paths.get(v)),
                    "--timeout",
                            (p, v) -> {
                                p.timeout = Duration.ofSeconds(Options.parseSeconds(v));
                            },
                    "--settings",
                            (p, v) -> {
                                p.settings = Paths.get(v);
                            },
                    "--log-dir",
                            (p, v) -> {
                                p.logDir = Paths.get(v);
                            });
    private Path dir = Paths.get(".");
    private boolean dirSet;
    private boolean dryRun;
    private boolean force;
    private boolean json;
    private boolean verify;
    private boolean noBuild;
    private boolean help;
    private String maven3 = "mvn";
    private String maven4;
    private List<String> goals = List.of("verify");
    private List<String> buildArgs = List.of();
    private final List<Path> jdks = new ArrayList<>();
    private Duration timeout = Duration.ofHours(1);
    private Path settings =
            Paths.get(System.getProperty("user.home")).resolve(".m2").resolve("settings.xml");
    private Path logDir;

    /**
     * Reads the argument at {@code i} (and its value, if it takes one).
     *
     * @param args all arguments
     * @param i index of the argument to read
     * @return index of the next unread argument
     * @throws IllegalArgumentException for unknown options or a missing value
     */
    int accept(String[] args, int i) {
        String a = args[i];
        Consumer<OptionsParser> flag = FLAGS.get(a);
        if (flag != null) {
            flag.accept(this);
            return i + 1;
        }
        BiConsumer<OptionsParser, String> valued = VALUES.get(a);
        if (valued != null) {
            if (i + 1 >= args.length) {
                throw new IllegalArgumentException(a + " needs a value");
            }
            valued.accept(this, args[i + 1]);
            return i + 2;
        }
        if (a.startsWith("-") || dirSet) {
            throw new IllegalArgumentException("unknown argument: " + a);
        }
        dir = Paths.get(a);
        dirSet = true;
        return i + 1;
    }

    /**
     * Validates the collected values and creates the options.
     *
     * @return the options
     * @throws IllegalArgumentException if the goals would install or deploy
     */
    Options build() {
        boolean publishing =
                goals.stream()
                        .anyMatch(g ->
                                Objects.equals(g, "install")
                                        || Objects.equals(g, "deploy")
                                        || g.endsWith(":install")
                                        || g.endsWith(":deploy"));
        if (publishing) {
            throw new IllegalArgumentException(
                    "trial builds never install or deploy; use goals up to verify");
        }
        Path logs = logDir != null ? logDir : defaultLogDir();
        return new Options(
                dir.toAbsolutePath().normalize(),
                dryRun,
                force,
                json,
                verify,
                maven3,
                maven4,
                goals,
                buildArgs,
                List.copyOf(jdks),
                timeout,
                noBuild,
                settings,
                logs.toAbsolutePath().normalize(),
                help);
    }

    private static Path defaultLogDir() {
        String stamp =
                LocalDateTime.now(ZoneId.systemDefault())
                        .format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT));
        return Paths.get(System.getProperty("java.io.tmpdir"))
                .resolve("maven4-migrate-logs")
                .resolve(stamp);
    }

    private static void format(OptionsParser p, String value) {
        if (!Objects.equals(value, "json") && !Objects.equals(value, "text")) {
            throw new IllegalArgumentException("--format must be text or json");
        }
        p.json = Objects.equals(value, "json");
    }

    private static List<String> split(String s) {
        return Arrays.stream(s.trim().split("\\s+")).filter(x -> !x.isEmpty()).toList();
    }
}

// SECTION: Target and knowledge tables
// Everything that depends on the target Maven version lives here. Supporting a newer Maven release
// means regenerating
// this section (and re-verifying the rules); there is deliberately no --maven-version option.
// =====================================================================================================================

/** The single place that defines the migration target. */
final class Target {
    /**
     * The Maven version every migrated project is built with (latest 4.x on 2026-11-18; a release
     * candidate).
     */
    static final String MAVEN_VERSION = "4.0.0-rc-7";

    /**
     * SHA-256 of {@code apache-maven-4.0.0-rc-7-bin.zip}, computed from the file whose SHA-512
     * matches the official {@code .sha512} on Maven Central. Written to {@code
     * distributionSha256Sum} so the wrapper verifies the download.
     */
    static final String DISTRIBUTION_SHA256 =
            "6ef648cbd5d06c4669fb43256b2fd03954019d97ab4f42fdfaa0a2d46ede9f2e";

    /** Maven Wrapper version installed when a project has no usable script-only wrapper. */
    static final String WRAPPER_VERSION = "3.3.4";

    /** Maven requires Java 17 to run (whatsnewinmaven4.html, download page). */
    static final int MAVEN_MIN_JAVA = 17;

    /** POM model version introduced by Maven 4 (highest model in rc-7's maven.mdo). */
    static final String MODEL_VERSION = "4.1.0";

    /** Namespace of model 4.1.0. */
    static final String MODEL_NAMESPACE = "http://maven.apache.org/POM/4.1.0";

    /** Namespace of model 4.0.0. */
    static final String MODEL_NAMESPACE_400 = "http://maven.apache.org/POM/4.0.0";

    /** Schema location of model 4.1.0 (as written by rc-7's mvnup). */
    static final String MODEL_SCHEMA_LOCATION =
            MODEL_NAMESPACE + " https://maven.apache.org/xsd/maven-4.1.0.xsd";

    /** Maximum number of fix attempts per problem (section 6). */
    static final int MAX_FIX_ATTEMPTS = 5;

    /**
     * maven-compiler-plugin version used when {@code <build><sources><source><targetVersion>} is
     * written. 3.x ignores targetVersion; 4.0.0-beta-1/-beta-2 fail on rc-7; beta-3, beta-4 and
     * beta-5 work (trial builds, 2026-11-18). beta-4 is the 4.x pre-release that rc-7's mvnup
     * prescribes (latestPreRelease), so it is the lowest version that an authoritative source
     * states works well with Maven 4.
     */
    static final String COMPILER_FOR_SOURCES = "4.0.0-beta-4";

    /** Default repository of the Maven distribution and of the wrapper scripts. */
    static final String CENTRAL = "https://repo.maven.apache.org/maven2";

    private Target() {}

    /** Returns the distribution path below a repository root. */
    static String distributionPath() {
        return "org/apache/maven/apache-maven/"
                + MAVEN_VERSION
                + "/apache-maven-"
                + MAVEN_VERSION
                + "-bin.zip";
    }
}

/** Source references used in code comments, change logs and REPORT.md. */
final class Sources {
    /** Official "What's new in Maven 4" page. */
    static final String WHATS_NEW = "https://maven.apache.org/whatsnewinmaven4.html";

    /** Official migration guide. */
    static final String MIGRATION_GUIDE =
            "https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html";

    /** Official mvnup documentation. */
    static final String MVNUP_DOC = "https://maven.apache.org/tools/mvnup.html";

    /** rc-7 release notes. */
    static final String RELEASE_NOTES =
            "https://maven.apache.org/docs/4.0.0-rc-7/release-notes.html";

    /** Base URL of mvnup's strategies at the rc-7 tag. */
    static final String MVNUP_SRC =
            "https://github.com/apache/maven/blob/maven-4.0.0-rc-7/impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/mvnup/goals/";

    /** rc-7 POM model descriptor. */
    static final String MODEL_MDO =
            "https://github.com/apache/maven/blob/maven-4.0.0-rc-7/api/maven-api-model/src/main/mdo/maven.mdo";

    /** rc-7 super POM for model 4.1.0 (and 4.0.0). */
    static final String SUPER_POM =
            "https://github.com/apache/maven/blob/maven-4.0.0-rc-7/impl/maven-impl/src/main/resources/org/apache/maven/model/pom-4.0.0.xml";

    /** rc-7 CLI options. */
    static final String CLI_OPTIONS =
            "https://github.com/apache/maven/blob/maven-4.0.0-rc-7/impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/CommonsCliOptions.java";

    /** rc-7 maven.config parsing. */
    static final String MAVEN_PARSER =
            "https://github.com/apache/maven/blob/maven-4.0.0-rc-7/impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/mvn/MavenParser.java";

    /** rc-7 jvm.config parser. */
    static final String JVM_CONFIG_PARSER =
            "https://github.com/apache/maven/blob/maven-4.0.0-rc-7/apache-maven/src/assembly/maven/bin/JvmConfigParser.java";

    /** rc-7 bin/mvn script (script options such as --debug). */
    static final String MVN_SCRIPT =
            "https://github.com/apache/maven/blob/maven-4.0.0-rc-7/apache-maven/src/assembly/maven/bin/mvn";

    /** rc-7 project builder (handling of {@code <sources>}). */
    static final String PROJECT_BUILDER =
            "https://github.com/apache/maven/blob/maven-4.0.0-rc-7/impl/maven-core/src/main/java/org/apache/maven/project/DefaultProjectBuilder.java";

    /** rc-7 default lifecycle plugin versions. */
    static final String LIFECYCLE_VERSIONS =
            "https://github.com/apache/maven/blob/maven-4.0.0-rc-7/impl/maven-core/pom.xml";

    /** JDK source level retirement table used by rc-7. */
    static final String JDK_SOURCE_LEVELS =
            "https://github.com/apache/maven/blob/maven-4.0.0-rc-7/impl/maven-impl/src/main/java/org/apache/maven/impl/JdkSourceLevelSupport.java";

    /** Maven Wrapper documentation. */
    static final String WRAPPER_DOC = "https://maven.apache.org/wrapper/";

    /** Nisse README (OS detector drop-in replacement). */
    static final String NISSE = "https://github.com/maveniverse/nisse";

    /** rc-7 LookupInvoker: System.out/System.err lines are logged as "[stdout]"/"[stderr]". */
    static final String STDERR_PREFIX =
            "https://github.com/apache/maven/blob/maven-4.0.0-rc-7/impl/maven-cli/src/main/java/org/"
                + "apache/maven/cling/invoker/LookupInvoker.java";

    /** NoHttp's Checkstyle check (allowlist properties), tag 0.0.11 (latest release). */
    static final String NOHTTP_CHECK =
            "https://github.com/spring-io/nohttp/blob/0.0.11/nohttp-checkstyle/src/main/java/io/"
                    + "spring/nohttp/checkstyle/check/NoHttpCheck.java";

    /** NoHttp's built-in allowlist (has the 4.0.0 POM namespace, not 4.1.0), tag 0.0.11. */
    static final String NOHTTP_ALLOWLIST =
            "https://github.com/spring-io/nohttp/blob/0.0.11/nohttp/src/main/resources/io/spring/"
                    + "nohttp/allowlist.txt";

    /**
     * Trial builds run by the author against rc-7 on 2026-11-18 (see REPORT.md, "Verified by
     * experiment").
     */
    static final String EXPERIMENT = "REPORT.md#verified-by-experiment";

    private Sources() {}
}

/**
 * A plugin version known (from rc-7's mvnup) to be the minimum that works with Maven 4.
 *
 * @param ga {@code groupId:artifactId}
 * @param minVersion lowest version that works with Maven 4
 * @param latestPreRelease if the plugin has a 4.x pre-release line: the pre-release to use instead
 *     of downgrading
 * @param reason why older versions fail
 */
record KnownPluginMinimum(String ga, String minVersion, String latestPreRelease, String reason) {}

/** Knowledge tables taken from rc-7's mvnup and Maven core (sources are given per table). */
final class Knowledge {
    /** Reason text mvnup uses for most entries (MAVEN_4_COMPATIBILITY_REASON). */
    static final String M4 = "Maven 4 compatibility (mvnup: MAVEN_4_COMPATIBILITY_REASON)";

    /** Prefix of the default plugin group, to keep the table readable. */
    static final String P = Pom.DEFAULT_PLUGIN_GROUP + ":";

    /** The leading number of a version string. */
    static final Pattern LEADING_NUMBER = Pattern.compile("^(\\d+)");

    /**
     * Plugins known to fail with Maven 4 below a minimum version. Source: rc-7 mvnup
     * PluginUpgradeStrategy PLUGIN_UPGRADES. The checkstyle entry's "minJdk 21" from mvnup is not
     * copied: the plugin descriptor of 3.6.0 declares requiredJavaVersion 1.8, and the script reads
     * Java requirements from descriptors instead.
     */
    static final List<KnownPluginMinimum> PLUGIN_MINIMUMS =
            List.of(
                    new KnownPluginMinimum(
                            P + "maven-compiler-plugin",
                            "3.11.0",
                            "4.0.0-beta-4",
                            "versions before 3.11 cannot find ErrorProne under Maven 4"
                                    + " classloading"),
                    new KnownPluginMinimum(
                            "org.codehaus.mojo:exec-maven-plugin", "3.5.0", null, M4),
                    new KnownPluginMinimum(P + "maven-enforcer-plugin", "3.5.0", null, M4),
                    new KnownPluginMinimum(
                            "org.codehaus.mojo:flatten-maven-plugin", "1.2.7", null, M4),
                    new KnownPluginMinimum(
                            P + "maven-shade-plugin",
                            "3.5.0",
                            null,
                            M4
                                    + "; verified: 3.2.4 fails with NoSuchMethodError"
                                    + " Plugin.getGoals()"),
                    new KnownPluginMinimum(P + "maven-remote-resources-plugin", "3.0.0", null, M4),
                    new KnownPluginMinimum(P + "maven-surefire-plugin", "3.5.2", null, M4),
                    new KnownPluginMinimum(P + "maven-failsafe-plugin", "3.5.2", null, M4),
                    new KnownPluginMinimum(P + "maven-surefire-report-plugin", "3.5.2", null, M4),
                    new KnownPluginMinimum(
                            "net.alchim31.maven:scala-maven-plugin",
                            "4.9.5",
                            null,
                            "versions before 4.9.5 call add() on immutable lists returned by the"
                                    + " Maven 4 API"),
                    new KnownPluginMinimum(
                            P + "maven-resources-plugin",
                            "3.3.1",
                            null,
                            "4.0.0-beta-1 has API incompatibilities at runtime; use stable 3.3.1"),
                    new KnownPluginMinimum(
                            P + "maven-jar-plugin",
                            "3.4.1",
                            "4.0.0-beta-1",
                            "pre-releases were compiled against other Maven 4 API signatures;"
                                    + " 3.4.2+ have regressions"),
                    new KnownPluginMinimum(
                            P + "maven-install-plugin",
                            "3.1.4",
                            "4.0.0-beta-2",
                            "pre-releases were compiled against other Maven 4 API signatures"),
                    new KnownPluginMinimum(
                            P + "maven-deploy-plugin",
                            "3.1.4",
                            "4.0.0-beta-2",
                            "pre-releases were compiled against other Maven 4 API signatures"),
                    new KnownPluginMinimum(
                            P + "maven-clean-plugin",
                            "3.5.0",
                            "4.0.0-beta-2",
                            "pre-releases were compiled against other Maven 4 API signatures"),
                    new KnownPluginMinimum(
                            "org.codehaus.mojo:jaxb2-maven-plugin",
                            "3.2.0",
                            null,
                            "versions before 3.2.0 depend on jaxb-parent:3.0.0 whose XML Maven 4"
                                    + " rejects"),
                    new KnownPluginMinimum(
                            "io.quarkus:quarkus-maven-plugin",
                            "3.26.0",
                            null,
                            "Maven 4 compatibility (Aether API changes)"),
                    new KnownPluginMinimum(
                            "io.quarkus.platform:quarkus-maven-plugin",
                            "3.26.0",
                            null,
                            "Maven 4 compatibility (Aether API changes)"),
                    new KnownPluginMinimum(
                            "org.codehaus.gmavenplus:gmavenplus-plugin",
                            "4.2.0",
                            null,
                            "versions before 4.2.0 call mutating methods on immutable lists"
                                    + " returned by the Maven 4 API"),
                    new KnownPluginMinimum(
                            P + "maven-war-plugin",
                            "3.4.0",
                            null,
                            "older versions use XStream reflection that JDK 17 (required by Maven"
                                    + " 4) blocks"),
                    new KnownPluginMinimum(
                            P + "maven-ear-plugin",
                            "3.4.0",
                            null,
                            "older versions use plexus-archiver reflection that JDK 17 (required by"
                                    + " Maven 4) blocks"),
                    new KnownPluginMinimum(
                            "org.apache.felix:maven-bundle-plugin",
                            "5.1.1",
                            null,
                            "bndlib before 5.1.0 throws ConcurrentModificationException on JDK 17+"
                                    + " (FELIX-6259)"),
                    new KnownPluginMinimum(
                            "biz.aQute.bnd:bnd-maven-plugin",
                            "5.1.0",
                            null,
                            "versions before 5.1.0 throw ConcurrentModificationException on JDK 17+"
                                    + " (FELIX-6259)"),
                    new KnownPluginMinimum(P + "maven-checkstyle-plugin", "3.6.0", null, M4),
                    new KnownPluginMinimum(
                            P + "maven-toolchains-plugin",
                            "3.2.0",
                            null,
                            "versions before 3.2.0 lack select-jdk-toolchain"));

    /** Plugin dependencies known to fail below a minimum (mvnup PLUGIN_DEPENDENCY_UPGRADES). */
    static final List<KnownPluginMinimum> PLUGIN_DEPENDENCY_MINIMUMS =
            List.of(
                    new KnownPluginMinimum(
                            "org.codehaus.mojo:extra-enforcer-rules",
                            "1.4",
                            null,
                            "versions before 1.4 use a removed DependencyGraphBuilder API"));

    /**
     * Versions Maven rc-7 uses for plugins of the default lifecycle bindings when a project does
     * not pin them ({@code lifecycle.*} properties of maven-core 4.0.0-rc-7).
     */
    static final Map<String, String> LIFECYCLE_DEFAULTS =
            Map.ofEntries(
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

    /** Nisse extension version used by rc-7's mvnup as os-maven-plugin replacement. */
    static final String NISSE_VERSION = "0.4.4";

    /**
     * Standalone Nashorn used by rc-7's mvnup for antrun JavaScript (NashornCompatibilityStrategy).
     */
    static final String NASHORN_VERSION = "15.7";

    private Knowledge() {}

    /**
     * Returns the lowest {@code --release}/{@code -source} level the given JDK accepts (rc-7
     * JdkSourceLevelSupport).
     *
     * @param jdk JDK feature version
     * @return lowest supported level
     */
    static int lowestSourceLevel(int jdk) {
        if (jdk <= 8) {
            return 1;
        }
        if (jdk <= 11) {
            return 6;
        }
        if (jdk <= 20) {
            return 7;
        }
        return 8;
    }

    /**
     * Returns the known minimum for a plugin.
     *
     * @param ga plugin key
     * @return the known minimum, if listed
     */
    static Optional<KnownPluginMinimum> pluginMinimum(String ga) {
        return PLUGIN_MINIMUMS.stream().filter(k -> k.ga().equals(ga)).findFirst();
    }

    /**
     * Normalizes a Java version string ({@code 1.8}, {@code 8}, {@code 17.0.2}) to its feature
     * number.
     *
     * @param version version text
     * @return feature number, or -1 if not parseable
     */
    static int javaFeature(String version) {
        if (version == null) {
            return -1;
        }
        String v = version.trim();
        if (v.startsWith("1.") && v.length() > 2) {
            v = v.substring(2);
        }
        Matcher m = LEADING_NUMBER.matcher(v);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }
}

// =====================================================================================================================
// SECTION: Files
// In-memory representation of the project files the script may change. Text files keep their
// charset, byte-order mark
// and exact characters; binary files are kept as bytes and can only be deleted. All changes are
// made to an immutable
// ProjectState; the project directory is written exactly once at the end (FileWriter), atomically
// per file.
// =====================================================================================================================

/** Text helpers: decoding with charset detection, line-separator detection. */
final class TextFiles {
    private static final Pattern XML_ENCODING =
            Pattern.compile("^<\\?xml[^>]*encoding\\s*=\\s*[\"']([A-Za-z0-9._-]+)[\"']");

    private TextFiles() {}

    /**
     * Decodes bytes strictly. Order: byte-order mark, XML declaration encoding (for XML files),
     * UTF-8.
     *
     * @param path path used in error messages
     * @param bytes the raw file content
     * @param xml whether to honour an XML declaration
     * @return the decoded text with its charset and BOM flag
     * @throws IllegalStateException if the bytes are not valid in the detected charset
     */
    static DecodedText decode(String path, byte[] bytes, boolean xml) {
        if (startsWith(bytes, 0xEF, 0xBB, 0xBF)) {
            return new DecodedText(
                    strictDecode(path, bytes, 3, StandardCharsets.UTF_8),
                    StandardCharsets.UTF_8,
                    /* bom= */ true);
        }
        if (startsWith(bytes, 0xFE, 0xFF)) {
            return new DecodedText(
                    strictDecode(path, bytes, 2, StandardCharsets.UTF_16BE),
                    StandardCharsets.UTF_16BE,
                    /* bom= */ true);
        }
        if (startsWith(bytes, 0xFF, 0xFE)) {
            return new DecodedText(
                    strictDecode(path, bytes, 2, StandardCharsets.UTF_16LE),
                    StandardCharsets.UTF_16LE,
                    /* bom= */ true);
        }
        Charset charset = StandardCharsets.UTF_8;
        if (xml) {
            String head =
                    new String(bytes, 0, Math.min(bytes.length, 200), StandardCharsets.ISO_8859_1);
            Matcher m = XML_ENCODING.matcher(head);
            if (m.find()) {
                try {
                    charset = Charset.forName(m.group(1));
                } catch (IllegalArgumentException e) {
                    throw new IllegalStateException(
                            path + ": unsupported encoding declared: " + m.group(1), e);
                }
            }
        }
        return new DecodedText(strictDecode(path, bytes, 0, charset), charset, /* bom= */ false);
    }

    /**
     * Encodes text with a charset, optionally prefixed with the byte-order mark.
     *
     * @param text the text
     * @param charset target charset
     * @param bom whether to write a byte-order mark
     * @return encoded bytes
     */
    static byte[] encode(String text, Charset charset, boolean bom) {
        CharsetEncoder encoder =
                charset.newEncoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT);
        ByteBuffer body;
        try {
            body = encoder.encode(CharBuffer.wrap(text));
        } catch (CharacterCodingException e) {
            throw new IllegalStateException(
                    "text cannot be encoded as " + charset + ": " + e.getMessage(), e);
        }
        byte[] prefix = bom ? bomFor(charset) : new byte[0];
        byte[] out = new byte[prefix.length + body.remaining()];
        System.arraycopy(prefix, 0, out, 0, prefix.length);
        body.get(out, prefix.length, body.remaining());
        return out;
    }

    /**
     * Returns the dominant line separator of a text: CRLF if at least half of the line breaks are
     * CRLF, else LF.
     *
     * @param text any text
     * @return {@code "\r\n"} or {@code "\n"}
     */
    static String dominantLineSeparator(String text) {
        int lf = 0;
        int crlf = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                if (i > 0 && text.charAt(i - 1) == '\r') {
                    crlf++;
                } else {
                    lf++;
                }
            }
        }
        return crlf > 0 && crlf >= lf ? "\r\n" : "\n";
    }

    /**
     * Splits text into lines, keeping no separators; a trailing separator does not create an empty
     * last line.
     *
     * @param text any text
     * @return the lines
     */
    static List<String> lines(String text) {
        List<String> result = new ArrayList<>(Arrays.asList(text.split("\r?\n", -1)));
        if (!result.isEmpty() && result.get(result.size() - 1).isEmpty()) {
            result.remove(result.size() - 1);
        }
        return result;
    }

    private static boolean startsWith(byte[] bytes, int... prefix) {
        if (bytes.length < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if ((bytes[i] & 0xFF) != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    private static String strictDecode(String path, byte[] bytes, int offset, Charset charset) {
        CharsetDecoder decoder =
                charset.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(ByteBuffer.wrap(bytes, offset, bytes.length - offset)).toString();
        } catch (CharacterCodingException e) {
            throw new IllegalStateException(
                    path
                            + ": not valid "
                            + charset.name()
                            + "; the script refuses to edit a file it cannot decode losslessly",
                    e);
        }
    }

    private static byte[] bomFor(Charset charset) {
        if (Objects.equals(charset, StandardCharsets.UTF_16BE)) {
            return new byte[] {(byte) 0xFE, (byte) 0xFF};
        }
        if (Objects.equals(charset, StandardCharsets.UTF_16LE)) {
            return new byte[] {(byte) 0xFF, (byte) 0xFE};
        }
        return new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
    }
}

/**
 * Decoded file content.
 *
 * @param text decoded characters (without BOM)
 * @param charset charset used for decoding and for writing back
 * @param bom whether the file started with a byte-order mark
 */
record DecodedText(String text, Charset charset, boolean bom) {}

/**
 * One file of the in-memory project state. Paths are relative to the project directory and use
 * {@code /}.
 *
 * @param path relative path with forward slashes
 * @param text decoded text, or null for a binary file
 * @param bytes original bytes (for binary files and for change detection)
 * @param charset charset for text files
 * @param bom byte-order mark flag for text files
 * @param executable whether the file should be executable (wrapper scripts)
 * @param scope why the script may write this file
 */
// The byte array is never compared through the record's equals(); content comparisons use
// Arrays.equals.
@SuppressWarnings("ArrayRecordComponent")
record ProjectFile(
        String path,
        String text,
        byte[] bytes,
        Charset charset,
        boolean bom,
        boolean executable,
        FileScope scope) {

    /**
     * Creates a new always-in-scope UTF-8 text file (no BOM).
     *
     * @param path relative path
     * @param text content
     * @param executable whether the file is executable
     * @return the file
     */
    static ProjectFile created(String path, String text, boolean executable) {
        return new ProjectFile(
                path,
                text,
                new byte[0],
                StandardCharsets.UTF_8,
                /* bom= */ false,
                executable,
                FileScope.ALWAYS);
    }

    /** Returns true for files kept as bytes only. */
    boolean binary() {
        return text == null;
    }

    /**
     * Returns a copy with new text (charset, BOM and scope unchanged).
     *
     * @param newText the new content
     * @return the changed file
     */
    ProjectFile withText(String newText) {
        return new ProjectFile(path, newText, bytes, charset, bom, executable, scope);
    }

    /** Returns the bytes this file would be written as. */
    byte[] encoded() {
        return binary() ? bytes : TextFiles.encode(text, charset, bom);
    }
}

/** Why the script is allowed to write a file (section 5 of the specification). */
enum FileScope {
    /** POMs, the .mvn directory and the wrapper scripts: any rule may change them. */
    ALWAYS,
    /** Any other project file: only rules that fix a migration problem may change it. */
    FIX_ONLY
}

/**
 * An immutable snapshot of all files the script has loaded or changed. Files missing from the map
 * but present on disk are untouched; files in {@link #deleted()} are removed when the state is
 * written.
 *
 * @param files current files by relative path
 * @param deleted relative paths that will be deleted
 */
record ProjectState(SortedMap<String, ProjectFile> files, SortedSet<String> deleted) {

    /** Creates a state from files, copying the collections defensively. */
    ProjectState {
        files = Collections.unmodifiableSortedMap(new TreeMap<>(files));
        deleted = Collections.unmodifiableSortedSet(new TreeSet<>(deleted));
    }

    /**
     * Returns the text of a file.
     *
     * @param path relative path
     * @return the text, if the file exists in memory and is a text file
     */
    Optional<String> text(String path) {
        ProjectFile f = files.get(path);
        return f == null || f.binary() ? Optional.empty() : Optional.of(f.text());
    }

    /** Returns true if the state contains this file and it is not deleted. */
    boolean exists(String path) {
        return files.containsKey(path);
    }

    /**
     * Returns a state where a file has new text.
     *
     * @param path relative path of an existing file
     * @param newText the new content
     * @return the new state
     */
    ProjectState withText(String path, String newText) {
        ProjectFile f = files.get(path);
        if (f == null || f.binary()) {
            throw new IllegalArgumentException("not a loaded text file: " + path);
        }
        SortedMap<String, ProjectFile> copy = new TreeMap<>(files);
        copy.put(path, f.withText(newText));
        return new ProjectState(copy, deleted);
    }

    /**
     * Returns a state with a new or replaced file.
     *
     * @param file the file
     * @return the new state
     */
    ProjectState withFile(ProjectFile file) {
        SortedMap<String, ProjectFile> copy = new TreeMap<>(files);
        copy.put(file.path(), file);
        SortedSet<String> del = new TreeSet<>(deleted);
        del.remove(file.path());
        return new ProjectState(copy, del);
    }

    /**
     * Returns a state in which a file is deleted.
     *
     * @param path relative path
     * @return the new state
     */
    ProjectState without(String path) {
        SortedMap<String, ProjectFile> copy = new TreeMap<>(files);
        copy.remove(path);
        SortedSet<String> del = new TreeSet<>(deleted);
        del.add(path);
        return new ProjectState(copy, del);
    }

    /** Returns the relative paths of all POM files in the state, root first. */
    List<String> pomPaths() {
        return files.values().stream()
                .filter(f ->
                        f.scope() == FileScope.ALWAYS
                                && f.path().endsWith(".xml")
                                && !f.path().startsWith(".mvn/"))
                .map(ProjectFile::path)
                .sorted(
                        Comparator.comparingInt((String p) -> p.split("/").length)
                                .thenComparing(Comparator.naturalOrder()))
                .toList();
    }

    /**
     * Returns a stable fingerprint of the state, used to reuse trial-build results.
     *
     * @return hex SHA-256 over all paths and contents
     */
    String fingerprint() {
        MessageDigest digest = Hashing.sha256();
        for (ProjectFile f : files.values()) {
            digest.update(f.path().getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            digest.update(f.encoded());
            digest.update((byte) 0);
        }
        for (String d : deleted) {
            digest.update(("-" + d).getBytes(StandardCharsets.UTF_8));
        }
        return Hashing.hex(digest.digest());
    }

    /**
     * Returns the paths whose content differs between this state and {@code original}.
     *
     * @param original the state as loaded from disk
     * @return changed, added or deleted paths
     */
    SortedSet<String> changedPaths(ProjectState original) {
        SortedSet<String> changed = new TreeSet<>();
        for (ProjectFile f : files.values()) {
            ProjectFile o = original.files().get(f.path());
            if (o == null
                    || !Arrays.equals(o.encoded(), f.encoded())
                    || o.executable() != f.executable()) {
                changed.add(f.path());
            }
        }
        for (String d : deleted) {
            if (original.files().containsKey(d)) {
                changed.add(d);
            }
        }
        return changed;
    }
}

/** SHA-256 helpers. */
final class Hashing {
    private Hashing() {}

    /** Returns a new SHA-256 digest (always available on every JDK). */
    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by every Java platform", e);
        }
    }

    /**
     * Formats bytes as lower-case hex.
     *
     * @param bytes any bytes
     * @return hex string
     */
    static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16))
                    .append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }
}

/**
 * Read-only view of the project directory for rules (directory listings, files outside the loaded
 * state). Kept as an interface so that rules can be tested without a filesystem.
 */
interface ProjectView {
    /**
     * Lists the names of the direct subdirectories of a project-relative directory.
     *
     * @param dir relative directory ({@code ""} for the project root)
     * @return directory names, sorted
     */
    List<String> subdirectories(String dir);

    /**
     * Lists files below a relative directory (recursively), as project-relative paths.
     *
     * @param dir relative directory
     * @return relative file paths, sorted
     */
    List<String> filesBelow(String dir);

    /**
     * Returns true if a project-relative path exists on disk (file or directory).
     *
     * @param path relative path
     * @return whether it exists
     */
    boolean existsOnDisk(String path);

    /**
     * Reads a project file that is not part of the in-memory state.
     *
     * @param path relative path
     * @return the bytes, if the file exists
     */
    Optional<byte[]> read(String path);
}

/** {@link ProjectView} backed by the real project directory. */
final class DiskProjectView implements ProjectView {
    private static final Set<String> SKIPPED_DIRECTORIES =
            Set.of(".git", ".svn", ".hg", "node_modules", ".idea", "target");
    private final Path root;

    /**
     * Creates a view of a directory.
     *
     * @param root the project directory
     */
    DiskProjectView(Path root) {
        this.root = root;
    }

    @Override
    public List<String> subdirectories(String dir) {
        Path d = root.resolve(dir);
        if (!Files.isDirectory(d)) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(d)) {
            return s.filter(Files::isDirectory)
                    .map(p -> p.getFileName().toString())
                    .sorted()
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    @Override
    public List<String> filesBelow(String dir) {
        Path d = root.resolve(dir);
        if (!Files.isDirectory(d)) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        try {
            Files.walkFileTree(
                    d,
                    new SimpleFileVisitor<>() {
                        @Override
                        public FileVisitResult preVisitDirectory(
                                Path p, BasicFileAttributes attrs) {
                            return SKIPPED_DIRECTORIES.contains(p.getFileName().toString())
                                    ? FileVisitResult.SKIP_SUBTREE
                                    : FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFile(Path p, BasicFileAttributes attrs) {
                            result.add(relative(p));
                            return FileVisitResult.CONTINUE;
                        }
                    });
        } catch (IOException e) {
            return List.of();
        }
        Collections.sort(result);
        return result;
    }

    @Override
    public boolean existsOnDisk(String path) {
        return Files.exists(root.resolve(path));
    }

    @Override
    public Optional<byte[]> read(String path) {
        Path p = root.resolve(path);
        try {
            return Files.isRegularFile(p) ? Optional.of(Files.readAllBytes(p)) : Optional.empty();
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    private String relative(Path p) {
        return root.relativize(p).toString().replace('\\', '/');
    }
}

/**
 * Loads the always-in-scope files (all POMs of the reactor, {@code .mvn/**}, {@code mvnw}, {@code
 * mvnw.cmd}). Reactor POMs are found by following {@code <modules>}/{@code <subprojects>}
 * (including profiles) from the root POM, and by subproject discovery for model 4.1.0 POMs without
 * such a list.
 */
final class ProjectLoader {
    private static final Set<String> BINARY_EXTENSIONS =
            Set.of(".jar", ".class", ".zip", ".gz", ".png", ".jpg", ".ico");

    private ProjectLoader() {}

    /**
     * Loads the project.
     *
     * @param root project directory
     * @return the state as found on disk
     * @throws IOException on read errors
     * @throws IllegalStateException if a text file cannot be decoded or a POM cannot be parsed
     */
    static ProjectState load(Path root) throws IOException {
        SortedMap<String, ProjectFile> files = new TreeMap<>();
        for (String pom : reactorPoms(root)) {
            files.put(pom, loadFile(root, pom, FileScope.ALWAYS));
        }
        Path mvn = root.resolve(".mvn");
        if (Files.isDirectory(mvn)) {
            try (Stream<Path> s = Files.walk(mvn)) {
                for (Path p : s.filter(Files::isRegularFile).sorted().toList()) {
                    String rel = root.relativize(p).toString().replace('\\', '/');
                    files.put(rel, loadFile(root, rel, FileScope.ALWAYS));
                }
            }
        }
        for (String script : List.of("mvnw", "mvnw.cmd")) {
            if (Files.isRegularFile(root.resolve(script))) {
                files.put(script, loadFile(root, script, FileScope.ALWAYS));
            }
        }
        return new ProjectState(files, new TreeSet<>());
    }

    /**
     * Loads any project file into a {@link ProjectFile} with the given scope.
     *
     * @param root project directory
     * @param rel relative path
     * @param scope write scope
     * @return the loaded file
     * @throws IOException on read errors
     */
    static ProjectFile loadFile(Path root, String rel, FileScope scope) throws IOException {
        Path p = root.resolve(rel);
        byte[] bytes = Files.readAllBytes(p);
        boolean executable = isExecutable(p);
        if (BINARY_EXTENSIONS.stream().anyMatch(rel::endsWith)) {
            return new ProjectFile(
                    rel, null, bytes, StandardCharsets.UTF_8, /* bom= */ false, executable, scope);
        }
        DecodedText d = TextFiles.decode(rel, bytes, rel.endsWith(".xml"));
        return new ProjectFile(rel, d.text(), bytes, d.charset(), d.bom(), executable, scope);
    }

    private static boolean isExecutable(Path p) {
        try {
            return Files.getFileStore(p).supportsFileAttributeView("posix")
                    && Files.isExecutable(p);
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Finds all POMs of the reactor, root first.
     *
     * @param root project directory containing {@code pom.xml}
     * @return relative paths
     * @throws IOException on read errors
     */
    static List<String> reactorPoms(Path root) throws IOException {
        List<String> result = new ArrayList<>();
        Deque<String> queue = new ArrayDeque<>(List.of("pom.xml"));
        Set<String> seen = new HashSet<>();
        while (!queue.isEmpty()) {
            String pom = queue.removeFirst();
            if (!seen.add(pom) || !Files.isRegularFile(root.resolve(pom))) {
                continue;
            }
            result.add(pom);
            String dir = pom.contains("/") ? pom.substring(0, pom.lastIndexOf('/')) : "";
            XmlDocument doc =
                    XmlDocument.parse(
                            TextFiles.decode(
                                            pom,
                                            Files.readAllBytes(root.resolve(pom)),
                                            /* xml= */ true)
                                    .text());
            for (String module : declaredModules(doc)) {
                queue.addLast(modulePom(dir, module));
            }
            if (declaredModules(doc).isEmpty()
                    && Pom.isModel41(doc)
                    && Objects.equals(Pom.packagingOf(doc), "pom")) {
                for (String sub : new DiskProjectView(root).subdirectories(dir)) {
                    String candidate =
                            dir.isEmpty() ? sub + "/pom.xml" : dir + "/" + sub + "/pom.xml";
                    queue.addLast(candidate);
                }
            }
        }
        return result;
    }

    /**
     * Returns the module paths declared in modules/subprojects sections, including those of
     * profiles.
     *
     * @param doc a parsed POM
     * @return module directory (or POM file) paths as written
     */
    static List<String> declaredModules(XmlDocument doc) {
        List<String> modules = new ArrayList<>();
        List<XmlElement> containers = new ArrayList<>();
        containers.add(doc.root());
        doc.root().child("profiles").ifPresent(ps -> containers.addAll(ps.children("profile")));
        for (XmlElement c : containers) {
            for (String section : List.of("modules", "subprojects")) {
                c.child(section)
                        .ifPresent(s -> s.children().forEach(m -> modules.add(doc.textOf(m))));
            }
        }
        return modules;
    }

    /**
     * Resolves a module entry to the relative path of its POM.
     *
     * @param dir directory of the declaring POM
     * @param module module entry (directory or POM file path)
     * @return normalized relative POM path
     */
    static String modulePom(String dir, String module) {
        String m = module.replace('\\', '/');
        String rel = dir.isEmpty() ? m : dir + "/" + m;
        if (!rel.endsWith(".xml")) {
            rel = rel + "/pom.xml";
        }
        return PathNames.normalize(rel);
    }
}

/** Normalization of project-relative paths. */
final class PathNames {
    private static final Pattern SLASH = Pattern.compile("/");

    private PathNames() {}

    /**
     * Normalizes {@code .} and {@code ..} segments of a forward-slash path.
     *
     * @param path a relative path
     * @return the normalized path
     */
    static String normalize(String path) {
        Deque<String> parts = new ArrayDeque<>();
        for (String s : SLASH.split(path, -1)) {
            if (s.isEmpty() || Objects.equals(s, ".")) {
                continue;
            }
            if (Objects.equals(s, "..")
                    && !parts.isEmpty()
                    && !Objects.equals(parts.peekLast(), "..")) {
                parts.removeLast();
            } else {
                parts.addLast(s);
            }
        }
        return String.join("/", parts);
    }

    /**
     * Returns the directory part of a relative path ({@code ""} for files in the root).
     *
     * @param path relative path
     * @return parent directory
     */
    static String parentDir(String path) {
        int i = path.lastIndexOf('/');
        return i < 0 ? "" : path.substring(0, i);
    }

    /**
     * Joins a directory and a relative path.
     *
     * @param dir a directory ({@code ""} for root)
     * @param rel a relative path
     * @return normalized joined path
     */
    static String join(String dir, String rel) {
        return normalize(dir.isEmpty() ? rel : dir + "/" + rel);
    }
}

/**
 * Writes the final state to the project directory: one atomic replace per file (temporary file,
 * then move).
 */
final class FileWriterAtomic {
    private FileWriterAtomic() {}

    /**
     * Writes every changed file. Temporary files are created next to their targets so that the
     * final move is atomic on the same filesystem.
     *
     * @param root project directory
     * @param state final state
     * @param changed paths to write or delete
     * @throws IOException on write errors (files written before the error keep their new content)
     */
    static void write(Path root, ProjectState state, Collection<String> changed)
            throws IOException {
        List<Path> temporaries = new ArrayList<>();
        Map<Path, Path> moves = new LinkedHashMap<>();
        try {
            for (String rel : changed) {
                ProjectFile f = state.files().get(rel);
                if (f == null) {
                    continue;
                }
                Path target = root.resolve(rel);
                Files.createDirectories(target.getParent());
                Path tmp = Files.createTempFile(target.getParent(), ".migrate-", ".tmp");
                temporaries.add(tmp);
                Files.write(tmp, f.encoded());
                if (f.executable()) {
                    makeExecutable(tmp);
                }
                moves.put(tmp, target);
            }
            for (Map.Entry<Path, Path> m : moves.entrySet()) {
                try {
                    Files.move(
                            m.getKey(),
                            m.getValue(),
                            StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(m.getKey(), m.getValue(), StandardCopyOption.REPLACE_EXISTING);
                }
            }
            for (String rel : changed) {
                if (state.deleted().contains(rel)) {
                    Files.deleteIfExists(root.resolve(rel));
                }
            }
        } finally {
            for (Path t : temporaries) {
                Files.deleteIfExists(t);
            }
        }
    }

    private static void makeExecutable(Path p) throws IOException {
        if (Files.getFileStore(p).supportsFileAttributeView("posix")) {
            Set<PosixFilePermission> perms = EnumSet.copyOf(Files.getPosixFilePermissions(p));
            perms.add(PosixFilePermission.OWNER_EXECUTE);
            perms.add(PosixFilePermission.GROUP_EXECUTE);
            perms.add(PosixFilePermission.OTHERS_EXECUTE);
            Files.setPosixFilePermissions(p, perms);
        }
    }
}

// =====================================================================================================================
// SECTION: Lossless XML
// A small XML tokenizer that records exact source offsets, plus a text-splicing editor. Every edit
// replaces a character
// range of the original text, so everything outside the edited ranges stays identical: comments,
// whitespace, attribute
// quoting, entity references, CDATA sections and line endings. Standard JDK XML APIs (DOM, StAX,
// SAX) were rejected
// because they normalise whitespace inside tags, attribute quotes, entities and the XML declaration
// (see README).
// =====================================================================================================================

/** Thrown when a file cannot be parsed or edited safely. The file is then left untouched. */
final class XmlException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates an exception.
     *
     * @param message what went wrong and where
     */
    XmlException(String message) {
        super(message);
    }
}

/**
 * One attribute of a start tag, with the exact source offsets needed to edit it.
 *
 * @param name the qualified attribute name as written
 * @param value the decoded attribute value
 * @param start offset of the first character of the name
 * @param end offset just after the closing quote
 * @param valueStart offset of the first character inside the quotes
 * @param valueEnd offset of the closing quote
 */
record XmlAttribute(String name, String value, int start, int end, int valueStart, int valueEnd) {}

/**
 * An element of a parsed document. All offsets refer to {@link XmlDocument#text()}. For a
 * self-closing element {@code contentStart == contentEnd == end}. Instances are immutable once the
 * parser has finished them.
 */
final class XmlElement {
    private final String name;
    private final int start;
    private final int nameEnd;
    private final List<XmlAttribute> attributes;
    private final XmlElement parent;
    private final List<XmlElement> children = new ArrayList<>();
    private int contentStart;
    private int contentEnd;
    private int end;
    private boolean selfClosing;

    /**
     * Creates an element whose end offsets are filled in later by {@link #finish}.
     *
     * @param name qualified name
     * @param start offset of {@code <}
     * @param nameEnd offset after the name
     * @param attributes attributes in source order
     * @param parent parent element or null for the root
     */
    XmlElement(
            String name, int start, int nameEnd, List<XmlAttribute> attributes, XmlElement parent) {
        this.name = name;
        this.start = start;
        this.nameEnd = nameEnd;
        this.attributes = List.copyOf(attributes);
        this.parent = parent;
    }

    /**
     * Records the end offsets; called exactly once by the parser.
     *
     * @param newContentStart offset after the start tag
     * @param newContentEnd offset of the end tag
     * @param newEnd offset after the end tag
     * @param isSelfClosing whether the element was written as {@code <x/>}
     */
    void finish(int newContentStart, int newContentEnd, int newEnd, boolean isSelfClosing) {
        this.contentStart = newContentStart;
        this.contentEnd = newContentEnd;
        this.end = newEnd;
        this.selfClosing = isSelfClosing;
    }

    /**
     * Adds a parsed child; called by the parser only.
     *
     * @param child the child element
     */
    void addChild(XmlElement child) {
        children.add(child);
    }

    /** Returns the qualified element name as written. */
    String name() {
        return name;
    }

    /** Returns the local name without a namespace prefix (POM elements normally have none). */
    String localName() {
        int colon = name.indexOf(':');
        return colon < 0 ? name : name.substring(colon + 1);
    }

    /** Returns the offset of the opening {@code <}. */
    int start() {
        return start;
    }

    /** Returns the offset just after the element name in the start tag. */
    int nameEnd() {
        return nameEnd;
    }

    /** Returns the offset just after the start tag. */
    int contentStart() {
        return contentStart;
    }

    /** Returns the offset of the {@code </} of the end tag. */
    int contentEnd() {
        return contentEnd;
    }

    /** Returns the offset just after the end tag. */
    int end() {
        return end;
    }

    /** Returns true for {@code <x/>}. */
    boolean selfClosing() {
        return selfClosing;
    }

    /** Returns the attributes in source order. */
    List<XmlAttribute> attributes() {
        return attributes;
    }

    /** Returns the parent element, or null for the root. */
    XmlElement parent() {
        return parent;
    }

    /** Returns the child elements in source order. */
    List<XmlElement> children() {
        return Collections.unmodifiableList(children);
    }

    /**
     * Returns all children with the given local name.
     *
     * @param childName local name
     * @return matching children in source order
     */
    List<XmlElement> children(String childName) {
        return children.stream().filter(c -> c.localName().equals(childName)).toList();
    }

    /**
     * Returns the attribute with this qualified name.
     *
     * @param attributeName qualified name, e.g. {@code xsi:schemaLocation}
     * @return the attribute, if present
     */
    Optional<XmlAttribute> attribute(String attributeName) {
        return attributes.stream().filter(a -> a.name().equals(attributeName)).findFirst();
    }

    /**
     * Returns the first child with the given local name.
     *
     * @param childName local name
     * @return the child, if present
     */
    Optional<XmlElement> child(String childName) {
        return children.stream().filter(c -> c.localName().equals(childName)).findFirst();
    }

    /**
     * Follows a path of child names, taking the first match at every step.
     *
     * @param names child names from this element downwards
     * @return the element at the end of the path, if every step exists
     */
    Optional<XmlElement> path(String... names) {
        Optional<XmlElement> current = Optional.of(this);
        for (String n : names) {
            current = current.flatMap(e -> e.child(n));
        }
        return current;
    }

    /** Returns all descendants (depth first, excluding this element). */
    List<XmlElement> descendants() {
        List<XmlElement> result = new ArrayList<>();
        for (XmlElement c : children) {
            result.add(c);
            result.addAll(c.descendants());
        }
        return result;
    }

    /**
     * Returns the names from the root to this element joined with {@code /}, e.g. {@code
     * project/build/plugins}.
     */
    String pathString() {
        return parent == null ? localName() : parent.pathString() + "/" + localName();
    }
}

/** A parsed XML document: the original text plus the element tree with offsets. */
final class XmlDocument {
    private final String text;
    private final XmlElement root;

    /**
     * Creates a document; use {@link #parse(String)}.
     *
     * @param text the original text
     * @param root the parsed root element
     */
    XmlDocument(String text, XmlElement root) {
        this.text = text;
        this.root = root;
    }

    /**
     * Parses a document. Malformed input raises {@link XmlException} with line and column; the
     * parser never guesses.
     *
     * @param text the complete document text, already decoded and without byte-order mark
     * @return the parsed document
     */
    static XmlDocument parse(String text) {
        return new XmlParser(text).parseDocument();
    }

    /** Returns the exact original text. */
    String text() {
        return text;
    }

    /** Returns the root element. */
    XmlElement root() {
        return root;
    }

    /**
     * Returns the decoded, trimmed text of an element. Child elements are skipped; only text nodes
     * are joined.
     *
     * @param element the element
     * @return decoded text without surrounding whitespace
     */
    String textOf(XmlElement element) {
        if (element.selfClosing()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        int pos = element.contentStart();
        for (XmlElement c : element.children()) {
            sb.append(text, pos, c.start());
            pos = c.end();
        }
        sb.append(text, pos, element.contentEnd());
        return XmlText.decode(sb.toString()).trim();
    }

    /**
     * Returns the trimmed text of the named child.
     *
     * @param parent the parent element
     * @param childName local name of the child
     * @return the text, or null when the child is missing
     */
    String childText(XmlElement parent, String childName) {
        return parent.child(childName).map(this::textOf).orElse(null);
    }

    /**
     * Returns the source of an element including its tags.
     *
     * @param element the element
     * @return the exact source text
     */
    String source(XmlElement element) {
        return text.substring(element.start(), element.end());
    }

    /**
     * Returns the 1-based line number of an offset, for messages.
     *
     * @param offset character offset
     * @return line number
     */
    int lineOf(int offset) {
        int line = 1;
        for (int i = 0; i < offset && i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }
}

/** Recursive-descent tokenizer for the XML used in POMs and Maven configuration files. */
final class XmlParser {
    private final String text;
    private int pos;

    /**
     * Creates a parser for one document.
     *
     * @param text the document text
     */
    XmlParser(String text) {
        this.text = text;
    }

    /** Parses the prolog, exactly one root element and trailing comments or whitespace. */
    XmlDocument parseDocument() {
        skipMisc();
        if (pos >= text.length() || text.charAt(pos) != '<') {
            throw error("expected the root element");
        }
        XmlElement root = parseElement(null);
        skipMisc();
        if (pos != text.length()) {
            throw error("unexpected content after the root element");
        }
        return new XmlDocument(text, root);
    }

    private void skipMisc() {
        while (pos < text.length()) {
            if (Character.isWhitespace(text.charAt(pos))) {
                pos++;
            } else if (text.startsWith("<?", pos)) {
                pos = indexOrFail("?>", pos + 2) + 2;
            } else if (text.startsWith("<!--", pos)) {
                pos = indexOrFail("-->", pos + 4) + 3;
            } else if (text.startsWith("<!DOCTYPE", pos)) {
                skipDoctype();
            } else {
                return;
            }
        }
    }

    private void skipDoctype() {
        int depth = 0;
        while (pos < text.length()) {
            char c = text.charAt(pos);
            pos++;
            if (c == '[') {
                depth++;
            } else if (c == ']') {
                depth--;
            } else if (c == '>' && depth == 0) {
                return;
            }
        }
        throw error("unterminated DOCTYPE");
    }

    private XmlElement parseElement(XmlElement parent) {
        int start = pos;
        pos++;
        String name = readName();
        int nameEnd = pos;
        List<XmlAttribute> attributes = new ArrayList<>();
        boolean selfClosing = readAttributes(name, attributes);
        XmlElement element = new XmlElement(name, start, nameEnd, attributes, parent);
        if (selfClosing) {
            element.finish(pos, pos, pos, /* isSelfClosing= */ true);
            return element;
        }
        int contentStart = pos;
        while (true) {
            int lt = text.indexOf('<', pos);
            if (lt < 0) {
                throw error("missing end tag </" + name + ">");
            }
            pos = lt;
            if (text.startsWith("<!--", pos)) {
                pos = indexOrFail("-->", pos + 4) + 3;
            } else if (text.startsWith("<![CDATA[", pos)) {
                pos = indexOrFail("]]>", pos + 9) + 3;
            } else if (text.startsWith("<?", pos)) {
                pos = indexOrFail("?>", pos + 2) + 2;
            } else if (text.startsWith("</", pos)) {
                int contentEnd = pos;
                readEndTag(name);
                element.finish(contentStart, contentEnd, pos, /* isSelfClosing= */ false);
                return element;
            } else {
                element.addChild(parseElement(element));
            }
        }
    }

    /** Reads attributes up to {@code >} or {@code />}; returns true for a self-closing tag. */
    private boolean readAttributes(String name, List<XmlAttribute> attributes) {
        while (true) {
            skipWhitespace();
            if (pos >= text.length()) {
                throw error("unterminated start tag <" + name);
            }
            char c = text.charAt(pos);
            if (c == '/') {
                if (!text.startsWith("/>", pos)) {
                    throw error("expected '/>'");
                }
                pos += 2;
                return true;
            }
            if (c == '>') {
                pos++;
                return false;
            }
            attributes.add(readAttribute());
        }
    }

    private void readEndTag(String expectedName) {
        pos += 2;
        String endName = readName();
        if (!endName.equals(expectedName)) {
            throw error("end tag </" + endName + "> does not match <" + expectedName + ">");
        }
        skipWhitespace();
        if (pos >= text.length() || text.charAt(pos) != '>') {
            throw error("expected '>' in end tag");
        }
        pos++;
    }

    private XmlAttribute readAttribute() {
        final int start = pos;
        String name = readName();
        skipWhitespace();
        if (pos >= text.length() || text.charAt(pos) != '=') {
            throw error("expected '=' after attribute " + name);
        }
        pos++;
        skipWhitespace();
        if (pos >= text.length()) {
            throw error("unterminated attribute " + name);
        }
        char quote = text.charAt(pos);
        if (quote != '"' && quote != '\'') {
            throw error("attribute value must be quoted: " + name);
        }
        int valueStart = pos + 1;
        int valueEnd = text.indexOf(quote, valueStart);
        if (valueEnd < 0) {
            throw error("unterminated value of attribute " + name);
        }
        pos = valueEnd + 1;
        return new XmlAttribute(
                name,
                XmlText.decode(text.substring(valueStart, valueEnd)),
                start,
                pos,
                valueStart,
                valueEnd);
    }

    private String readName() {
        int s = pos;
        while (pos < text.length()) {
            char c = text.charAt(pos);
            if (Character.isWhitespace(c) || c == '>' || c == '/' || c == '=' || c == '<') {
                break;
            }
            pos++;
        }
        if (s == pos) {
            throw error("expected a name");
        }
        return text.substring(s, pos);
    }

    private void skipWhitespace() {
        while (pos < text.length() && Character.isWhitespace(text.charAt(pos))) {
            pos++;
        }
    }

    private int indexOrFail(String token, int from) {
        int i = text.indexOf(token, from);
        if (i < 0) {
            throw error("unterminated construct, missing '" + token + "'");
        }
        return i;
    }

    private XmlException error(String message) {
        int line = 1;
        int col = 1;
        for (int i = 0; i < Math.min(pos, text.length()); i++) {
            if (text.charAt(i) == '\n') {
                line++;
                col = 1;
            } else {
                col++;
            }
        }
        return new XmlException(
                "XML parse error at line " + line + ", column " + col + ": " + message);
    }
}

/** Entity and CDATA handling for element text and attribute values. */
final class XmlText {
    private XmlText() {}

    /**
     * Decodes predefined entities, numeric character references and CDATA sections, and drops
     * comments.
     *
     * @param raw source text between tags or inside attribute quotes
     * @return the decoded value; unknown entities are kept verbatim
     */
    static String decode(String raw) {
        if (raw.indexOf('&') < 0 && raw.indexOf('<') < 0) {
            return raw;
        }
        StringBuilder sb = new StringBuilder(raw.length());
        int i = 0;
        while (i < raw.length()) {
            if (raw.startsWith("<![CDATA[", i)) {
                int endIdx = raw.indexOf("]]>", i + 9);
                int stop = endIdx < 0 ? raw.length() : endIdx;
                sb.append(raw, i + 9, stop);
                i = endIdx < 0 ? raw.length() : endIdx + 3;
            } else if (raw.startsWith("<!--", i)) {
                int endIdx = raw.indexOf("-->", i + 4);
                i = endIdx < 0 ? raw.length() : endIdx + 3;
            } else if (raw.charAt(i) == '&' && raw.indexOf(';', i) > i) {
                int semi = raw.indexOf(';', i);
                sb.append(decodeEntity(raw.substring(i + 1, semi)));
                i = semi + 1;
            } else {
                sb.append(raw.charAt(i));
                i++;
            }
        }
        return sb.toString();
    }

    private static String decodeEntity(String entity) {
        return switch (entity) {
            case "lt" -> "<";
            case "gt" -> ">";
            case "amp" -> "&";
            case "quot" -> "\"";
            case "apos" -> "'";
            default -> decodeNumericEntity(entity);
        };
    }

    private static String decodeNumericEntity(String entity) {
        try {
            if (entity.startsWith("#x")) {
                return new String(Character.toChars(Integer.parseInt(entity.substring(2), 16)));
            }
            if (entity.startsWith("#")) {
                return new String(Character.toChars(Integer.parseInt(entity.substring(1))));
            }
        } catch (IllegalArgumentException e) {
            return "&" + entity + ";";
        }
        return "&" + entity + ";";
    }

    /**
     * Escapes a value for element content.
     *
     * @param value plain text
     * @return text safe to place between tags
     */
    static String escapeText(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /**
     * Escapes a value for a double-quoted attribute.
     *
     * @param value plain text
     * @return text safe to place inside {@code "..."}
     */
    static String escapeAttribute(String value) {
        return escapeText(value).replace("\"", "&quot;");
    }
}

/**
 * A replacement of the character range {@code [start, end)} by {@code replacement}. An insertion
 * has {@code start == end}.
 *
 * @param start first replaced offset
 * @param end offset after the replaced range
 * @param replacement new text
 */
record TextEdit(int start, int end, String replacement) {

    /**
     * Applies non-overlapping edits to a text. Insertions at the same offset keep their given
     * order.
     *
     * @param text original text
     * @param edits edits referring to offsets of {@code text}
     * @return the edited text
     * @throws XmlException if two edits overlap, which would make the result ambiguous
     */
    static String applyAll(String text, List<TextEdit> edits) {
        List<TextEdit> sorted = new ArrayList<>(edits);
        sorted.sort(Comparator.comparingInt(TextEdit::start).thenComparingInt(TextEdit::end));
        StringBuilder sb = new StringBuilder(text.length() + 256);
        int pos = 0;
        for (TextEdit e : sorted) {
            if (e.start() < pos) {
                throw new XmlException("overlapping edits at offset " + e.start());
            }
            sb.append(text, pos, e.start()).append(e.replacement());
            pos = e.end();
        }
        sb.append(text.substring(pos));
        return sb.toString();
    }
}

/**
 * Formatting conventions detected from one document: the line separator and the indentation unit.
 * Inserted text uses them so that a file keeps its style.
 *
 * @param lineSeparator {@code "\n"} or {@code "\r\n"}
 * @param indentUnit one indentation step, e.g. four spaces or a tab
 */
record XmlFormatting(String lineSeparator, String indentUnit) {

    /**
     * Detects the conventions of a document. Line separator: CRLF if most line breaks are CRLF.
     * Indentation: the smallest positive indentation step between an element and its first indented
     * child.
     *
     * @param doc the parsed document
     * @return detected conventions, defaulting to LF and four spaces
     */
    static XmlFormatting detect(XmlDocument doc) {
        String text = doc.text();
        String separator = TextFiles.dominantLineSeparator(text);
        String unit = detectIndentUnit(doc);
        return new XmlFormatting(separator, unit);
    }

    private static String detectIndentUnit(XmlDocument doc) {
        Map<String, Integer> votes = new HashMap<>();
        for (XmlElement e : doc.root().descendants()) {
            XmlElement p = e.parent();
            String own = XmlEditor.lineIndentOf(doc.text(), e.start());
            String parentIndent = XmlEditor.lineIndentOf(doc.text(), p.start());
            if (own != null
                    && parentIndent != null
                    && own.length() > parentIndent.length()
                    && own.startsWith(parentIndent)) {
                votes.merge(own.substring(parentIndent.length()), 1, Integer::sum);
            }
        }
        return votes.entrySet().stream()
                .max(
                        Map.Entry.<String, Integer>comparingByValue()
                                .thenComparing(Map.Entry.comparingByKey()))
                .map(Map.Entry::getKey)
                .orElse("    ");
    }

    /**
     * Returns the indentation for a child of an element whose own indentation is {@code
     * parentIndent}.
     *
     * @param parentIndent indentation of the parent element's line
     * @return parent indentation plus one unit
     */
    String childIndent(String parentIndent) {
        return parentIndent + indentUnit;
    }
}

/**
 * Collects edits for one XML document and produces the edited text. Methods compute offsets from
 * the parsed tree of the original text; callers re-parse after {@link #result()} before making
 * dependent edits.
 */
final class XmlEditor {
    private final XmlDocument doc;
    private final XmlFormatting formatting;
    private final List<TextEdit> edits = new ArrayList<>();

    /**
     * Creates an editor for a document.
     *
     * @param doc the parsed document
     */
    XmlEditor(XmlDocument doc) {
        this.doc = doc;
        this.formatting = XmlFormatting.detect(doc);
    }

    /** Returns the document being edited (the original, unedited tree). */
    XmlDocument document() {
        return doc;
    }

    /** Returns the detected formatting conventions. */
    XmlFormatting formatting() {
        return formatting;
    }

    /** Returns a copy of the recorded edits. */
    List<TextEdit> edits() {
        return List.copyOf(edits);
    }

    /** Returns true if at least one edit was recorded. */
    boolean hasEdits() {
        return !edits.isEmpty();
    }

    /** Returns the edited text. */
    String result() {
        return TextEdit.applyAll(doc.text(), edits);
    }

    /**
     * Replaces the text content of a leaf element, keeping surrounding whitespace inside the
     * element.
     *
     * @param element a leaf element
     * @param value the new plain-text value
     */
    void setText(XmlElement element, String value) {
        String escaped = XmlText.escapeText(value);
        if (element.selfClosing()) {
            edits.add(
                    new TextEdit(
                            element.start(),
                            element.end(),
                            "<" + element.name() + ">" + escaped + "</" + element.name() + ">"));
            return;
        }
        String content = doc.text().substring(element.contentStart(), element.contentEnd());
        int lead = 0;
        while (lead < content.length() && Character.isWhitespace(content.charAt(lead))) {
            lead++;
        }
        int trail = content.length();
        while (trail > lead && Character.isWhitespace(content.charAt(trail - 1))) {
            trail--;
        }
        edits.add(
                new TextEdit(
                        element.contentStart() + lead, element.contentStart() + trail, escaped));
    }

    /**
     * Replaces a substring inside the raw content of a leaf element (used to rewrite expressions in
     * place).
     *
     * @param element a leaf element
     * @param newRawContent the new raw content (already escaped)
     */
    void replaceRawContent(XmlElement element, String newRawContent) {
        edits.add(new TextEdit(element.contentStart(), element.contentEnd(), newRawContent));
    }

    /**
     * Renames an element in both its start and end tag.
     *
     * @param element the element
     * @param newName the new qualified name
     */
    void rename(XmlElement element, String newName) {
        edits.add(new TextEdit(element.start() + 1, element.nameEnd(), newName));
        if (!element.selfClosing()) {
            edits.add(
                    new TextEdit(
                            element.contentEnd() + 2,
                            element.contentEnd() + 2 + element.name().length(),
                            newName));
        }
    }

    /**
     * Removes an element. If it is alone on its line, the whole line is removed so no blank line
     * remains.
     *
     * @param element the element to remove
     */
    void remove(XmlElement element) {
        String text = doc.text();
        int lineStart = startOfLineIfOnlyWhitespaceBefore(text, element.start());
        int afterEnd = element.end();
        int lineEnd = afterEnd;
        while (lineEnd < text.length()
                && (text.charAt(lineEnd) == ' ' || text.charAt(lineEnd) == '\t')) {
            lineEnd++;
        }
        boolean aloneOnLine =
                lineStart >= 0
                        && (lineEnd >= text.length()
                                || text.charAt(lineEnd) == '\r'
                                || text.charAt(lineEnd) == '\n');
        if (aloneOnLine && lineStart > 0) {
            int from = lineStart;
            if (from > 0 && text.charAt(from - 1) == '\n') {
                from--;
                if (from > 0 && text.charAt(from - 1) == '\r') {
                    from--;
                }
            }
            edits.add(new TextEdit(from, lineEnd, ""));
        } else {
            edits.add(new TextEdit(element.start(), element.end(), ""));
        }
    }

    /**
     * Replaces an element (tags included) by raw XML text.
     *
     * @param element the element
     * @param xml replacement source text
     */
    void replaceElement(XmlElement element, String xml) {
        edits.add(new TextEdit(element.start(), element.end(), xml));
    }

    /**
     * Sets an attribute value, adding the attribute after the last existing one if missing.
     *
     * @param element the element
     * @param attributeName qualified attribute name
     * @param value plain-text value
     */
    void setAttribute(XmlElement element, String attributeName, String value) {
        Optional<XmlAttribute> existing = element.attribute(attributeName);
        String escaped = XmlText.escapeAttribute(value);
        if (existing.isPresent()) {
            edits.add(
                    new TextEdit(existing.get().valueStart(), existing.get().valueEnd(), escaped));
            return;
        }
        int insertAt =
                element.attributes().isEmpty()
                        ? element.nameEnd()
                        : element.attributes().get(element.attributes().size() - 1).end();
        edits.add(new TextEdit(insertAt, insertAt, " " + attributeName + "=\"" + escaped + "\""));
    }

    /**
     * Removes an attribute together with the whitespace in front of it.
     *
     * @param element the element
     * @param attribute the attribute to remove
     */
    void removeAttribute(XmlElement element, XmlAttribute attribute) {
        int from = attribute.start();
        while (from > element.nameEnd() && Character.isWhitespace(doc.text().charAt(from - 1))) {
            from--;
        }
        edits.add(new TextEdit(from, attribute.end(), ""));
    }

    /**
     * Inserts a new child element (given as a snippet) into {@code parent}, after {@code after} if
     * not null, otherwise as the last child. Indentation follows the document's conventions.
     *
     * @param parent the parent element
     * @param after the sibling to insert after, or null to append
     * @param snippet the element to insert
     */
    void insertChild(XmlElement parent, XmlElement after, XmlSnippet snippet) {
        String parentIndent = indentOf(parent);
        String childIndent = formatting.childIndent(parentIndent);
        String sep = formatting.lineSeparator();
        String rendered = snippet.render(childIndent, formatting);
        if (parent.selfClosing()) {
            String open =
                    doc.text().substring(parent.start(), parent.end() - 2).stripTrailing() + ">";
            edits.add(
                    new TextEdit(
                            parent.start(),
                            parent.end(),
                            open
                                    + sep
                                    + childIndent
                                    + rendered
                                    + sep
                                    + parentIndent
                                    + "</"
                                    + parent.name()
                                    + ">"));
            return;
        }
        int insertAt;
        if (after == null && !parent.children().isEmpty()) {
            insertAt = parent.children().get(parent.children().size() - 1).end();
            insertAt = skipTrailingCommentOnSameLine(insertAt);
        } else if (after == null) {
            String content = doc.text().substring(parent.contentStart(), parent.contentEnd());
            if (content.isBlank()) {
                edits.add(
                        new TextEdit(
                                parent.contentStart(),
                                parent.contentEnd(),
                                sep + childIndent + rendered + sep + parentIndent));
                return;
            }
            insertAt = parent.contentEnd();
            String before = doc.text().substring(parent.contentStart(), insertAt);
            int trailingWs = before.length() - before.stripTrailing().length();
            insertAt -= trailingWs;
        } else {
            insertAt = after.end();
        }
        edits.add(new TextEdit(insertAt, insertAt, sep + childIndent + rendered));
    }

    /**
     * Inserts a new child element as the first child of {@code parent}.
     *
     * @param parent the parent element (must not be self-closing)
     * @param snippet the element to insert
     */
    void insertFirstChild(XmlElement parent, XmlSnippet snippet) {
        if (parent.selfClosing() || parent.children().isEmpty()) {
            insertChild(parent, null, snippet);
            return;
        }
        String childIndent = formatting.childIndent(indentOf(parent));
        String rendered = snippet.render(childIndent, formatting);
        edits.add(
                new TextEdit(
                        parent.contentStart(),
                        parent.contentStart(),
                        formatting.lineSeparator() + childIndent + rendered));
    }

    /**
     * Inserts a child at the position given by a canonical element order: after the last existing
     * child that comes earlier in {@code order}, or first if none does. Children not mentioned in
     * {@code order} are treated as late.
     *
     * @param parent the parent element
     * @param snippet the element to insert
     * @param order canonical local names of the parent's children
     */
    void insertChildOrdered(XmlElement parent, XmlSnippet snippet, List<String> order) {
        int newIndex = order.indexOf(snippet.name());
        XmlElement after = null;
        boolean anyLater = false;
        for (XmlElement c : parent.children()) {
            int idx = order.indexOf(c.localName());
            if (idx >= 0 && newIndex >= 0 && idx <= newIndex) {
                after = c;
            } else {
                anyLater = true;
            }
        }
        if (after == null && anyLater && !parent.children().isEmpty()) {
            insertFirstChild(parent, snippet);
        } else {
            insertChild(parent, after, snippet);
        }
    }

    /**
     * Returns the indentation of the line on which an element starts, or the parent's indentation
     * plus one unit when the element does not start a line.
     *
     * @param element the element
     * @return indentation string
     */
    String indentOf(XmlElement element) {
        String own = lineIndentOf(doc.text(), element.start());
        if (own != null) {
            return own;
        }
        return element.parent() == null ? "" : formatting.childIndent(indentOf(element.parent()));
    }

    private int skipTrailingCommentOnSameLine(int offset) {
        String text = doc.text();
        int i = offset;
        while (i < text.length() && (text.charAt(i) == ' ' || text.charAt(i) == '\t')) {
            i++;
        }
        if (text.startsWith("<!--", i)) {
            int close = text.indexOf("-->", i);
            int nl = text.indexOf('\n', i);
            if (close >= 0 && (nl < 0 || close < nl)) {
                return close + 3;
            }
        }
        return offset;
    }

    /**
     * Returns the whitespace between the start of the line and {@code offset}, or null if other
     * text precedes it.
     *
     * @param text document text
     * @param offset an offset in the text
     * @return indentation or null
     */
    static String lineIndentOf(String text, int offset) {
        int lineStart = startOfLineIfOnlyWhitespaceBefore(text, offset);
        return lineStart < 0 ? null : text.substring(lineStart, offset);
    }

    private static int startOfLineIfOnlyWhitespaceBefore(String text, int offset) {
        int i = offset;
        while (i > 0) {
            char c = text.charAt(i - 1);
            if (c == '\n') {
                return i;
            }
            if (c != ' ' && c != '\t') {
                return -1;
            }
            i--;
        }
        return 0;
    }
}

/**
 * A small element tree to insert into a document. Rendering uses the document's indentation and
 * line separator. A verbatim snippet is copied exactly as given (used to move existing elements
 * without reformatting them).
 *
 * @param name element name
 * @param text text content for a leaf, or null
 * @param children child snippets (empty for a leaf)
 * @param verbatim exact source to insert instead of rendering, or null
 */
record XmlSnippet(String name, String text, List<XmlSnippet> children, String verbatim) {

    /**
     * Creates a leaf element with text.
     *
     * @param name element name
     * @param text plain-text content
     * @return the snippet
     */
    static XmlSnippet leaf(String name, String text) {
        return new XmlSnippet(name, text, List.of(), null);
    }

    /**
     * Creates an element with children.
     *
     * @param name element name
     * @param children child snippets
     * @return the snippet
     */
    static XmlSnippet element(String name, XmlSnippet... children) {
        return new XmlSnippet(name, null, List.of(children), null);
    }

    /**
     * Creates an element with a list of children.
     *
     * @param name element name
     * @param children child snippets
     * @return the snippet
     */
    static XmlSnippet element(String name, List<XmlSnippet> children) {
        return new XmlSnippet(name, null, List.copyOf(children), null);
    }

    /**
     * Creates a snippet that inserts existing source text unchanged.
     *
     * @param name element name (for ordering decisions)
     * @param source exact XML source of the element
     * @return the snippet
     */
    static XmlSnippet verbatim(String name, String source) {
        return new XmlSnippet(name, null, List.of(), source);
    }

    /**
     * Renders the snippet; the first line is not indented (the caller places it), following lines
     * are.
     *
     * @param indent indentation of the snippet's own line
     * @param formatting document conventions
     * @return XML source text
     */
    String render(String indent, XmlFormatting formatting) {
        if (verbatim != null) {
            return verbatim;
        }
        if (children.isEmpty()) {
            return text == null
                    ? "<" + name + "/>"
                    : "<" + name + ">" + XmlText.escapeText(text) + "</" + name + ">";
        }
        StringBuilder sb = new StringBuilder("<").append(name).append('>');
        String childIndent = formatting.childIndent(indent);
        for (XmlSnippet c : children) {
            sb.append(formatting.lineSeparator())
                    .append(childIndent)
                    .append(c.render(childIndent, formatting));
        }
        sb.append(formatting.lineSeparator()).append(indent).append("</").append(name).append('>');
        return sb.toString();
    }
}

// =====================================================================================================================
// SECTION: POM model helpers
// Read-only queries over parsed POMs (coordinates, parents, plugins, properties) and the reactor
// built from them.
// =====================================================================================================================

/**
 * Maven coordinates.
 *
 * @param groupId group id (may be null if unknown)
 * @param artifactId artifact id
 * @param version version (may be null if unknown)
 */
record Gav(String groupId, String artifactId, String version) {
    /** Returns {@code groupId:artifactId}. */
    String ga() {
        return groupId + ":" + artifactId;
    }

    @Override
    public String toString() {
        return groupId + ":" + artifactId + ":" + version;
    }
}

/** Queries over one parsed POM. */
final class Pom {
    /** Default plugin group id used when a plugin declares none. */
    static final String DEFAULT_PLUGIN_GROUP = "org.apache.maven.plugins";

    private final String path;
    private final XmlDocument doc;

    /**
     * Wraps a parsed POM.
     *
     * @param path project-relative path
     * @param doc parsed document
     */
    Pom(String path, XmlDocument doc) {
        this.path = path;
        this.doc = doc;
    }

    /**
     * Parses a POM from the state.
     *
     * @param state project state
     * @param path relative POM path
     * @return the POM
     */
    static Pom of(ProjectState state, String path) {
        String text =
                state.text(path)
                        .orElseThrow(() -> new IllegalStateException("POM not loaded: " + path));
        return new Pom(path, XmlDocument.parse(text));
    }

    /** Returns the project-relative path. */
    String path() {
        return path;
    }

    /** Returns the project-relative directory ({@code ""} for the root). */
    String dir() {
        return PathNames.parentDir(path);
    }

    /** Returns the parsed document. */
    XmlDocument doc() {
        return doc;
    }

    /** Returns the {@code <project>} element. */
    XmlElement root() {
        return doc.root();
    }

    /**
     * Returns the trimmed text of a direct child of {@code <project>}.
     *
     * @param name local name
     * @return text or null
     */
    String text(String name) {
        return doc.childText(root(), name);
    }

    /** Returns the {@code <parent>} element, if any. */
    Optional<XmlElement> parent() {
        return root().child("parent");
    }

    /** Returns the packaging, defaulting to {@code jar}. */
    String packaging() {
        String p = text("packaging");
        return p == null || p.isEmpty() ? "jar" : p;
    }

    /**
     * Returns the packaging of a document, defaulting to {@code jar}.
     *
     * @param d parsed POM
     * @return packaging
     */
    static String packagingOf(XmlDocument d) {
        String p = d.childText(d.root(), "packaging");
        return p == null || p.isEmpty() ? "jar" : p;
    }

    /**
     * Returns true if the document is a model 4.1.0 POM (by modelVersion or namespace).
     *
     * @param d parsed POM
     * @return whether model 4.1.0 applies
     */
    static boolean isModel41(XmlDocument d) {
        String mv = d.childText(d.root(), "modelVersion");
        if (mv != null && !mv.isEmpty()) {
            return Objects.equals(mv, Target.MODEL_VERSION);
        }
        return d.root()
                .attribute("xmlns")
                .map(a -> Objects.equals(a.value(), Target.MODEL_NAMESPACE))
                .orElse(false);
    }

    /** Returns true if this POM uses model 4.1.0. */
    boolean isModel41() {
        return isModel41(doc);
    }

    /** Returns the declared properties in source order (name to raw value). */
    Map<String, String> properties() {
        Map<String, String> props = new LinkedHashMap<>();
        root().child("properties")
                .ifPresent(
                        ps -> ps.children().forEach(p -> props.put(p.localName(), doc.textOf(p))));
        return props;
    }

    /**
     * Returns the {@code <project>} element plus every {@code <profile>} element (both can hold
     * build sections).
     */
    List<XmlElement> modelBases() {
        List<XmlElement> bases = new ArrayList<>();
        bases.add(root());
        root().child("profiles").ifPresent(ps -> bases.addAll(ps.children("profile")));
        return bases;
    }

    /**
     * Returns every {@code <plugins>} container: build/plugins and build/pluginManagement/plugins
     * of the project and of all profiles.
     *
     * @return plugin containers
     */
    List<XmlElement> pluginContainers() {
        List<XmlElement> result = new ArrayList<>();
        for (XmlElement base : modelBases()) {
            base.path("build", "plugins").ifPresent(result::add);
            base.path("build", "pluginManagement", "plugins").ifPresent(result::add);
        }
        return result;
    }

    /** Returns every {@code <plugin>} element of {@link #pluginContainers()}. */
    List<XmlElement> allPlugins() {
        List<XmlElement> result = new ArrayList<>();
        for (XmlElement c : pluginContainers()) {
            result.addAll(c.children("plugin"));
        }
        return result;
    }

    /**
     * Returns every {@code <dependencies>} container: dependencies and dependencyManagement of the
     * project and of all profiles (not plugin dependencies).
     *
     * @return dependency containers
     */
    List<XmlElement> dependencyContainers() {
        List<XmlElement> result = new ArrayList<>();
        for (XmlElement base : modelBases()) {
            base.child("dependencies").ifPresent(result::add);
            base.path("dependencyManagement", "dependencies").ifPresent(result::add);
        }
        return result;
    }

    /**
     * Returns {@code groupId:artifactId} of a plugin element, applying the default plugin group.
     *
     * @param plugin a plugin element
     * @return the plugin key
     */
    String pluginKey(XmlElement plugin) {
        String g = doc.childText(plugin, "groupId");
        String a = doc.childText(plugin, "artifactId");
        return (g == null || g.isEmpty() ? DEFAULT_PLUGIN_GROUP : g) + ":" + a;
    }

    /**
     * Returns the coordinates of this POM as written, inheriting groupId and version from the
     * parent element.
     *
     * @return coordinates (version may contain expressions)
     */
    Gav declaredGav() {
        String g = text("groupId");
        String v = text("version");
        if (parent().isPresent()) {
            XmlElement p = parent().get();
            if (g == null) {
                g = doc.childText(p, "groupId");
            }
            if (v == null) {
                v = doc.childText(p, "version");
            }
        }
        return new Gav(g, text("artifactId"), v);
    }

    /**
     * Returns the coordinates of the parent element as written.
     *
     * @return parent coordinates (fields may be null when inferred)
     */
    Optional<Gav> parentGav() {
        return parent().map(p ->
                new Gav(
                        doc.childText(p, "groupId"),
                        doc.childText(p, "artifactId"),
                        doc.childText(p, "version")));
    }

    /**
     * Returns the relative path of the parent POM file, applying Maven's default ({@code ..}).
     *
     * @return relative path to the parent's POM file, or empty for an explicit empty relativePath
     */
    Optional<String> parentPomPath() {
        if (parent().isEmpty()) {
            return Optional.empty();
        }
        String rel = doc.childText(parent().get(), "relativePath");
        if (rel != null && rel.isEmpty()) {
            return Optional.empty();
        }
        String r = rel == null ? ".." : rel;
        String joined = PathNames.join(dir(), r);
        return Optional.of(joined.endsWith(".xml") ? joined : PathNames.join(joined, "pom.xml"));
    }
}

/**
 * The reactor: all POMs of the project with resolved coordinates, parents and properties.
 *
 * @param poms POMs by relative path, root first
 * @param gavs resolved coordinates by POM path (expressions in versions are resolved where
 *     possible)
 * @param parents reactor parent path by POM path (absent for external parents)
 */
record Reactor(Map<String, Pom> poms, Map<String, Gav> gavs, Map<String, String> parents) {

    /**
     * Builds the reactor from the state. POMs that fail to parse are reported by the caller
     * beforehand.
     *
     * @param state project state
     * @return the reactor
     */
    static Reactor of(ProjectState state) {
        Map<String, Pom> poms = new LinkedHashMap<>();
        for (String p : state.pomPaths()) {
            poms.put(p, Pom.of(state, p));
        }
        Map<String, String> parents = new LinkedHashMap<>();
        for (Pom pom : poms.values()) {
            pom.parentPomPath()
                    .filter(poms::containsKey)
                    .filter(pp -> parentMatches(pom, poms.get(pp)))
                    .ifPresent(pp -> parents.put(pom.path(), pp));
        }
        Map<String, Gav> gavs = new LinkedHashMap<>();
        for (Pom pom : poms.values()) {
            gavs.put(pom.path(), resolveGav(pom, poms, parents));
        }
        return new Reactor(
                Collections.unmodifiableMap(poms),
                Collections.unmodifiableMap(gavs),
                Collections.unmodifiableMap(parents));
    }

    private static boolean parentMatches(Pom child, Pom parent) {
        Optional<Gav> declared = child.parentGav();
        if (declared.isEmpty()) {
            return false;
        }
        Gav d = declared.get();
        Gav p = parent.declaredGav();
        return (d.artifactId() == null || d.artifactId().equals(p.artifactId()))
                && (d.groupId() == null || d.groupId().equals(p.groupId()));
    }

    private static Gav resolveGav(Pom pom, Map<String, Pom> poms, Map<String, String> parents) {
        Gav own = pom.declaredGav();
        String g = own.groupId();
        String v = own.version();
        String parentPath = parents.get(pom.path());
        while ((g == null || v == null) && parentPath != null) {
            Gav pg = poms.get(parentPath).declaredGav();
            g = g == null ? pg.groupId() : g;
            v = v == null ? pg.version() : v;
            parentPath = parents.get(parentPath);
        }
        return new Gav(
                g,
                own.artifactId(),
                v == null ? null : resolveProperties(pom.path(), v, poms, parents));
    }

    /**
     * Resolves {@code ${name}} references using the properties of a POM and its reactor ancestors.
     * Unknown references are kept verbatim.
     *
     * @param pomPath the POM whose context is used
     * @param value a value with expressions
     * @param poms all POMs
     * @param parents parent links
     * @return the resolved value
     */
    static String resolveProperties(
            String pomPath, String value, Map<String, Pom> poms, Map<String, String> parents) {
        String result = value;
        for (int i = 0; i < 10 && result.contains("${"); i++) {
            Matcher m = Expressions.REFERENCE.matcher(result);
            StringBuilder sb = new StringBuilder();
            boolean changed = false;
            while (m.find()) {
                String replacement = lookup(pomPath, m.group(1), poms, parents);
                if (replacement != null) {
                    changed = true;
                    m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
                } else {
                    m.appendReplacement(sb, Matcher.quoteReplacement(m.group()));
                }
            }
            m.appendTail(sb);
            result = sb.toString();
            if (!changed) {
                break;
            }
        }
        return result;
    }

    private static String lookup(
            String pomPath, String name, Map<String, Pom> poms, Map<String, String> parents) {
        String current = pomPath;
        while (current != null) {
            Pom pom = poms.get(current);
            if (Objects.equals(name, "project.version")
                    || Objects.equals(name, "pom.version")
                    || Objects.equals(name, "version")) {
                String v = pom.text("version");
                if (v == null && pom.parent().isPresent()) {
                    v = pom.doc().childText(pom.parent().get(), "version");
                }
                if (v != null) {
                    return v;
                }
            }
            if (Objects.equals(name, "project.groupId")
                    || Objects.equals(name, "project.parent.version")) {
                Gav g = pom.declaredGav();
                return Objects.equals(name, "project.groupId")
                        ? g.groupId()
                        : pom.parentGav().map(Gav::version).orElse(null);
            }
            String prop = pom.properties().get(name);
            if (prop != null) {
                return prop;
            }
            current = parents.get(current);
        }
        return null;
    }

    /**
     * Returns the value a property has for a POM, following reactor parents (raw, not
     * interpolated).
     *
     * @param pomPath starting POM
     * @param name property name
     * @return the value, if defined in the reactor chain
     */
    Optional<String> property(String pomPath, String name) {
        String current = pomPath;
        while (current != null) {
            String v = poms.get(current).properties().get(name);
            if (v != null) {
                return Optional.of(v);
            }
            current = parents.get(current);
        }
        return Optional.empty();
    }

    /**
     * Returns the path of the POM in the reactor chain of {@code pomPath} that defines a property.
     *
     * @param pomPath starting POM
     * @param name property name
     * @return path of the defining POM
     */
    Optional<String> propertyOwner(String pomPath, String name) {
        String current = pomPath;
        while (current != null) {
            if (poms.get(current).properties().containsKey(name)) {
                return Optional.of(current);
            }
            current = parents.get(current);
        }
        return Optional.empty();
    }

    /** Returns the root POM path (the first POM). */
    String rootPath() {
        return poms.keySet().iterator().next();
    }

    /**
     * Finds the reactor POM with the given groupId and artifactId.
     *
     * @param groupId group id
     * @param artifactId artifact id
     * @return POM path, if part of the reactor
     */
    Optional<String> find(String groupId, String artifactId) {
        return gavs.entrySet().stream()
                .filter(e ->
                        Objects.equals(e.getValue().groupId(), groupId)
                                && Objects.equals(e.getValue().artifactId(), artifactId))
                .map(Map.Entry::getKey)
                .findFirst();
    }

    /**
     * Returns the reactor ancestors of a POM (nearest first), not including the POM itself.
     *
     * @param pomPath starting POM
     * @return ancestor paths
     */
    List<String> ancestors(String pomPath) {
        List<String> result = new ArrayList<>();
        String current = parents.get(pomPath);
        while (current != null && !result.contains(current)) {
            result.add(current);
            current = parents.get(current);
        }
        return result;
    }

    /**
     * Returns true if some reactor POM references the given text anywhere (e.g. a property
     * expression).
     *
     * @param needle text to search for
     * @param exceptPath a POM to skip, or null
     * @return whether any other POM text contains the needle
     */
    boolean anyPomContains(String needle, String exceptPath) {
        return poms.values().stream()
                .filter(p -> !p.path().equals(exceptPath))
                .anyMatch(p -> p.doc().text().contains(needle));
    }
}

/** Expression patterns shared by rules. */
final class Expressions {
    /** Matches {@code ${name}} and captures the name. */
    static final Pattern REFERENCE = Pattern.compile("\\$\\{([^}]+)}");

    private Expressions() {}

    /**
     * Returns the property name if the whole value is a single reference like {@code ${name}}.
     *
     * @param value a raw value
     * @return the property name
     */
    static Optional<String> singleReference(String value) {
        if (value == null) {
            return Optional.empty();
        }
        Matcher m = REFERENCE.matcher(value.trim());
        return m.matches() ? Optional.of(m.group(1)) : Optional.empty();
    }
}

/**
 * Maven's version ordering (a faithful port of the algorithm of {@code
 * org.apache.maven.artifact.versioning .ComparableVersion}): numbers compare numerically,
 * qualifiers {@code alpha < beta < milestone < rc < snapshot < release < sp}, unknown qualifiers
 * sort after known ones alphabetically.
 */
final class MavenVersion implements Comparable<MavenVersion> {
    private static final List<String> QUALIFIERS =
            List.of("alpha", "beta", "milestone", "rc", "snapshot", "", "sp");
    private final String original;
    private final List<Object> items;

    private MavenVersion(String original, List<Object> items) {
        this.original = original;
        this.items = items;
    }

    /**
     * Parses a version string.
     *
     * @param version any version text
     * @return comparable version
     */
    static MavenVersion parse(String version) {
        return new MavenVersion(version, parseItems(version.toLowerCase(Locale.ROOT)));
    }

    /**
     * Compares two version strings.
     *
     * @param a first version
     * @param b second version
     * @return negative, zero or positive
     */
    static int compare(String a, String b) {
        return parse(a).compareTo(parse(b));
    }

    /** Returns true for alpha/beta/milestone/rc/snapshot versions. */
    boolean isPreRelease() {
        String lower = original.toLowerCase(Locale.ROOT);
        return lower.matches(
                ".*(alpha|beta|milestone|-m\\d|\\.m\\d|-rc|\\.rc|snapshot|-cr\\d|preview|-ea).*");
    }

    /** Returns the original text. */
    @Override
    public String toString() {
        return original;
    }

    @Override
    public int compareTo(MavenVersion other) {
        return compareLists(items, other.items);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof MavenVersion v && compareTo(v) == 0;
    }

    @Override
    public int hashCode() {
        return normalized(items).hashCode();
    }

    private static String normalized(List<Object> list) {
        StringBuilder sb = new StringBuilder();
        for (Object o : list) {
            sb.append(o instanceof List<?> l ? "[" + normalized(castList(l)) + "]" : o.toString())
                    .append(',');
        }
        return sb.toString();
    }

    // Safe: item lists are only ever built by parseItems as List<Object>.
    @SuppressWarnings("unchecked")
    private static List<Object> castList(List<?> l) {
        return (List<Object>) l;
    }

    private static List<Object> parseItems(String version) {
        return new ItemParser(version).parse();
    }

    /**
     * Splits a version into items the way ComparableVersion does: {@code .} separates items, {@code
     * -} and every switch between digits and letters open a sub-list.
     */
    private static final class ItemParser {
        private final String version;
        private final List<Object> root = new ArrayList<>();
        private final Deque<List<Object>> stack = new ArrayDeque<>();
        private List<Object> list = root;
        private boolean isDigit;
        private int start;

        ItemParser(String version) {
            this.version = version;
            stack.push(root);
        }

        List<Object> parse() {
            for (int i = 0; i < version.length(); i++) {
                char c = version.charAt(i);
                if (c == '.') {
                    closeItem(i);
                } else if (c == '-') {
                    closeItem(i);
                    openSubList();
                } else {
                    switchKind(i, Character.isDigit(c));
                }
            }
            if (version.length() > start) {
                list.add(item(isDigit, version.substring(start)));
            }
            stack.forEach(MavenVersion::normalize);
            return root;
        }

        private void closeItem(int i) {
            list.add(i == start ? BigInteger.ZERO : item(isDigit, version.substring(start, i)));
            start = i + 1;
        }

        private void switchKind(int i, boolean digit) {
            if (digit != isDigit && i > start) {
                String text = version.substring(start, i);
                list.add(digit ? qualifierFollowedByDigit(text) : item(/* digit= */ true, text));
                start = i;
                openSubList();
            }
            isDigit = digit;
        }

        private void openSubList() {
            List<Object> sub = new ArrayList<>();
            list.add(sub);
            list = sub;
            stack.push(sub);
        }
    }

    private static Object item(boolean digit, String text) {
        return digit ? new BigInteger(text) : canonicalQualifier(text);
    }

    private static String qualifierFollowedByDigit(String q) {
        return switch (q) {
            case "a" -> "alpha";
            case "b" -> "beta";
            case "m" -> "milestone";
            default -> canonicalQualifier(q);
        };
    }

    private static String canonicalQualifier(String q) {
        return switch (q) {
            case "cr" -> "rc";
            case "ga", "final", "release" -> "";
            default -> q;
        };
    }

    private static void normalize(List<Object> list) {
        for (int i = list.size() - 1; i >= 0; i--) {
            Object o = list.get(i);
            if (isNull(o)) {
                list.remove(i);
            } else if (!(o instanceof List)) {
                break;
            }
        }
    }

    private static boolean isNull(Object o) {
        if (o instanceof BigInteger b) {
            return b.signum() == 0;
        }
        if (o instanceof String s) {
            return s.isEmpty();
        }
        return o instanceof List<?> l && l.isEmpty();
    }

    private static int compareLists(List<Object> a, List<Object> b) {
        int n = Math.max(a.size(), b.size());
        for (int i = 0; i < n; i++) {
            Object x = i < a.size() ? a.get(i) : null;
            Object y = i < b.size() ? b.get(i) : null;
            int r = compareItems(x, y);
            if (r != 0) {
                return r;
            }
        }
        return 0;
    }

    /**
     * Compares two items (BigInteger, String qualifier or List); null means "missing" and compares
     * like the release qualifier, a zero number or an empty list.
     */
    private static int compareItems(Object x, Object y) {
        if (x == null) {
            return y == null ? 0 : -compareItems(y, null);
        }
        if (x instanceof BigInteger bx) {
            return compareNumber(bx, y);
        }
        if (x instanceof String sx) {
            return compareQualifier(sx, y);
        }
        return compareList(castList((List<?>) x), y);
    }

    private static int compareNumber(BigInteger x, Object y) {
        if (y == null) {
            return x.signum() == 0 ? 0 : 1;
        }
        return y instanceof BigInteger by ? x.compareTo(by) : 1;
    }

    private static int compareQualifier(String x, Object y) {
        if (y == null) {
            return compareQualifiers(x, "");
        }
        return y instanceof String sy ? compareQualifiers(x, sy) : -1;
    }

    private static int compareList(List<Object> x, Object y) {
        if (y == null) {
            return x.stream()
                    .mapToInt(item -> compareItems(item, null))
                    .filter(r -> r != 0)
                    .findFirst()
                    .orElse(0);
        }
        if (y instanceof List<?> ly) {
            return compareLists(x, castList(ly));
        }
        return y instanceof BigInteger ? -1 : 1;
    }

    private static int compareQualifiers(String a, String b) {
        return qualifierKey(a).compareTo(qualifierKey(b));
    }

    private static String qualifierKey(String q) {
        int idx = QUALIFIERS.indexOf(q);
        return idx >= 0 ? String.valueOf(idx) : QUALIFIERS.size() + "-" + q;
    }
}

// =====================================================================================================================
// SECTION: Rule API
// A rule is one self-contained migration step: id, description, rationale, source, detect and
// apply. Migration rules
// look only at file contents (and facts in the RuleContext); fix rules react to problems found by
// trial builds.
// To add a rule: implement MigrationRule or FixRule in the RULES section and add it to
// RuleRegistry. The engine is
// never touched.
// =====================================================================================================================

/** What kind of change a rule makes; used for grouping in the summary and REPORT.md. */
enum RuleKind {
    /** A change Maven 4 requires; without it the build fails or warns. */
    REQUIRED,
    /** An optional Maven 4 feature or modernization. */
    MODERNIZATION,
    /** Removal of something that Maven 4 makes unnecessary. */
    REMOVAL,
    /** A plugin or extension upgrade needed for Maven 4. */
    PLUGIN_UPGRADE,
    /** A fix to a file outside the always-in-scope set, preventing a named Maven 4 error. */
    SCOPED_FIX,
    /** Reports a suggestion only and never changes a file. */
    ADVICE
}

/**
 * Static description of a rule.
 *
 * @param id stable identifier, used in logs, JSON and REPORT.md
 * @param title one-line description of what the rule does
 * @param rationale why the change is needed or safe
 * @param source URL or reference of the authoritative source
 * @param kind category of the change
 */
record RuleInfo(String id, String title, String rationale, String source, RuleKind kind) {}

/** How a finding is reported. */
enum FindingType {
    /** A change to a file. */
    CHANGE,
    /** A problem the rule detected but cannot fix; reported as an unresolved issue. */
    ISSUE,
    /** An optional improvement unrelated to Maven 4; reported as a suggestion only. */
    SUGGESTION
}

/** A change to one file, computed against the file content at detection time. */
sealed interface FileChange permits FileChange.EditText, FileChange.PutFile, FileChange.Delete {
    /**
     * Text edits; offsets refer to the text the rule saw.
     *
     * @param edits non-overlapping edits
     */
    record EditText(List<TextEdit> edits) implements FileChange {}

    /**
     * Creates or replaces a whole file.
     *
     * @param file the new file
     */
    record PutFile(ProjectFile file) implements FileChange {}

    /** Deletes the file. */
    record Delete() implements FileChange {}
}

/**
 * One result of a rule's detection.
 *
 * @param path affected project-relative path
 * @param message what is changed or what is wrong, for the change log
 * @param type change, issue or suggestion
 * @param change the change to apply (null for issues and suggestions)
 */
record Finding(String path, String message, FindingType type, FileChange change) {

    /**
     * Creates a text-edit change.
     *
     * @param path file
     * @param message log message
     * @param editor editor holding the edits for this file
     * @return the finding
     */
    static Finding edit(String path, String message, XmlEditor editor) {
        return new Finding(
                path, message, FindingType.CHANGE, new FileChange.EditText(editor.edits()));
    }

    /**
     * Creates a whole-text replacement for a non-XML file.
     *
     * @param path file
     * @param message log message
     * @param oldText text the rule saw
     * @param newText new text
     * @return the finding
     */
    static Finding replaceText(String path, String message, String oldText, String newText) {
        return new Finding(
                path,
                message,
                FindingType.CHANGE,
                new FileChange.EditText(List.of(new TextEdit(0, oldText.length(), newText))));
    }

    /**
     * Creates an issue (detected but not fixable).
     *
     * @param path file
     * @param message description
     * @return the finding
     */
    static Finding issue(String path, String message) {
        return new Finding(path, message, FindingType.ISSUE, null);
    }

    /**
     * Creates an optional suggestion.
     *
     * @param path file
     * @param message description
     * @return the finding
     */
    static Finding suggestion(String path, String message) {
        return new Finding(path, message, FindingType.SUGGESTION, null);
    }
}

/**
 * Read access to facts that rules need beyond file contents. Implementations must not write
 * anything.
 */
interface RuleContext {
    /** Returns the read-only view of the project directory. */
    ProjectView view();

    /**
     * Returns the minimum build JDK for a state (section 3): the maximum of Java 17 and the Java
     * requirement of every plugin version the state uses, as far as known.
     *
     * @param state project state
     * @return JDK feature version
     */
    int minimumBuildJdk(ProjectState state);

    /**
     * Returns the effective POMs from the latest Maven 4 trial build of a state equal to {@code
     * state}, if any.
     *
     * @return effective model, or empty when no trial build produced one
     */
    Optional<EffectiveModel> effectiveModel();

    /**
     * Returns plugins whose effective version stayed below the known Maven 4 minimum in a trial
     * build although the reactor manages a newer version (an external parent binds the old version
     * directly in build/plugins). The set only grows during a run, so rules that use it stay stable
     * across rounds.
     *
     * @return plugin keys
     */
    Set<String> pluginsIgnoringManagement();

    /** Returns the wrapper scripts to install, if they could be obtained. */
    Optional<WrapperScripts> wrapperScripts();

    /**
     * Returns the raw text of a POM from the local repository (for parents outside the project).
     *
     * @param gav coordinates
     * @return the POM text, if present in the local repository
     */
    Optional<String> repositoryPom(Gav gav);

    /**
     * Returns the released versions of a plugin from the repositories the project resolves from.
     *
     * @param ga {@code groupId:artifactId}
     * @return versions in Maven order (empty if unknown)
     */
    List<String> availableVersions(String ga);

    /**
     * Returns the reactor for a state (cached by the implementation).
     *
     * @param state project state
     * @return the reactor
     */
    Reactor reactor(ProjectState state);
}

/**
 * A migration rule: detects constructs in the file contents and computes the changes for them.
 * Rules must be idempotent: once their changes are applied, {@link #detect} returns no CHANGE
 * findings.
 */
interface MigrationRule {
    /** Returns the static description. */
    RuleInfo info();

    /**
     * Detects what this rule would change. Must be a pure function of its arguments.
     *
     * @param state current state
     * @param ctx facts and read-only views
     * @return findings (may be empty)
     */
    List<Finding> detect(ProjectState state, RuleContext ctx);

    /**
     * Applies findings returned by {@link #detect} for the same state. The default handles all
     * {@link FileChange} kinds; rules rarely override it.
     *
     * @param state the state passed to detect
     * @param findings the findings to apply
     * @return the new state
     */
    default ProjectState apply(ProjectState state, List<Finding> findings) {
        return FindingApplier.apply(state, findings).state();
    }
}

/**
 * A problem found by a trial build or a post-build check.
 *
 * @param kind problem category
 * @param key stable identity used to compare builds (no versions, paths or timings)
 * @param module artifactId of the affected project, or {@code "*"}
 * @param pluginGa {@code groupId:artifactId} of the plugin involved, or null
 * @param message the main message line
 * @param details further lines (stack trace heads, model problem lines)
 */
record Problem(
        ProblemKind kind,
        String key,
        String module,
        String pluginGa,
        String message,
        List<String> details) {

    /** Returns a one-line description for reports. */
    String describe() {
        return kind.label()
                + (Objects.equals(module, "*") ? "" : " in " + module)
                + (pluginGa == null ? "" : " [" + pluginGa + "]")
                + ": "
                + message;
    }
}

/** Problem categories (section 6: build failure, test failure, Maven/plugin warning). */
enum ProblemKind {
    /** The project model cannot be built (POM errors). */
    MODEL_ERROR("POM model error"),
    /** A mojo failed. */
    MOJO_FAILURE("plugin execution failed"),
    /** Tests failed. */
    TEST_FAILURE("test failure"),
    /** The build failed without a more specific cause. */
    BUILD_FAILURE("build failure"),
    /** A {@code [WARNING]} line from Maven or a plugin. */
    WARNING("warning"),
    /**
     * An {@code [ERROR]} line outside a build-failure report (e.g. an extension reporting an
     * internal error).
     */
    ERROR_LINE("error message"),
    /** Compiled classes have a different bytecode level than in the baseline. */
    BYTECODE_CHANGE("bytecode level changed"),
    /** The build exceeded the timeout. */
    TIMEOUT("build timeout"),
    /** No trial build could run at all. */
    NOT_VERIFIED("not verified by a trial build");

    private final String label;

    ProblemKind(String label) {
        this.label = label;
    }

    /** Returns a human-readable label. */
    String label() {
        return label;
    }
}

/**
 * One way to fix a problem.
 *
 * @param description what is tried, for the change log
 * @param scopeKey identity of what the candidate touches (e.g. a plugin key); candidates with
 *     different keys are independent and may be tried in the same trial build
 * @param needsNetwork whether the next trial build must be online (e.g. a new plugin version)
 * @param plan computes the changes against the current state
 */
record FixCandidate(
        String description,
        String scopeKey,
        boolean needsNetwork,
        Function<ProjectState, List<Finding>> plan) {}

/** A fix rule: proposes candidates for a problem found by a trial build. */
interface FixRule {
    /** Returns the static description. */
    RuleInfo info();

    /**
     * Returns fix candidates for a problem, in the order they should be tried (lowest suitable
     * version first).
     *
     * @param problem the problem
     * @param state current state
     * @param ctx facts and read-only views
     * @return candidates; empty if this rule does not handle the problem
     */
    List<FixCandidate> candidates(Problem problem, ProjectState state, RuleContext ctx);
}

/**
 * Result of applying findings.
 *
 * @param state new state
 * @param applied findings that were applied
 * @param deferred findings not applied because they overlapped an earlier one (re-detected in the
 *     next pass)
 */
record ApplyResult(ProjectState state, List<Finding> applied, List<Finding> deferred) {}

/** Applies findings to a state. Overlapping edits of one file are deferred, never merged. */
final class FindingApplier {
    private FindingApplier() {}

    /**
     * Applies all CHANGE findings; issues and suggestions are ignored.
     *
     * @param state state the findings were computed against
     * @param findings findings
     * @return the result
     */
    static ApplyResult apply(ProjectState state, List<Finding> findings) {
        ProjectState current = state;
        List<Finding> applied = new ArrayList<>();
        List<Finding> deferred = new ArrayList<>();
        Map<String, List<TextEdit>> editsByPath = new LinkedHashMap<>();
        Map<String, List<Finding>> findingsByPath = new LinkedHashMap<>();
        Set<String> touchedWhole = new HashSet<>();
        for (Finding f : findings) {
            if (f.type() != FindingType.CHANGE) {
                continue;
            }
            if (f.change() instanceof FileChange.EditText et) {
                if (touchedWhole.contains(f.path())) {
                    deferred.add(f);
                    continue;
                }
                List<TextEdit> existing =
                        editsByPath.computeIfAbsent(f.path(), k -> new ArrayList<>());
                if (overlaps(existing, et.edits())) {
                    deferred.add(f);
                } else {
                    existing.addAll(et.edits());
                    findingsByPath.computeIfAbsent(f.path(), k -> new ArrayList<>()).add(f);
                }
            } else if (editsByPath.containsKey(f.path()) || !touchedWhole.add(f.path())) {
                deferred.add(f);
            } else if (f.change() instanceof FileChange.PutFile pf) {
                current = current.withFile(pf.file());
                applied.add(f);
            } else {
                current = current.without(f.path());
                applied.add(f);
            }
        }
        for (Map.Entry<String, List<TextEdit>> e : editsByPath.entrySet()) {
            String text =
                    current.text(e.getKey())
                            .orElseThrow(
                                    () -> new IllegalStateException("no text for " + e.getKey()));
            current = current.withText(e.getKey(), TextEdit.applyAll(text, e.getValue()));
            applied.addAll(findingsByPath.getOrDefault(e.getKey(), List.of()));
        }
        return new ApplyResult(current, applied, deferred);
    }

    private static boolean overlaps(List<TextEdit> existing, List<TextEdit> added) {
        for (TextEdit a : added) {
            for (TextEdit b : existing) {
                boolean bothInserts = a.start() == a.end() && b.start() == b.end();
                if (!bothInserts && a.start() < b.end() && b.start() < a.end()) {
                    return true;
                }
                if (a.start() == a.end() && b.start() < a.start() && a.start() < b.end()) {
                    return true;
                }
                if (b.start() == b.end() && a.start() < b.start() && b.start() < a.end()) {
                    return true;
                }
            }
        }
        return false;
    }
}

/**
 * One entry of the change log.
 *
 * @param ruleId the rule that made the change
 * @param kind the rule's kind
 * @param path affected file
 * @param message what changed
 * @param rationale why
 * @param source authoritative source
 * @param buildId id of the trial build that judged the change (null for content-based changes)
 */
record ChangeRecord(
        String ruleId,
        RuleKind kind,
        String path,
        String message,
        String rationale,
        String source,
        String buildId) {}

/**
 * Result of running all migration rules.
 *
 * @param state the migrated state
 * @param changes change log entries
 * @param issues issue findings with their rules
 * @param suggestions optional suggestions with their rules
 */
record MigrationResult(
        ProjectState state,
        List<ChangeRecord> changes,
        List<RuleNote> issues,
        List<RuleNote> suggestions) {}

/**
 * A non-change finding with its rule.
 *
 * @param rule rule description
 * @param finding the finding
 */
record RuleNote(RuleInfo rule, Finding finding) {}

/**
 * Runs migration rules to a fixpoint (phase "apply" of section 1). The registry order is the
 * application order; passes repeat until no rule finds anything, which also makes the result
 * idempotent.
 */
final class MigrationEngine {
    private static final int MAX_PASSES = 20;

    private MigrationEngine() {}

    /**
     * Applies all rules repeatedly until nothing changes.
     *
     * @param initial starting state
     * @param rules rules in registry order
     * @param ctx rule context
     * @param buildId trial build whose facts the context reflects, or null
     * @return the result
     */
    static MigrationResult run(
            ProjectState initial, List<MigrationRule> rules, RuleContext ctx, String buildId) {
        Pass pass = new Pass(initial, ctx, buildId);
        for (int i = 0; i < MAX_PASSES; i++) {
            if (!pass.runAll(rules)) {
                return pass.result();
            }
        }
        throw new IllegalStateException(
                "migration rules did not reach a fixpoint after " + MAX_PASSES + " passes");
    }

    /** Accumulates state, change log and notes over the passes of one engine run. */
    private static final class Pass {
        private final RuleContext ctx;
        private final String buildId;
        private final List<ChangeRecord> changes = new ArrayList<>();
        private final Map<String, RuleNote> issues = new LinkedHashMap<>();
        private final Map<String, RuleNote> suggestions = new LinkedHashMap<>();
        private ProjectState state;

        Pass(ProjectState initial, RuleContext ctx, String buildId) {
            this.state = initial;
            this.ctx = ctx;
            this.buildId = buildId;
        }

        /** Runs every rule once; returns true if any rule changed the state. */
        boolean runAll(List<MigrationRule> rules) {
            boolean changed = false;
            for (MigrationRule rule : rules) {
                changed |= runRule(rule);
            }
            return changed;
        }

        private boolean runRule(MigrationRule rule) {
            List<Finding> findings = rule.detect(state, ctx);
            findings.forEach(f -> note(rule.info(), f));
            List<Finding> toApply =
                    findings.stream().filter(f -> f.type() == FindingType.CHANGE).toList();
            if (toApply.isEmpty()) {
                return false;
            }
            ApplyResult r = FindingApplier.apply(state, toApply);
            boolean changed = !r.state().fingerprint().equals(state.fingerprint());
            if (changed) {
                RuleInfo info = rule.info();
                r.applied()
                        .forEach(f ->
                                changes.add(
                                        new ChangeRecord(
                                                info.id(),
                                                info.kind(),
                                                f.path(),
                                                f.message(),
                                                info.rationale(),
                                                info.source(),
                                                buildId)));
            }
            state = r.state();
            return changed;
        }

        private void note(RuleInfo info, Finding f) {
            String key = info.id() + "|" + f.path() + "|" + f.message();
            if (f.type() == FindingType.ISSUE) {
                issues.putIfAbsent(key, new RuleNote(info, f));
            } else if (f.type() == FindingType.SUGGESTION) {
                suggestions.putIfAbsent(key, new RuleNote(info, f));
            }
        }

        MigrationResult result() {
            return new MigrationResult(
                    state,
                    List.copyOf(changes),
                    List.copyOf(issues.values()),
                    List.copyOf(suggestions.values()));
        }
    }
}

// =====================================================================================================================
// SECTION: Rule helpers shared by several rules (POM iteration, plugin version locations, element
// ordering)
// =====================================================================================================================

/**
 * Callback for {@link PomRules#eachPom}: edits one POM and returns log messages for the edits it
 * made.
 */
@FunctionalInterface
interface PomEditStep {
    /**
     * Edits a POM.
     *
     * @param pom the POM (original text of this pass)
     * @param editor editor collecting edits for this POM
     * @param reactor the reactor of the current state
     * @return one message per logical change (empty when nothing was changed)
     */
    List<String> edit(Pom pom, XmlEditor editor, Reactor reactor);
}

/** Iteration and editing helpers for POM rules. */
final class PomRules {
    /**
     * Canonical order of {@code <project>} children (POM reference), used when inserting elements.
     */
    static final List<String> PROJECT_ORDER =
            List.of(
                    "modelVersion",
                    "parent",
                    "groupId",
                    "artifactId",
                    "version",
                    "packaging",
                    "name",
                    "description",
                    "url",
                    "inceptionYear",
                    "organization",
                    "licenses",
                    "developers",
                    "contributors",
                    "mailingLists",
                    "prerequisites",
                    "modules",
                    "subprojects",
                    "scm",
                    "issueManagement",
                    "ciManagement",
                    "distributionManagement",
                    "properties",
                    "dependencyManagement",
                    "dependencies",
                    "repositories",
                    "pluginRepositories",
                    "build",
                    "reporting",
                    "profiles");

    /** Canonical order of {@code <build>} children. */
    static final List<String> BUILD_ORDER =
            List.of(
                    "defaultGoal",
                    "directory",
                    "finalName",
                    "sourceDirectory",
                    "scriptSourceDirectory",
                    "testSourceDirectory",
                    "outputDirectory",
                    "testOutputDirectory",
                    "sources",
                    "extensions",
                    "resources",
                    "testResources",
                    "filters",
                    "pluginManagement",
                    "plugins");

    /** Canonical order of {@code <plugin>} and {@code <dependency>} children. */
    static final List<String> PLUGIN_ORDER =
            List.of(
                    "groupId",
                    "artifactId",
                    "version",
                    "type",
                    "classifier",
                    "scope",
                    "systemPath",
                    "extensions",
                    "executions",
                    "dependencies",
                    "exclusions",
                    "optional",
                    "goals",
                    "inherited",
                    "configuration");

    private PomRules() {}

    /**
     * Runs an edit step on every reactor POM and turns the edits into findings (one per POM and
     * message).
     *
     * @param state current state
     * @param ctx rule context
     * @param step the edit step
     * @return findings
     */
    static List<Finding> eachPom(ProjectState state, RuleContext ctx, PomEditStep step) {
        Reactor reactor = ctx.reactor(state);
        List<Finding> findings = new ArrayList<>();
        for (Pom pom : reactor.poms().values()) {
            XmlEditor editor = new XmlEditor(pom.doc());
            List<String> messages = step.edit(pom, editor, reactor);
            if (editor.hasEdits()) {
                findings.add(Finding.edit(pom.path(), String.join("; ", messages), editor));
            }
        }
        return findings;
    }

    /**
     * Returns the child with the given name, or null.
     *
     * @param parent parent element
     * @param name child name
     * @return the child or null
     */
    static XmlElement childOrNull(XmlElement parent, String name) {
        return parent.child(name).orElse(null);
    }
}

/**
 * Where the version of a plugin (or dependency) is written: either the {@code <version>} element
 * itself or the property it references.
 *
 * @param pomPath POM containing the element to edit
 * @param element the element whose text holds the version
 * @param rawValue the value as written there
 * @param viaProperty name of the property if the version is a single property reference, else null
 */
record VersionLocation(String pomPath, XmlElement element, String rawValue, String viaProperty) {

    /**
     * Finds where the version of a declaration is written. Follows a single {@code ${prop}}
     * reference to the reactor POM that defines the property.
     *
     * @param reactor reactor
     * @param pom POM containing the declaration
     * @param declaration a plugin or dependency element
     * @return the location, or empty if the declaration has no version or the property is defined
     *     outside the reactor
     */
    static Optional<VersionLocation> of(Reactor reactor, Pom pom, XmlElement declaration) {
        Optional<XmlElement> version = declaration.child("version");
        if (version.isEmpty()) {
            return Optional.empty();
        }
        String raw = pom.doc().textOf(version.get());
        Optional<String> prop = Expressions.singleReference(raw);
        if (prop.isEmpty()) {
            return Optional.of(new VersionLocation(pom.path(), version.get(), raw, null));
        }
        Optional<String> owner = reactor.propertyOwner(pom.path(), prop.get());
        if (owner.isEmpty()) {
            for (Pom other : reactor.poms().values()) {
                if (other.properties().containsKey(prop.get())) {
                    owner = Optional.of(other.path());
                    break;
                }
            }
        }
        if (owner.isEmpty()) {
            return Optional.empty();
        }
        Pom ownerPom = reactor.poms().get(owner.get());
        XmlElement propElement = ownerPom.root().path("properties", prop.get()).orElseThrow();
        return Optional.of(
                new VersionLocation(
                        owner.get(), propElement, ownerPom.doc().textOf(propElement), prop.get()));
    }

    /**
     * Returns the distinct, literal version locations of every declaration of a plugin in the
     * reactor (plugins and pluginManagement, project and profiles). Versions that remain
     * expressions after following one property are skipped.
     *
     * @param reactor reactor
     * @param ga plugin key
     * @return locations, each once
     */
    static List<VersionLocation> declarations(Reactor reactor, String ga) {
        Map<String, VersionLocation> result = new LinkedHashMap<>();
        for (Pom pom : reactor.poms().values()) {
            for (XmlElement plugin : pom.allPlugins()) {
                if (pom.pluginKey(plugin).equals(ga)) {
                    of(reactor, pom, plugin)
                            .filter(l -> !l.value().contains("${"))
                            .ifPresent(l ->
                                    result.putIfAbsent(l.pomPath() + "@" + l.element().start(), l));
                }
            }
        }
        return List.copyOf(result.values());
    }

    /** Returns the version value with surrounding whitespace removed. */
    String value() {
        return rawValue.trim();
    }
}

/**
 * Collects edits to several POMs of a reactor and turns them into one finding per POM. Each element
 * is edited at most once, so a property shared by several declarations is changed once.
 */
final class MultiPomEdit {
    private final Reactor reactor;
    private final Map<String, XmlEditor> editors = new LinkedHashMap<>();
    private final Map<String, List<String>> messages = new LinkedHashMap<>();
    private final Set<String> edited = new HashSet<>();

    /**
     * Creates an empty edit.
     *
     * @param reactor the reactor whose POMs are edited
     */
    MultiPomEdit(Reactor reactor) {
        this.reactor = reactor;
    }

    /**
     * Sets the text of an element of a reactor POM unless that element was already edited.
     *
     * @param pomPath POM containing the element
     * @param element the element
     * @param value new text
     * @param message log message
     */
    void setText(String pomPath, XmlElement element, String value, String message) {
        if (!edited.add(pomPath + "@" + element.start())) {
            return;
        }
        editors.computeIfAbsent(pomPath, p -> new XmlEditor(reactor.poms().get(p).doc()))
                .setText(element, value);
        messages.computeIfAbsent(pomPath, p -> new ArrayList<>()).add(message);
    }

    /** Returns one finding per edited POM. */
    List<Finding> findings() {
        List<Finding> result = new ArrayList<>();
        editors.forEach((path, ed) ->
                result.add(Finding.edit(path, String.join("; ", messages.get(path)), ed)));
        return result;
    }
}

/** Builds findings that set plugin versions or add pluginManagement overrides. */
final class PluginEdits {
    private PluginEdits() {}

    /**
     * Sets the version of every declaration of a plugin in the reactor whose version resolves below
     * {@code version}, editing the referenced property when the version is a property. Returns
     * findings for each location once.
     *
     * @param state state
     * @param ctx context
     * @param ga plugin key
     * @param version new version
     * @param reason message suffix
     * @param onlyIfLower only raise versions that compare lower than {@code version}
     * @return findings (empty if no declaration with an explicit version exists)
     */
    static List<Finding> setDeclaredVersions(
            ProjectState state,
            RuleContext ctx,
            String ga,
            String version,
            String reason,
            boolean onlyIfLower) {
        Reactor reactor = ctx.reactor(state);
        MultiPomEdit edit = new MultiPomEdit(reactor);
        for (VersionLocation l : VersionLocation.declarations(reactor, ga)) {
            boolean current =
                    l.value().equals(version)
                            || (onlyIfLower && MavenVersion.compare(l.value(), version) >= 0);
            if (!current) {
                String via = l.viaProperty() == null ? "" : " (property " + l.viaProperty() + ")";
                edit.setText(
                        l.pomPath(),
                        l.element(),
                        version,
                        ga + " " + l.value() + " -> " + version + via + ": " + reason);
            }
        }
        return edit.findings();
    }

    /**
     * Returns true if some reactor POM declares the plugin with an explicit version.
     *
     * @param reactor reactor
     * @param ga plugin key
     * @return whether an explicit version exists
     */
    static boolean hasDeclaredVersion(Reactor reactor, String ga) {
        for (Pom pom : reactor.poms().values()) {
            for (XmlElement plugin : pom.allPlugins()) {
                if (pom.pluginKey(plugin).equals(ga) && plugin.child("version").isPresent()) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Applies several single-POM edits one after another (each sees the result of the previous one)
     * and returns one combined finding. Needed when edits would otherwise insert the same container
     * (e.g. a new pluginManagement) several times at the same offset.
     *
     * @param state state
     * @param path POM to edit
     * @param steps edit steps; each returns a finding for the POM it is given, or empty
     * @return a single combined finding, or none
     */
    static List<Finding> sequential(
            ProjectState state, String path, List<Function<Pom, Optional<Finding>>> steps) {
        ProjectState current = state;
        List<String> messages = new ArrayList<>();
        for (Function<Pom, Optional<Finding>> step : steps) {
            Optional<Finding> f = step.apply(Pom.of(current, path));
            if (f.isPresent()) {
                current = FindingApplier.apply(current, List.of(f.get())).state();
                messages.add(f.get().message());
            }
        }
        if (messages.isEmpty()) {
            return List.of();
        }
        return List.of(
                Finding.replaceText(
                        path,
                        String.join("; ", messages),
                        state.text(path).orElseThrow(),
                        current.text(path).orElseThrow()));
    }

    /**
     * Adds (or updates) a pluginManagement entry in a POM so that the given version overrides
     * inherited versions.
     *
     * @param pom the POM to edit (normally the root POM)
     * @param ga plugin key
     * @param version version to pin
     * @param message log message
     * @return the finding, or empty if the POM already manages this exact version
     */
    static Optional<Finding> manageVersion(Pom pom, String ga, String version, String message) {
        XmlEditor ed = new XmlEditor(pom.doc());
        XmlElement root = pom.root();
        Optional<XmlElement> managed =
                root.path("build", "pluginManagement", "plugins")
                        .flatMap(ps ->
                                ps.children("plugin").stream()
                                        .filter(p -> pom.pluginKey(p).equals(ga))
                                        .findFirst());
        String[] parts = ga.split(":", 2);
        if (managed.isPresent()) {
            Optional<XmlElement> v = managed.get().child("version");
            if (v.isPresent()) {
                if (pom.doc().textOf(v.get()).equals(version)) {
                    return Optional.empty();
                }
                ed.setText(v.get(), version);
            } else {
                ed.insertChildOrdered(
                        managed.get(), XmlSnippet.leaf("version", version), PomRules.PLUGIN_ORDER);
            }
            return Optional.of(Finding.edit(pom.path(), message, ed));
        }
        XmlSnippet plugin =
                XmlSnippet.element(
                        "plugin",
                        XmlSnippet.leaf("groupId", parts[0]),
                        XmlSnippet.leaf("artifactId", parts[1]),
                        XmlSnippet.leaf("version", version));
        Optional<XmlElement> build = root.child("build");
        if (build.isEmpty()) {
            ed.insertChildOrdered(
                    root,
                    XmlSnippet.element(
                            "build",
                            XmlSnippet.element(
                                    "pluginManagement", XmlSnippet.element("plugins", plugin))),
                    PomRules.PROJECT_ORDER);
        } else {
            Optional<XmlElement> pm = build.get().child("pluginManagement");
            if (pm.isEmpty()) {
                ed.insertChildOrdered(
                        build.get(),
                        XmlSnippet.element(
                                "pluginManagement", XmlSnippet.element("plugins", plugin)),
                        PomRules.BUILD_ORDER);
            } else {
                Optional<XmlElement> ps = pm.get().child("plugins");
                if (ps.isEmpty()) {
                    ed.insertChild(pm.get(), null, XmlSnippet.element("plugins", plugin));
                } else {
                    ed.insertChild(ps.get(), null, plugin);
                }
            }
        }
        return Optional.of(Finding.edit(pom.path(), message, ed));
    }
}

// =====================================================================================================================
// SECTION: RULES - POM model (required changes, Maven 4 features and removals)
// =====================================================================================================================

/** Upgrades every reactor POM to model 4.1.0: modelVersion, namespace and schema location. */
final class ModelVersionRule implements MigrationRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "model-version-4.1.0",
                    "Upgrade POMs to model version 4.1.0 (modelVersion, xmlns, xsi:schemaLocation)",
                    "Model 4.1.0 is the build-POM model of Maven 4; all other 4.1.0 features build"
                        + " on it. Consumers still get a 4.0.0 consumer POM, so published artifacts"
                        + " stay readable.",
                    Sources.WHATS_NEW
                            + "#model-version-4-1-0; "
                            + Sources.MVNUP_SRC
                            + "ModelUpgradeStrategy.java",
                    RuleKind.MODERNIZATION);

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<Finding> detect(ProjectState state, RuleContext ctx) {
        return PomRules.eachPom(
                state,
                ctx,
                (pom, ed, reactor) -> {
                    List<String> msgs = new ArrayList<>();
                    XmlElement root = pom.root();
                    Optional<XmlElement> mv = root.child("modelVersion");
                    if (mv.isPresent()
                            && !Objects.equals(pom.doc().textOf(mv.get()), Target.MODEL_VERSION)) {
                        ed.setText(mv.get(), Target.MODEL_VERSION);
                        msgs.add("modelVersion -> " + Target.MODEL_VERSION);
                    }
                    String ns = root.attribute("xmlns").map(XmlAttribute::value).orElse(null);
                    if (!Objects.equals(ns, Target.MODEL_NAMESPACE)) {
                        ed.setAttribute(root, "xmlns", Target.MODEL_NAMESPACE);
                        msgs.add("xmlns -> " + Target.MODEL_NAMESPACE);
                    }
                    Optional<XmlAttribute> schema = root.attribute("xsi:schemaLocation");
                    if (schema.isPresent() && !schema.get().value().contains("maven-4.1.0.xsd")) {
                        ed.setAttribute(root, "xsi:schemaLocation", Target.MODEL_SCHEMA_LOCATION);
                        msgs.add("xsi:schemaLocation -> maven-4.1.0.xsd");
                    }
                    return msgs;
                });
    }
}

/**
 * Renames {@code <modules>}/{@code <module>} to {@code <subprojects>}/{@code <subproject>} (also in
 * profiles).
 */
final class SubprojectsRule implements MigrationRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "modules-to-subprojects",
                    "Rename <modules>/<module> to <subprojects>/<subproject>",
                    "<modules> is deprecated in model 4.1.0 and will be removed; <subprojects> is"
                        + " the same list under its new name. Lists inside <profile> keep"
                        + " <modules>: rc-7 cannot downgrade a consumer POM with profile"
                        + " <subprojects> to 4.0.0 (verified: 'The consumer POM ... cannot be"
                        + " downgraded to model version 4.0.0'), i.e. the target version does not"
                        + " ship profile-level subprojects for published POMs.",
                    Sources.MIGRATION_GUIDE
                            + "; "
                            + Sources.MVNUP_SRC
                            + "ModelUpgradeStrategy.java; "
                            + Sources.EXPERIMENT,
                    RuleKind.MODERNIZATION);

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<Finding> detect(ProjectState state, RuleContext ctx) {
        return PomRules.eachPom(
                state,
                ctx,
                (pom, ed, reactor) -> {
                    List<String> msgs = new ArrayList<>();
                    if (!pom.isModel41()) {
                        return msgs;
                    }
                    pom.root()
                            .child("modules")
                            .ifPresent(modules -> {
                                ed.rename(modules, "subprojects");
                                modules.children("module").forEach(m -> ed.rename(m, "subproject"));
                                msgs.add("<modules> -> <subprojects>");
                            });
                    return msgs;
                });
    }
}

/** Marks the top-level POM with {@code root="true"}. */
final class RootAttributeRule implements MigrationRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "root-attribute",
                    "Declare the root project with root=\"true\"",
                    "Maven 4 needs to know the root directory (warning 'Unable to find the root"
                        + " directory' otherwise); the root attribute declares it explicitly and"
                        + " defines ${project.rootDirectory}/${session.rootDirectory}.",
                    Sources.WHATS_NEW + "#declaring-the-root-directory; " + Sources.MIGRATION_GUIDE,
                    RuleKind.MODERNIZATION);

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<Finding> detect(ProjectState state, RuleContext ctx) {
        Reactor reactor = ctx.reactor(state);
        Pom root = reactor.poms().get(reactor.rootPath());
        if (!root.isModel41()
                || root.root()
                        .attribute("root")
                        .map(a -> Objects.equals(a.value(), "true"))
                        .orElse(false)) {
            return List.of();
        }
        XmlEditor ed = new XmlEditor(root.doc());
        ed.setAttribute(root.root(), "root", "true");
        return List.of(Finding.edit(root.path(), "added root=\"true\" to <project>", ed));
    }
}

/**
 * Replaces deprecated {@code pre-*}/{@code post-*} phase aliases by {@code before:}/{@code after:}
 * phases.
 */
final class PhaseAliasRule implements MigrationRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "lifecycle-phase-aliases",
                    "Replace pre-*/post-* phases by before:*/after:* phases",
                    "The pre-*/post-* phases are deprecated aliases in Maven 4 and may be removed;"
                        + " before:X/after:X are their exact replacements, so the execution order"
                        + " does not change.",
                    Sources.WHATS_NEW
                            + "#before-and-after-phases; "
                            + Sources.MVNUP_SRC
                            + "ModelUpgradeStrategy.java",
                    RuleKind.REQUIRED);
    private static final Map<String, String> ALIASES =
            Map.of(
                    "pre-clean",
                    "before:clean",
                    "post-clean",
                    "after:clean",
                    "pre-integration-test",
                    "before:integration-test",
                    "post-integration-test",
                    "after:integration-test",
                    "pre-site",
                    "before:site",
                    "post-site",
                    "after:site");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<Finding> detect(ProjectState state, RuleContext ctx) {
        return PomRules.eachPom(
                state,
                ctx,
                (pom, ed, reactor) -> {
                    List<String> msgs = new ArrayList<>();
                    for (XmlElement plugin : pom.allPlugins()) {
                        for (XmlElement exec :
                                plugin.path("executions")
                                        .map(e -> e.children("execution"))
                                        .orElse(List.of())) {
                            exec.child("phase")
                                    .ifPresent(phase -> {
                                        String replacement = ALIASES.get(pom.doc().textOf(phase));
                                        if (replacement != null) {
                                            msgs.add(
                                                    "phase "
                                                            + pom.doc().textOf(phase)
                                                            + " -> "
                                                            + replacement
                                                            + " ("
                                                            + pom.pluginKey(plugin)
                                                            + ")");
                                            ed.setText(phase, replacement);
                                        }
                                    });
                        }
                    }
                    return msgs;
                });
    }
}

/** Rewrites expressions Maven 4 no longer supports or deprecates. */
final class DeprecatedExpressionRule implements MigrationRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "deprecated-expressions",
                    "Replace ${pom.*}, ${version}/${groupId}/${artifactId} and root-directory"
                            + " expressions",
                    "Maven 4 no longer interpolates ${pom.*} (verified: rc-7 leaves"
                            + " '${pom.version}' as literal text without a warning);"
                            + " ${version}/${groupId}/${artifactId} are deprecated aliases of"
                            + " ${project.*};"
                            + " ${maven.multiModuleProjectDirectory}/${executionRootDirectory} are"
                            + " replaced by ${session.rootDirectory}/${session.topDirectory}. Each"
                            + " replacement has the same value.",
                    Sources.WHATS_NEW
                            + "#application-maintenance; "
                            + Sources.MIGRATION_GUIDE
                            + "; "
                            + Sources.MVNUP_SRC
                            + "CompatibilityFixStrategy.java; "
                            + Sources.EXPERIMENT,
                    RuleKind.REQUIRED);

    private static final Pattern POM_PREFIX = Pattern.compile("\\$\\{pom\\.");
    private static final Pattern SHORT_PROJECT =
            Pattern.compile("\\$\\{(version|groupId|artifactId)}");
    private static final Pattern MULTI_MODULE_DIR =
            Pattern.compile("\\$\\{(maven\\.)?multiModuleProjectDirectory}");
    private static final Pattern EXECUTION_ROOT =
            Pattern.compile("\\$\\{(session\\.)?executionRootDirectory}");
    private static final Pattern BASEDIR = Pattern.compile("\\$\\{basedir}");
    private static final Map<Pattern, String> REPLACEMENTS = createReplacements();

    private static Map<Pattern, String> createReplacements() {
        Map<Pattern, String> m = new LinkedHashMap<>();
        m.put(POM_PREFIX, "\\${project.");
        m.put(SHORT_PROJECT, "\\${project.$1}");
        m.put(MULTI_MODULE_DIR, "\\${session.rootDirectory}");
        m.put(EXECUTION_ROOT, "\\${session.topDirectory}");
        m.put(BASEDIR, "\\${project.basedir}");
        return m;
    }

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<Finding> detect(ProjectState state, RuleContext ctx) {
        return PomRules.eachPom(
                state,
                ctx,
                (pom, ed, reactor) -> {
                    List<String> msgs = new ArrayList<>();
                    String text = pom.doc().text();
                    for (XmlElement e : pom.root().descendants()) {
                        if (e.children().isEmpty() && !e.selfClosing()) {
                            String raw = text.substring(e.contentStart(), e.contentEnd());
                            String fixed = rewrite(raw, isRepositoryUrl(e));
                            if (!fixed.equals(raw)) {
                                ed.replaceRawContent(e, fixed);
                                msgs.add(
                                        "<"
                                                + e.localName()
                                                + ">: "
                                                + raw.trim()
                                                + " -> "
                                                + fixed.trim());
                            }
                        }
                    }
                    return msgs;
                });
    }

    private static boolean isRepositoryUrl(XmlElement e) {
        return Objects.equals(e.localName(), "url")
                && e.parent() != null
                && (Objects.equals(e.parent().localName(), "repository")
                        || Objects.equals(e.parent().localName(), "pluginRepository"));
    }

    /**
     * Rewrites deprecated expressions in a raw value. {@code ${basedir}} is only rewritten in
     * repository URLs (as rc-7's mvnup does); elsewhere it is still supported.
     *
     * @param raw raw element content
     * @param repositoryUrl whether the value is a repository URL
     * @return rewritten content
     */
    static String rewrite(String raw, boolean repositoryUrl) {
        String result = raw;
        for (Map.Entry<Pattern, String> r : REPLACEMENTS.entrySet()) {
            if (r.getKey() == BASEDIR && !repositoryUrl) {
                continue;
            }
            result = r.getKey().matcher(result).replaceAll(r.getValue());
        }
        return result;
    }
}

/** Removes combine.children/combine.self values Maven 4 rejects. */
final class CombineAttributeRule implements MigrationRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "invalid-combine-attributes",
                    "Remove invalid combine.children/combine.self attribute values",
                    "Maven 4 only accepts combine.children=append|merge and"
                        + " combine.self=override|merge|remove; Maven 3 silently ignored other"
                        + " values, so removing them keeps the merge behaviour (default merge).",
                    Sources.MVNUP_SRC + "CompatibilityFixStrategy.java",
                    RuleKind.REQUIRED);
    private static final Map<String, Set<String>> VALID =
            Map.of(
                    "combine.children",
                    Set.of("append", "merge"),
                    "combine.self",
                    Set.of("override", "merge", "remove"));

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<Finding> detect(ProjectState state, RuleContext ctx) {
        return PomRules.eachPom(
                state,
                ctx,
                (pom, ed, reactor) -> {
                    List<String> msgs = new ArrayList<>();
                    for (XmlElement e : pom.root().descendants()) {
                        for (XmlAttribute a : e.attributes()) {
                            Set<String> valid = VALID.get(a.name());
                            if (valid != null && !valid.contains(a.value())) {
                                ed.removeAttribute(e, a);
                                msgs.add(
                                        "removed "
                                                + a.name()
                                                + "=\""
                                                + a.value()
                                                + "\" from <"
                                                + e.localName()
                                                + ">");
                            }
                        }
                    }
                    return msgs;
                });
    }
}

/** Removes duplicate scalar elements (keeping the last, which is what Maven 3 used). */
final class DuplicateElementRule implements MigrationRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "duplicate-elements",
                    "Remove duplicate XML elements (keep the last occurrence)",
                    "Maven 4's POM parser rejects duplicate elements that Maven 3 accepted with"
                        + " last-wins semantics; keeping the last occurrence keeps the effective"
                        + " model. Plugin configuration and list containers are not touched.",
                    Sources.MVNUP_SRC + "DuplicateElementStrategy.java (apache/maven#12530)",
                    RuleKind.REQUIRED);
    private static final Set<String> LIST_CONTAINERS =
            Set.of(
                    "dependencies",
                    "plugins",
                    "modules",
                    "subprojects",
                    "profiles",
                    "repositories",
                    "pluginRepositories",
                    "extensions",
                    "exclusions",
                    "executions",
                    "resources",
                    "testResources",
                    "notifiers",
                    "contributors",
                    "developers",
                    "licenses",
                    "mailingLists",
                    "goals",
                    "otherArchives",
                    "includes",
                    "excludes",
                    "filters",
                    "roles",
                    "reports",
                    "reportSets",
                    "sources");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<Finding> detect(ProjectState state, RuleContext ctx) {
        return PomRules.eachPom(
                state,
                ctx,
                (pom, ed, reactor) -> {
                    List<String> msgs = new ArrayList<>();
                    visit(pom.root(), ed, msgs);
                    return msgs;
                });
    }

    private static void visit(XmlElement element, XmlEditor ed, List<String> msgs) {
        if (Objects.equals(element.localName(), "configuration")
                || LIST_CONTAINERS.contains(element.localName())) {
            for (XmlElement c : element.children()) {
                if (!Objects.equals(element.localName(), "configuration")) {
                    visit(c, ed, msgs);
                }
            }
            return;
        }
        Map<String, List<XmlElement>> byName = new LinkedHashMap<>();
        for (XmlElement c : element.children()) {
            byName.computeIfAbsent(c.localName(), k -> new ArrayList<>()).add(c);
        }
        for (List<XmlElement> same : byName.values()) {
            for (int i = 0; i < same.size() - 1; i++) {
                ed.remove(same.get(i));
                msgs.add(
                        "removed duplicate <"
                                + same.get(i).localName()
                                + "> in "
                                + element.pathString());
            }
            visit(same.get(same.size() - 1), ed, msgs);
        }
    }
}

/**
 * Removes duplicate dependency and plugin declarations; plugin duplicates are merged into the last
 * one.
 */
final class DuplicateDeclarationRule implements MigrationRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "duplicate-declarations",
                    "Remove duplicate dependency/plugin declarations",
                    "Maven 4 fails on duplicate declarations ('must be unique'). Maven 3 used the"
                        + " last dependency declaration and merged duplicate plugins into the last"
                        + " one (verified with Maven 3.9.6 effective POMs); the rule keeps the last"
                        + " declaration and copies children only the earlier plugin declaration"
                        + " has.",
                    Sources.MVNUP_SRC
                            + "DeduplicateDependenciesStrategy.java; "
                            + Sources.MIGRATION_GUIDE
                            + "; "
                            + Sources.EXPERIMENT,
                    RuleKind.REQUIRED);

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<Finding> detect(ProjectState state, RuleContext ctx) {
        return PomRules.eachPom(
                state,
                ctx,
                (pom, ed, reactor) -> {
                    List<String> msgs = new ArrayList<>();
                    for (XmlElement container : pom.dependencyContainers()) {
                        dedupe(
                                container.children("dependency"),
                                d -> dependencyKey(pom, d),
                                ed,
                                msgs,
                                /* merge= */ false,
                                pom);
                    }
                    for (XmlElement container : pom.pluginContainers()) {
                        dedupe(
                                container.children("plugin"),
                                pom::pluginKey,
                                ed,
                                msgs,
                                /* merge= */ true,
                                pom);
                    }
                    return msgs;
                });
    }

    /**
     * Returns the identity Maven uses for duplicate detection: groupId, artifactId, type (default
     * jar) and classifier.
     *
     * @param pom POM containing the dependency
     * @param d the dependency element
     * @return {@code g:a:type:classifier}
     */
    static String dependencyKey(Pom pom, XmlElement d) {
        String type = pom.doc().childText(d, "type");
        String classifier = pom.doc().childText(d, "classifier");
        return pom.doc().childText(d, "groupId")
                + ":"
                + pom.doc().childText(d, "artifactId")
                + ":"
                + (type == null ? "jar" : type)
                + ":"
                + (classifier == null ? "" : classifier);
    }

    private static void dedupe(
            List<XmlElement> elements,
            Function<XmlElement, String> key,
            XmlEditor ed,
            List<String> msgs,
            boolean merge,
            Pom pom) {
        Map<String, List<XmlElement>> byKey = new LinkedHashMap<>();
        for (XmlElement e : elements) {
            byKey.computeIfAbsent(key.apply(e), k -> new ArrayList<>()).add(e);
        }
        for (Map.Entry<String, List<XmlElement>> entry : byKey.entrySet()) {
            List<XmlElement> same = entry.getValue();
            if (same.size() < 2) {
                continue;
            }
            XmlElement last = same.get(same.size() - 1);
            if (merge) {
                for (XmlSnippet s : missingChildren(same.subList(0, same.size() - 1), last, pom)) {
                    ed.insertChild(last, null, s);
                }
            }
            for (int i = 0; i < same.size() - 1; i++) {
                ed.remove(same.get(i));
            }
            msgs.add(
                    "removed "
                            + (same.size() - 1)
                            + " duplicate declaration(s) of "
                            + entry.getKey());
        }
    }

    private static List<XmlSnippet> missingChildren(
            List<XmlElement> earlier, XmlElement last, Pom pom) {
        List<XmlSnippet> result = new ArrayList<>();
        Set<String> present = new HashSet<>();
        last.children().forEach(c -> present.add(c.localName()));
        for (XmlElement e : earlier) {
            for (XmlElement c : e.children()) {
                if (present.add(c.localName())) {
                    result.add(XmlSnippet.verbatim(c.localName(), pom.doc().source(c)));
                }
            }
        }
        return result;
    }
}

// =====================================================================================================================
// SECTION: RULES - POM model, continued (parents, enforcer, Java levels, sources, inference, BOMs,
// removals)
// =====================================================================================================================

/**
 * Fixes {@code <parent><relativePath>} values that point to a missing POM when the parent is in the
 * reactor.
 */
final class ParentRelativePathRule implements MigrationRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "parent-relative-path",
                    "Fix parent relativePath values that point to a missing POM",
                    "Maven 3 silently fell back to the repository when relativePath was wrong; the"
                        + " fix points it at the reactor POM with the parent's coordinates, which"
                        + " is what Maven 3 eventually resolved.",
                    Sources.MVNUP_SRC
                            + "CompatibilityFixStrategy.java (fixIncorrectParentRelativePaths)",
                    RuleKind.REQUIRED);

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<Finding> detect(ProjectState state, RuleContext ctx) {
        return PomRules.eachPom(
                state,
                ctx,
                (pom, ed, reactor) -> {
                    List<String> msgs = new ArrayList<>();
                    Optional<Gav> pg = pom.parentGav();
                    Optional<String> rel = pom.parentPomPath();
                    if (pg.isEmpty()
                            || rel.isEmpty()
                            || state.exists(rel.get())
                            || ctx.view().existsOnDisk(rel.get())) {
                        return msgs;
                    }
                    Optional<String> actual =
                            reactor.find(pg.get().groupId(), pg.get().artifactId());
                    if (actual.isEmpty() || actual.get().equals(pom.path())) {
                        return msgs;
                    }
                    String relative = relativize(pom.dir(), actual.get());
                    XmlElement parent = pom.parent().orElseThrow();
                    Optional<XmlElement> existing = parent.child("relativePath");
                    if (existing.isPresent()) {
                        ed.setText(existing.get(), relative);
                    } else {
                        ed.insertChild(parent, null, XmlSnippet.leaf("relativePath", relative));
                    }
                    msgs.add("parent relativePath -> " + relative);
                    return msgs;
                });
    }

    /**
     * Computes a relative path from a directory to a file, both project-relative.
     *
     * @param fromDir directory
     * @param toFile file
     * @return relative path with forward slashes
     */
    static String relativize(String fromDir, String toFile) {
        Path from = Paths.get(fromDir.isEmpty() ? "." : fromDir).normalize();
        Path to = Paths.get(toFile).normalize();
        return from.relativize(to).toString().replace('\\', '/');
    }
}

/** Sets enforcer requireMavenVersion rules to require the target Maven version. */
final class EnforcerMavenVersionRule implements MigrationRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "enforcer-require-maven",
                    "Set enforcer requireMavenVersion to the target Maven version",
                    "Ranges such as [3.6.3,4) reject Maven 4; the migrated project needs Maven "
                            + Target.MAVEN_VERSION
                            + " (it uses model 4.1.0), so the rule now states that minimum.",
                    Sources.MIGRATION_GUIDE
                            + " (step 2: enforcer requireMavenVersion); "
                            + Sources.MVNUP_SRC
                            + "EnforcerVersionRangeStrategy.java",
                    RuleKind.REQUIRED);

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<Finding> detect(ProjectState state, RuleContext ctx) {
        return EnforcerRules.rewriteRule(
                state, ctx, "requireMavenVersion", value -> Target.MAVEN_VERSION);
    }
}

/** Raises enforcer requireJavaVersion rules to the minimum build JDK. */
final class EnforcerJavaVersionRule implements MigrationRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "enforcer-require-java",
                    "Write the minimum build JDK into existing enforcer requireJavaVersion rules",
                    "Maven 4 needs Java 17 (and some upgraded plugins more); a rule that still"
                        + " allows older JDKs states a wrong minimum. Upper bounds that exclude the"
                        + " minimum are dropped.",
                    Sources.WHATS_NEW + "#required-java-version; specification section 3",
                    RuleKind.REQUIRED);

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<Finding> detect(ProjectState state, RuleContext ctx) {
        int min = ctx.minimumBuildJdk(state);
        return EnforcerRules.rewriteRule(
                state, ctx, "requireJavaVersion", value -> JavaRanges.raiseLowerBound(value, min));
    }
}

/** Helpers for enforcer rule configurations. */
final class EnforcerRules {
    private static final String ENFORCER = Pom.DEFAULT_PLUGIN_GROUP + ":maven-enforcer-plugin";

    private EnforcerRules() {}

    /**
     * Rewrites the {@code <version>} of an enforcer rule in every enforcer declaration (plugin and
     * execution configuration, plugins and pluginManagement, profiles). Property references are
     * followed into the reactor.
     *
     * @param state state
     * @param ctx context
     * @param ruleName enforcer rule element name
     * @param rewrite function from old value to new value (returning the same value means no
     *     change)
     * @return findings
     */
    static List<Finding> rewriteRule(
            ProjectState state, RuleContext ctx, String ruleName, UnaryOperator<String> rewrite) {
        Reactor reactor = ctx.reactor(state);
        MultiPomEdit edit = new MultiPomEdit(reactor);
        for (Pom pom : reactor.poms().values()) {
            for (XmlElement plugin : pom.allPlugins()) {
                if (Objects.equals(pom.pluginKey(plugin), ENFORCER)) {
                    ruleVersions(plugin, ruleName)
                            .forEach(v ->
                                    resolve(reactor, pom, v)
                                            .ifPresent(l -> rewrite(edit, l, ruleName, rewrite)));
                }
            }
        }
        return edit.findings();
    }

    private static void rewrite(
            MultiPomEdit edit, VersionLocation l, String ruleName, UnaryOperator<String> rewrite) {
        String newValue = rewrite.apply(l.value());
        if (!newValue.equals(l.value())) {
            edit.setText(
                    l.pomPath(),
                    l.element(),
                    newValue,
                    ruleName + " " + l.value() + " -> " + newValue);
        }
    }

    /**
     * Returns where the text of a rule's version element is defined (the element itself, or the
     * referenced property).
     */
    private static Optional<VersionLocation> resolve(Reactor reactor, Pom pom, XmlElement version) {
        String raw = pom.doc().textOf(version);
        Optional<String> prop = Expressions.singleReference(raw);
        if (prop.isEmpty()) {
            return Optional.of(new VersionLocation(pom.path(), version, raw, null));
        }
        return reactor.propertyOwner(pom.path(), prop.get())
                .map(owner -> {
                    Pom ownerPom = reactor.poms().get(owner);
                    XmlElement target =
                            ownerPom.root().path("properties", prop.get()).orElseThrow();
                    return new VersionLocation(
                            owner, target, ownerPom.doc().textOf(target), prop.get());
                });
    }

    private static List<XmlElement> ruleVersions(XmlElement plugin, String ruleName) {
        List<XmlElement> configs = new ArrayList<>();
        plugin.child("configuration").ifPresent(configs::add);
        plugin.path("executions")
                .ifPresent(es ->
                        es.children("execution")
                                .forEach(e -> e.child("configuration").ifPresent(configs::add)));
        List<XmlElement> result = new ArrayList<>();
        for (XmlElement c : configs) {
            c.child("rules")
                    .ifPresent(rules ->
                            rules.children(ruleName)
                                    .forEach(r -> r.child("version").ifPresent(result::add)));
        }
        return result;
    }
}

/** Version-range arithmetic for Java version requirements. */
final class JavaRanges {
    private static final Pattern RANGE =
            Pattern.compile("^([\\[(])\\s*([^,]*)\\s*,\\s*([^\\])]*)\\s*([\\])])$");

    private JavaRanges() {}

    /**
     * Raises the lower bound of a Java version requirement to {@code min} if it is lower.
     *
     * @param spec enforcer version spec ({@code 1.8}, {@code 11}, {@code [11,)}, {@code [1.8,21)})
     * @param min minimum Java feature version
     * @return the adjusted spec (unchanged if it already requires at least {@code min})
     */
    static String raiseLowerBound(String spec, int min) {
        String s = spec.trim();
        Matcher m = RANGE.matcher(s);
        if (m.matches()) {
            int lower = Knowledge.javaFeature(m.group(2));
            String upperText = m.group(3).trim();
            int upper = Knowledge.javaFeature(upperText);
            if (lower >= min) {
                return spec;
            }
            boolean upperExcludesMin =
                    !upperText.isEmpty()
                            && upper >= 0
                            && (upper < min || (upper == min && Objects.equals(m.group(4), ")")));
            return "["
                    + min
                    + ","
                    + (upperExcludesMin ? "" : upperText)
                    + m.group(4).replace("]", upperExcludesMin ? ")" : "]");
        }
        int v = Knowledge.javaFeature(s);
        if (v < 0 || v >= min) {
            return spec;
        }
        return String.valueOf(min);
    }
}

/**
 * Raises compiler source/target/release levels that the minimum build JDK can no longer compile
 * for.
 */
final class CompilerTargetFloorRule implements MigrationRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "compiler-target-floor",
                    "Raise compilation targets the minimum build JDK cannot compile for",
                    "javac drops old -source/--release levels (JEP 182): JDK 17-20 accept 7 and"
                        + " higher, JDK 21+ accept 8 and higher. The target is raised only as far"
                        + " as needed (section 3).",
                    Sources.JDK_SOURCE_LEVELS + "; https://openjdk.org/jeps/182",
                    RuleKind.REQUIRED);
    private static final Set<String> PROPERTIES =
            Set.of(
                    "maven.compiler.source",
                    "maven.compiler.target",
                    "maven.compiler.release",
                    "maven.compiler.testSource",
                    "maven.compiler.testTarget",
                    "maven.compiler.testRelease");
    private static final Set<String> CONFIG =
            Set.of("source", "target", "release", "testSource", "testTarget", "testRelease");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<Finding> detect(ProjectState state, RuleContext ctx) {
        int floor = Knowledge.lowestSourceLevel(ctx.minimumBuildJdk(state));
        return PomRules.eachPom(
                state,
                ctx,
                (pom, ed, reactor) -> {
                    List<String> msgs = new ArrayList<>();
                    for (XmlElement base : pom.modelBases()) {
                        base.child("properties")
                                .ifPresent(ps ->
                                        ps.children().stream()
                                                .filter(p -> PROPERTIES.contains(p.localName()))
                                                .forEach(p -> raise(pom, ed, p, floor, msgs)));
                    }
                    for (XmlElement plugin : pom.allPlugins()) {
                        if (Objects.equals(
                                pom.pluginKey(plugin), CompilerForSourcesRule.COMPILER)) {
                            List<XmlElement> configs = new ArrayList<>();
                            plugin.child("configuration").ifPresent(configs::add);
                            plugin.path("executions")
                                    .ifPresent(es ->
                                            es.children("execution")
                                                    .forEach(e ->
                                                            e.child("configuration")
                                                                    .ifPresent(configs::add)));
                            for (XmlElement c : configs) {
                                c.children().stream()
                                        .filter(e -> CONFIG.contains(e.localName()))
                                        .forEach(e -> raise(pom, ed, e, floor, msgs));
                            }
                        }
                    }
                    pom.root()
                            .path("build", "sources")
                            .ifPresent(src ->
                                    src.children("source")
                                            .forEach(s ->
                                                    s.child("targetVersion")
                                                            .ifPresent(t ->
                                                                    raise(
                                                                            pom, ed, t, floor,
                                                                            msgs))));
                    return msgs;
                });
    }

    private static void raise(
            Pom pom, XmlEditor ed, XmlElement element, int floor, List<String> msgs) {
        String raw = pom.doc().textOf(element);
        int level = Knowledge.javaFeature(raw);
        boolean targetVersion = Objects.equals(element.localName(), "targetVersion");
        if (raw.contains("${") || level < 0) {
            return;
        }
        if (level >= floor) {
            if (targetVersion && raw.startsWith("1.")) {
                ed.setText(element, String.valueOf(level));
                msgs.add(
                        "<targetVersion> "
                                + raw
                                + " -> "
                                + level
                                + " (maven-compiler-plugin 4 reads '1.x' as release 1)");
            }
            return;
        }
        String newValue =
                raw.startsWith("1.") && !targetVersion ? "1." + floor : String.valueOf(floor);
        ed.setText(element, newValue);
        msgs.add(
                "<"
                        + element.localName()
                        + "> "
                        + raw
                        + " -> "
                        + newValue
                        + " (lowest level the build JDK supports)");
    }
}

/** Removes encoding properties whose value is the Maven 4 default. */
final class DefaultEncodingRule implements MigrationRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "default-encoding-properties",
                    "Remove project.build.sourceEncoding/project.reporting.outputEncoding = UTF-8",
                    "Maven 4's super POM defines both properties as UTF-8 (pom-4.0.0.xml and"
                        + " pom-4.1.0.xml of rc-7). They are removed only where no parent defines a"
                        + " different value, so every plugin still sees UTF-8.",
                    Sources.SUPER_POM,
                    RuleKind.REMOVAL);
    private static final String UTF8 = StandardCharsets.UTF_8.name();
    private static final List<String> NAMES =
            List.of("project.build.sourceEncoding", "project.reporting.outputEncoding");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<Finding> detect(ProjectState state, RuleContext ctx) {
        return PomRules.eachPom(
                state,
                ctx,
                (pom, ed, reactor) -> {
                    List<String> msgs = new ArrayList<>();
                    Optional<XmlElement> props = pom.root().child("properties");
                    if (props.isEmpty()) {
                        return msgs;
                    }
                    List<XmlElement> removable = new ArrayList<>();
                    for (XmlElement p : props.get().children()) {
                        if (NAMES.contains(p.localName())
                                && UTF8.equalsIgnoreCase(pom.doc().textOf(p))
                                && inheritedValue(pom, reactor, ctx, p.localName())
                                        .map(UTF8::equalsIgnoreCase)
                                        .orElse(false)) {
                            removable.add(p);
                        }
                    }
                    if (removable.isEmpty()) {
                        return msgs;
                    }
                    if (removable.size() == props.get().children().size()
                            && !hasComments(pom, props.get())) {
                        ed.remove(props.get());
                    } else {
                        removable.forEach(ed::remove);
                    }
                    removable.forEach(
                            p -> msgs.add("removed " + p.localName() + "=UTF-8 (Maven 4 default)"));
                    return msgs;
                });
    }

    private static boolean hasComments(Pom pom, XmlElement e) {
        return pom.doc().text().substring(e.contentStart(), e.contentEnd()).contains("<!--");
    }

    /**
     * Returns the value the POM would inherit if it did not define the property: the nearest
     * ancestor's value, or the super POM default (UTF-8). Empty when an external parent cannot be
     * read from the local repository.
     */
    private static Optional<String> inheritedValue(
            Pom pom, Reactor reactor, RuleContext ctx, String name) {
        for (String ancestor : reactor.ancestors(pom.path())) {
            String v = reactor.poms().get(ancestor).properties().get(name);
            if (v != null) {
                return Optional.of(v);
            }
        }
        String top = reactor.ancestors(pom.path()).stream().reduce((a, b) -> b).orElse(pom.path());
        Optional<Gav> external = reactor.poms().get(top).parentGav();
        if (top.equals(pom.path()) && reactor.parents().containsKey(pom.path())) {
            external = Optional.empty();
        }
        for (int depth = 0; external.isPresent() && depth < 20; depth++) {
            Gav g = external.get();
            if (g.groupId() == null || g.version() == null || g.version().contains("${")) {
                return Optional.empty();
            }
            Optional<String> text = ctx.repositoryPom(g);
            if (text.isEmpty()) {
                return Optional.empty();
            }
            Pom remote = new Pom("(repository)/" + g, XmlDocument.parse(text.get()));
            String v = remote.properties().get(name);
            if (v != null) {
                return Optional.of(v);
            }
            external = remote.parentGav();
        }
        return Optional.of(UTF8);
    }
}

/**
 * Migrates source/resource directories and the compiler level to {@code <build><sources>} (model
 * 4.1.0).
 */
final class BuildSourcesRule implements MigrationRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "build-sources",
                    "Move compiler level, source and resource directories into <build><sources>",
                    "Model 4.1.0 declares all sources in <build><sources> (official migration step"
                            + " 3). <targetVersion> is only honoured by maven-compiler-plugin 4.x"
                            + " (verified: 3.x ignores it), so the compiler plugin is pinned to "
                            + Target.COMPILER_FOR_SOURCES
                            + " by rule compiler-for-sources. Resources declared in <sources> are"
                            + " synced back to the build model by Maven core, so"
                            + " maven-resources-plugin 3.x keeps working.",
                    Sources.MIGRATION_GUIDE
                            + "; "
                            + Sources.MVNUP_SRC
                            + "SourceStrategy.java; "
                            + Sources.PROJECT_BUILDER
                            + "; "
                            + Sources.EXPERIMENT,
                    RuleKind.MODERNIZATION);

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<Finding> detect(ProjectState state, RuleContext ctx) {
        return PomRules.eachPom(
                state,
                ctx,
                (pom, ed, reactor) ->
                        pom.isModel41() ? new SourcesMigration(pom, ed, reactor).run() : List.of());
    }
}

/**
 * Migrates the legacy source configuration of one model 4.1.0 POM to {@code <build><sources>} (rule
 * build-sources).
 */
final class SourcesMigration {
    private static final List<String> SOURCE_ORDER =
            List.of(
                    "scope",
                    "lang",
                    "module",
                    "directory",
                    "includes",
                    "excludes",
                    "stringFiltering",
                    "targetVersion",
                    "targetPath",
                    "enabled");
    private final Pom pom;
    private final XmlEditor ed;
    private final Reactor reactor;
    private final List<String> msgs = new ArrayList<>();
    private final Optional<XmlElement> build;

    /**
     * Prepares the migration of one POM.
     *
     * @param pom the POM
     * @param ed editor for the POM
     * @param reactor the reactor
     */
    SourcesMigration(Pom pom, XmlEditor ed, Reactor reactor) {
        this.pom = pom;
        this.ed = ed;
        this.reactor = reactor;
        this.build = pom.root().child("build");
    }

    /**
     * Computes the edits and returns the log messages.
     *
     * @return one message per logical change
     */
    List<String> run() {
        String target = CompilerLevelMigration.migrate(pom, ed, reactor, msgs);
        List<XmlSnippet> mainJava = new ArrayList<>();
        if (target != null) {
            mainJava.add(
                    XmlSnippet.leaf(
                            "targetVersion",
                            CompilerLevelMigration.featureLevel(target, pom, reactor)));
        }
        List<XmlSnippet> sources = new ArrayList<>();
        if (build.isPresent()) {
            List<XmlSnippet> testJava = new ArrayList<>();
            moveDirectory("sourceDirectory", "src/main/java", mainJava, null);
            moveDirectory("testSourceDirectory", "src/test/java", testJava, "test");
            addSource(sources, List.of(), mainJava);
            addSource(sources, List.of(XmlSnippet.leaf("scope", "test")), testJava);
            sources.addAll(ResourceSourcesMigration.migrate(pom, ed, build.get(), "main", msgs));
            sources.addAll(ResourceSourcesMigration.migrate(pom, ed, build.get(), "test", msgs));
        } else {
            addSource(sources, List.of(), mainJava);
        }
        Optional<XmlElement> existing = build.flatMap(b -> b.child("sources"));
        if (target == null) {
            CompilerLevelMigration.inherited(pom, reactor)
                    .ifPresent(level -> repeatInheritedTarget(existing, sources, level));
        }
        insert(existing, sources);
        return msgs;
    }

    private static void addSource(
            List<XmlSnippet> sources, List<XmlSnippet> prefix, List<XmlSnippet> children) {
        if (!children.isEmpty()) {
            List<XmlSnippet> all = new ArrayList<>(prefix);
            all.addAll(children);
            sources.add(XmlSnippet.element("source", ordered(all)));
        }
    }

    private void insert(Optional<XmlElement> existing, List<XmlSnippet> sources) {
        if (sources.isEmpty()) {
            return;
        }
        if (existing.isPresent()) {
            sources.forEach(src -> ed.insertChild(existing.get(), null, src));
        } else if (build.isPresent()) {
            ed.insertChildOrdered(
                    build.get(), XmlSnippet.element("sources", sources), PomRules.BUILD_ORDER);
        } else {
            ed.insertChildOrdered(
                    pom.root(),
                    XmlSnippet.element("build", XmlSnippet.element("sources", sources)),
                    PomRules.PROJECT_ORDER);
        }
    }

    private void moveDirectory(
            String element, String defaultDir, List<XmlSnippet> target, String scope) {
        Optional<XmlElement> dir = build.flatMap(b -> b.child(element));
        if (dir.isEmpty()) {
            return;
        }
        String value = pom.doc().textOf(dir.get());
        ed.remove(dir.get());
        if (isDefault(value, defaultDir)) {
            msgs.add("removed default <" + element + ">");
        } else {
            target.add(XmlSnippet.leaf("directory", value));
            msgs.add(
                    "<"
                            + element
                            + "> "
                            + value
                            + " -> <sources>"
                            + (scope == null ? "" : " (scope " + scope + ")"));
        }
    }

    /**
     * A targetVersion belongs to one {@code <source>}; sources are merged with the parent's per
     * source (verified: a child with only a resources source kept the parent's Java 8 level, while
     * a child declaring its own main source directory compiled for the JDK default). Every own main
     * Java source of a child therefore gets the inherited targetVersion.
     */
    private void repeatInheritedTarget(
            Optional<XmlElement> existing, List<XmlSnippet> sources, String level) {
        for (int i = 0; i < sources.size(); i++) {
            XmlSnippet src = sources.get(i);
            List<String> names = src.children().stream().map(XmlSnippet::name).toList();
            if (!names.contains("scope")
                    && !names.contains("lang")
                    && !names.contains("targetVersion")) {
                List<XmlSnippet> c = new ArrayList<>(src.children());
                c.add(XmlSnippet.leaf("targetVersion", level));
                sources.set(i, XmlSnippet.element("source", ordered(c)));
                msgs.add(
                        "repeated inherited targetVersion "
                                + level
                                + " in the child's own <sources>");
            }
        }
        existing.ifPresent(e ->
                e.children("source").stream()
                        .filter(this::isMainJava)
                        .filter(src -> src.child("targetVersion").isEmpty())
                        .forEach(src -> {
                            ed.insertChild(src, null, XmlSnippet.leaf("targetVersion", level));
                            msgs.add(
                                    "repeated inherited targetVersion "
                                            + level
                                            + " in the child's own main <source>");
                        }));
    }

    private boolean isMainJava(XmlElement src) {
        String scope = pom.doc().childText(src, "scope");
        String lang = pom.doc().childText(src, "lang");
        return (scope == null || Objects.equals(scope, "main"))
                && (lang == null || Objects.equals(lang, "java"));
    }

    /**
     * Returns true if a directory value denotes the Maven default directory.
     *
     * @param value configured value
     * @param defaultDir default relative directory
     * @return whether it is the default
     */
    static boolean isDefault(String value, String defaultDir) {
        String v =
                value.replace("${project.basedir}/", "")
                        .replace("${basedir}/", "")
                        .replace('\\', '/');
        return v.equals(defaultDir) || v.equals("./" + defaultDir);
    }

    /**
     * Orders source children canonically.
     *
     * @param children children
     * @return the ordered children
     */
    static List<XmlSnippet> ordered(List<XmlSnippet> children) {
        List<XmlSnippet> sorted = new ArrayList<>(children);
        sorted.sort(Comparator.comparingInt(c -> SOURCE_ORDER.indexOf(c.name())));
        return sorted;
    }
}

/**
 * Moves the compiler level (properties or compiler configuration) of a POM into a targetVersion.
 */
final class CompilerLevelMigration {
    private static final String COMPILER = Pom.DEFAULT_PLUGIN_GROUP + ":maven-compiler-plugin";
    private static final String RELEASE = "maven.compiler.release";
    private static final String SOURCE = "maven.compiler.source";
    private static final String TARGET = "maven.compiler.target";

    private CompilerLevelMigration() {}

    /**
     * Moves maven.compiler.release (or equal source/target), or the compiler plugin's release (or
     * equal source/target), out of the POM.
     *
     * @param pom the POM
     * @param ed editor
     * @param reactor reactor
     * @param msgs receives log messages
     * @return the level for the targetVersion, or null if the POM declares none
     */
    static String migrate(Pom pom, XmlEditor ed, Reactor reactor, List<String> msgs) {
        Optional<XmlElement> props = pom.root().child("properties");
        if (props.isPresent()) {
            Optional<XmlElement> release = props.get().child(RELEASE);
            Optional<XmlElement> source = props.get().child(SOURCE);
            Optional<XmlElement> target = props.get().child(TARGET);
            if (release.isPresent()) {
                return moveProperties(
                        pom,
                        ed,
                        reactor,
                        msgs,
                        release.get(),
                        Stream.of(source, target).flatMap(Optional::stream).toList());
            }
            if (source.isPresent()
                    && target.isPresent()
                    && pom.doc().textOf(source.get()).equals(pom.doc().textOf(target.get()))) {
                return moveProperties(pom, ed, reactor, msgs, source.get(), List.of(target.get()));
            }
        }
        for (XmlElement plugin :
                pom.root()
                        .path("build", "plugins")
                        .map(p -> p.children("plugin"))
                        .orElse(List.of())) {
            Optional<XmlElement> config = plugin.child("configuration");
            if (Objects.equals(pom.pluginKey(plugin), COMPILER) && config.isPresent()) {
                String value = moveConfiguration(pom, ed, config.get());
                if (value != null) {
                    msgs.add(
                            "compiler configuration level "
                                    + value
                                    + " -> <sources><source><targetVersion>");
                    return value;
                }
            }
        }
        return null;
    }

    private static String moveConfiguration(Pom pom, XmlEditor ed, XmlElement config) {
        Optional<XmlElement> rel = config.child("release");
        Optional<XmlElement> src = config.child("source");
        Optional<XmlElement> tg = config.child("target");
        if (rel.isPresent()) {
            Stream.of(rel, src, tg).flatMap(Optional::stream).forEach(ed::remove);
            return pom.doc().textOf(rel.get());
        }
        if (src.isPresent()
                && tg.isPresent()
                && pom.doc().textOf(src.get()).equals(pom.doc().textOf(tg.get()))) {
            ed.remove(src.get());
            ed.remove(tg.get());
            return pom.doc().textOf(src.get());
        }
        return null;
    }

    /**
     * Removes the level properties; keeps them (and references them) when other POM text uses them.
     */
    private static String moveProperties(
            Pom pom,
            XmlEditor ed,
            Reactor reactor,
            List<String> msgs,
            XmlElement main,
            List<XmlElement> others) {
        String name = main.localName();
        boolean referenced =
                Stream.concat(Stream.of(main), others.stream())
                        .anyMatch(e ->
                                reactor.poms().values().stream()
                                        .anyMatch(p ->
                                                p.doc()
                                                        .text()
                                                        .contains("${" + e.localName() + "}")));
        if (referenced) {
            msgs.add(name + " is referenced elsewhere; kept, targetVersion uses ${" + name + "}");
            return "${" + name + "}";
        }
        ed.remove(main);
        others.forEach(ed::remove);
        msgs.add(name + "=" + pom.doc().textOf(main) + " -> <sources><source><targetVersion>");
        return pom.doc().textOf(main);
    }

    /**
     * Returns the targetVersion a child inherits from its nearest reactor ancestor: an ancestor's
     * main Java source targetVersion, or the compiler properties the ancestor has not migrated yet.
     *
     * @param pom the child
     * @param reactor reactor
     * @return the inherited level, if any
     */
    static Optional<String> inherited(Pom pom, Reactor reactor) {
        for (String a : reactor.ancestors(pom.path())) {
            Pom anc = reactor.poms().get(a);
            Optional<String> level = ancestorTargetVersion(anc).or(() -> ancestorProperty(anc));
            if (level.isPresent()) {
                return Optional.of(featureLevel(level.get(), anc, reactor));
            }
        }
        return Optional.empty();
    }

    private static Optional<String> ancestorTargetVersion(Pom anc) {
        return anc.root()
                .path("build", "sources")
                .flatMap(s ->
                        s.children("source").stream()
                                .filter(src ->
                                        anc.doc().childText(src, "scope") == null
                                                && anc.doc().childText(src, "lang") == null)
                                .map(src -> anc.doc().childText(src, "targetVersion"))
                                .filter(Objects::nonNull)
                                .findFirst());
    }

    private static Optional<String> ancestorProperty(Pom anc) {
        Map<String, String> props = anc.properties();
        if (props.get(RELEASE) != null) {
            return Optional.of(props.get(RELEASE));
        }
        String source = props.get(SOURCE);
        return source != null && source.equals(props.get(TARGET))
                ? Optional.of(source)
                : Optional.empty();
    }

    /**
     * Returns the level as maven-compiler-plugin 4 expects it: {@code 1.8} becomes {@code 8}
     * (compiler 4 parses "1.8" as release 1, verified: "release version 1 not supported"). A
     * property reference that resolves to a {@code 1.x} value is replaced by the normalized number;
     * other references are kept.
     *
     * @param value level as written
     * @param pom POM for property resolution
     * @param reactor reactor
     * @return the level to write
     */
    static String featureLevel(String value, Pom pom, Reactor reactor) {
        String resolved =
                value.contains("${")
                        ? Reactor.resolveProperties(
                                pom.path(), value, reactor.poms(), reactor.parents())
                        : value;
        return resolved.matches("1\\.\\d+") ? resolved.substring(2) : value;
    }
}

/**
 * Moves non-default {@code <resources>}/{@code <testResources>} into {@code <sources>} with lang
 * resources.
 */
final class ResourceSourcesMigration {
    private ResourceSourcesMigration() {}

    /**
     * Migrates the resources of one scope and removes the legacy container.
     *
     * @param pom the POM
     * @param ed editor
     * @param build the build element
     * @param scope "main" or "test"
     * @param msgs receives log messages
     * @return the new source snippets
     */
    static List<XmlSnippet> migrate(
            Pom pom, XmlEditor ed, XmlElement build, String scope, List<String> msgs) {
        boolean main = Objects.equals(scope, "main");
        Optional<XmlElement> container = build.child(main ? "resources" : "testResources");
        if (container.isEmpty()) {
            return List.of();
        }
        String defaultDir = main ? "src/main/resources" : "src/test/resources";
        List<XmlSnippet> result = new ArrayList<>();
        for (XmlElement r : container.get().children(main ? "resource" : "testResource")) {
            toSource(pom, r, scope, defaultDir)
                    .ifPresent(src -> {
                        result.add(src);
                        String dir = pom.doc().childText(r, "directory");
                        msgs.add(
                                scope
                                        + " resource "
                                        + (dir == null ? defaultDir : dir)
                                        + " -> <sources> (lang resources)");
                    });
        }
        ed.remove(container.get());
        return result;
    }

    /**
     * Returns the {@code <source>} for a resource, or empty for a plain default resource (which
     * Maven 4 adds itself).
     */
    private static Optional<XmlSnippet> toSource(
            Pom pom, XmlElement r, String scope, String defaultDir) {
        String directory = pom.doc().childText(r, "directory");
        boolean filtering = Objects.equals(pom.doc().childText(r, "filtering"), "true");
        String targetPath = pom.doc().childText(r, "targetPath");
        boolean defaultDirectory =
                directory == null
                        || directory.isEmpty()
                        || SourcesMigration.isDefault(directory, defaultDir);
        boolean patterns = r.child("includes").isPresent() || r.child("excludes").isPresent();
        if (defaultDirectory && !filtering && targetPath == null && !patterns) {
            return Optional.empty();
        }
        List<XmlSnippet> children = new ArrayList<>();
        optional(children, Objects.equals(scope, "test"), XmlSnippet.leaf("scope", "test"));
        children.add(XmlSnippet.leaf("lang", "resources"));
        optional(children, !defaultDirectory, XmlSnippet.leaf("directory", directory));
        children.addAll(patternLists(pom, r));
        optional(children, filtering, XmlSnippet.leaf("stringFiltering", "true"));
        optional(children, targetPath != null, XmlSnippet.leaf("targetPath", targetPath));
        return Optional.of(XmlSnippet.element("source", children));
    }

    private static void optional(List<XmlSnippet> children, boolean present, XmlSnippet child) {
        if (present) {
            children.add(child);
        }
    }

    /** Copies the includes/excludes lists of a resource. */
    private static List<XmlSnippet> patternLists(Pom pom, XmlElement resource) {
        List<XmlSnippet> result = new ArrayList<>();
        for (String list : List.of("includes", "excludes")) {
            resource.child(list)
                    .ifPresent(l ->
                            result.add(
                                    XmlSnippet.element(
                                            list,
                                            l.children().stream()
                                                    .map(i ->
                                                            XmlSnippet.leaf(
                                                                    i.localName(),
                                                                    pom.doc().textOf(i)))
                                                    .toList())));
        }
        return result;
    }
}

/**
 * Pins maven-compiler-plugin to a version that honours {@code <sources>} wherever a POM declares
 * targetVersion.
 */
final class CompilerForSourcesRule implements MigrationRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "compiler-for-sources",
                    "Use maven-compiler-plugin "
                            + Target.COMPILER_FOR_SOURCES
                            + " where <sources> declares a targetVersion",
                    "maven-compiler-plugin 3.x ignores <targetVersion> and would compile for its"
                            + " default level (verified: Java 8 bytecode instead of 11). "
                            + Target.COMPILER_FOR_SOURCES
                            + " is mvnup's chosen 4.x pre-release; 4.0.0-beta-1/-2 fail on rc-7"
                            + " (verified). This upgrade is necessary because of rule"
                            + " build-sources.",
                    Sources.MVNUP_SRC
                            + "PluginUpgradeStrategy.java (latestPreRelease 4.0.0-beta-4); "
                            + Sources.EXPERIMENT,
                    RuleKind.PLUGIN_UPGRADE);
    static final String COMPILER = Pom.DEFAULT_PLUGIN_GROUP + ":maven-compiler-plugin";

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<Finding> detect(ProjectState state, RuleContext ctx) {
        Reactor reactor = ctx.reactor(state);
        if (!usesTargetVersion(reactor)) {
            return List.of();
        }
        List<Finding> findings =
                PluginEdits.setDeclaredVersions(
                        state,
                        ctx,
                        COMPILER,
                        Target.COMPILER_FOR_SOURCES,
                        "needed for <sources><targetVersion>",
                        /* onlyIfLower= */ true);
        if (!findings.isEmpty() || PluginEdits.hasDeclaredVersion(reactor, COMPILER)) {
            return findings;
        }
        Pom root = reactor.poms().get(reactor.rootPath());
        return PluginEdits.manageVersion(
                        root,
                        COMPILER,
                        Target.COMPILER_FOR_SOURCES,
                        "pluginManagement: "
                                + COMPILER
                                + " "
                                + Target.COMPILER_FOR_SOURCES
                                + " (needed for <sources><targetVersion>)")
                .map(List::of)
                .orElse(List.of());
    }

    /**
     * Returns true if any reactor POM declares a source with targetVersion.
     *
     * @param reactor reactor
     * @return whether compiler 4.x is required
     */
    static boolean usesTargetVersion(Reactor reactor) {
        return reactor.poms().values().stream()
                .anyMatch(p ->
                        p.root()
                                .path("build", "sources")
                                .map(s ->
                                        s.children("source").stream()
                                                .anyMatch(src ->
                                                        src.child("targetVersion").isPresent()))
                                .orElse(false));
    }
}

/** Removes coordinates Maven 4 infers from the parent (model 4.1.0 parent inference). */
final class ParentInferenceRule implements MigrationRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "parent-inference",
                    "Remove coordinates inferred from the parent (child groupId/version, reactor"
                            + " parent GAV)",
                    "A child's groupId/version equal to the parent's are inherited anyway. With"
                        + " model 4.1.0 Maven infers the parent's groupId, artifactId and version"
                        + " from the POM at relativePath, so they are removed for reactor parents"
                        + " (an empty element becomes <parent/>, which defaults to '..').",
                    Sources.WHATS_NEW
                            + "#parent-inference; "
                            + Sources.MVNUP_SRC
                            + "InferenceStrategy.java",
                    RuleKind.MODERNIZATION);

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<Finding> detect(ProjectState state, RuleContext ctx) {
        return PomRules.eachPom(
                state,
                ctx,
                (pom, ed, reactor) ->
                        pom.parent()
                                .map(parent -> infer(pom, ed, reactor, parent))
                                .orElse(List.of()));
    }

    private static List<String> infer(Pom pom, XmlEditor ed, Reactor reactor, XmlElement parent) {
        List<String> msgs = new ArrayList<>();
        boolean groupRemoved = removeIfSame(pom, ed, parent, "groupId", msgs);
        boolean versionRemoved = removeIfSame(pom, ed, parent, "version", msgs);
        String parentPath = reactor.parents().get(pom.path());
        if (!pom.isModel41() || parentPath == null || !reactor.poms().get(parentPath).isModel41()) {
            return msgs;
        }
        boolean inheritsGroup = pom.root().child("groupId").isEmpty() || groupRemoved;
        boolean inheritsVersion = pom.root().child("version").isEmpty() || versionRemoved;
        List<XmlElement> remove = new ArrayList<>();
        parent.child("groupId").filter(e -> inheritsGroup).ifPresent(remove::add);
        parent.child("version").filter(e -> inheritsVersion).ifPresent(remove::add);
        parent.child("artifactId").ifPresent(remove::add);
        if (!remove.isEmpty()) {
            trimParent(pom, ed, parent, remove, msgs);
        }
        return msgs;
    }

    /**
     * Removes the child's {@code <name>} when it equals the parent's; returns whether it was
     * removed.
     */
    private static boolean removeIfSame(
            Pom pom, XmlEditor ed, XmlElement parent, String name, List<String> msgs) {
        Optional<XmlElement> own = pom.root().child(name);
        String inherited = pom.doc().childText(parent, name);
        if (own.isPresent() && inherited != null && inherited.equals(pom.doc().textOf(own.get()))) {
            ed.remove(own.get());
            msgs.add("removed child <" + name + "> (same as parent)");
            return true;
        }
        return false;
    }

    /**
     * Removes inferable parent coordinates; an element left with nothing but the default path
     * becomes {@code <parent/>}.
     */
    private static void trimParent(
            Pom pom, XmlEditor ed, XmlElement parent, List<XmlElement> remove, List<String> msgs) {
        List<XmlElement> remaining =
                parent.children().stream().filter(c -> !remove.contains(c)).toList();
        boolean defaultPath =
                remaining.size() == 1
                        && Objects.equals(remaining.get(0).localName(), "relativePath")
                        && List.of("..", "../pom.xml", "../", "..\\pom.xml")
                                .contains(pom.doc().textOf(remaining.get(0)));
        boolean comments =
                pom.doc()
                        .text()
                        .substring(parent.contentStart(), parent.contentEnd())
                        .contains("<!--");
        if ((remaining.isEmpty() || defaultPath) && !comments) {
            ed.replaceElement(parent, "<parent/>");
            msgs.add("<parent> -> <parent/> (inferred from ..)");
        } else {
            remove.forEach(ed::remove);
            msgs.add(
                    "removed inferable parent coordinates "
                            + remove.stream().map(XmlElement::localName).toList());
        }
    }
}

/** Removes versions of dependencies on reactor artifacts (model 4.1.0). */
final class ReactorDependencyVersionRule implements MigrationRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "reactor-dependency-versions",
                    "Remove versions of dependencies on other subprojects",
                    "With model 4.1.0 a dependency on another subproject of the same build may omit"
                            + " <version>; Maven 4 fills in the subproject's version (also in the"
                            + " consumer POM). Removed only when the declared version resolves to"
                            + " exactly that subproject's version.",
                    Sources.WHATS_NEW
                            + " (\"Leaving out the version of a dependency on another"
                            + " subproject\"); "
                            + Sources.MVNUP_SRC
                            + "InferenceStrategy.java",
                    RuleKind.MODERNIZATION);

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<Finding> detect(ProjectState state, RuleContext ctx) {
        return PomRules.eachPom(
                state,
                ctx,
                (pom, ed, reactor) -> {
                    List<String> msgs = new ArrayList<>();
                    if (!pom.isModel41()) {
                        return msgs;
                    }
                    for (XmlElement base : pom.modelBases()) {
                        for (XmlElement dep :
                                base.path("dependencies")
                                        .map(d -> d.children("dependency"))
                                        .orElse(List.of())) {
                            String g = pom.doc().childText(dep, "groupId");
                            String a = pom.doc().childText(dep, "artifactId");
                            Optional<XmlElement> v = dep.child("version");
                            Optional<String> target = reactor.find(g, a);
                            if (v.isEmpty()
                                    || target.isEmpty()
                                    || !reactor.poms().get(target.get()).isModel41()) {
                                continue;
                            }
                            String resolved =
                                    Reactor.resolveProperties(
                                            pom.path(),
                                            pom.doc().textOf(v.get()),
                                            reactor.poms(),
                                            reactor.parents());
                            if (resolved.equals(reactor.gavs().get(target.get()).version())
                                    && !resolved.contains("${")) {
                                ed.remove(v.get());
                                msgs.add("removed <version> of reactor dependency " + g + ":" + a);
                            }
                        }
                    }
                    return msgs;
                });
    }
}

/**
 * Removes dependencyManagement entries that only manage the version of a reactor artifact (model
 * 4.1.0).
 */
final class ReactorManagedDependencyRule implements MigrationRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "reactor-managed-dependencies",
                    "Remove dependencyManagement entries that only pin a subproject's own version",
                    "Model 4.1.0 infers versions of reactor dependencies, so an entry with just"
                            + " groupId/artifactId/version equal to the subproject's version has no"
                            + " effect. Entries with scope, type, classifier, exclusions or another"
                            + " version, and BOMs (packaging bom or imported), are kept.",
                    Sources.MVNUP_SRC
                            + "InferenceStrategy.java (applyDependencyInference); "
                            + Sources.WHATS_NEW,
                    RuleKind.REMOVAL);

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<Finding> detect(ProjectState state, RuleContext ctx) {
        Set<String> imported = Imports.of(ctx.reactor(state));
        return PomRules.eachPom(
                state,
                ctx,
                (pom, ed, reactor) -> {
                    Gav own = reactor.gavs().get(pom.path());
                    if (!pom.isModel41()
                            || Objects.equals(pom.packaging(), "bom")
                            || imported.contains(own.ga())) {
                        return List.of();
                    }
                    List<String> msgs = new ArrayList<>();
                    for (XmlElement dep :
                            pom.root()
                                    .path("dependencyManagement", "dependencies")
                                    .map(d -> d.children("dependency"))
                                    .orElse(List.of())) {
                        reactorVersionOnly(pom, reactor, dep)
                                .ifPresent(ga -> {
                                    ed.remove(dep);
                                    msgs.add("removed managed version of reactor artifact " + ga);
                                });
                    }
                    return msgs;
                });
    }

    /**
     * Returns the reactor artifact a managed dependency pins to exactly its own version (and
     * nothing else).
     */
    private static Optional<String> reactorVersionOnly(Pom pom, Reactor reactor, XmlElement dep) {
        Set<String> names =
                dep.children().stream().map(XmlElement::localName).collect(Collectors.toSet());
        if (!Set.of("groupId", "artifactId", "version").equals(names)) {
            return Optional.empty();
        }
        Optional<String> target =
                reactor.find(
                        pom.doc().childText(dep, "groupId"),
                        pom.doc().childText(dep, "artifactId"));
        String resolved =
                Reactor.resolveProperties(
                        pom.path(),
                        pom.doc().childText(dep, "version"),
                        reactor.poms(),
                        reactor.parents());
        return target.filter(t -> resolved.equals(reactor.gavs().get(t).version()))
                .map(t -> reactor.gavs().get(t).ga());
    }
}

/** Removes a {@code <subprojects>} list that subproject discovery produces anyway (model 4.1.0). */
final class SubprojectDiscoveryRule implements MigrationRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "subproject-discovery",
                    "Remove <subprojects> lists equal to the discovered direct subdirectories",
                    "Maven 4 discovers subprojects of a pom-packaged project without a list: every"
                        + " direct subdirectory with a pom.xml. A list naming exactly those"
                        + " directories is redundant. Lists in profiles are never removed (removing"
                        + " them would change when modules are built).",
                    Sources.WHATS_NEW
                            + "#subprojects-discovery; "
                            + Sources.MVNUP_SRC
                            + "InferenceStrategy.java",
                    RuleKind.REMOVAL);

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<Finding> detect(ProjectState state, RuleContext ctx) {
        return PomRules.eachPom(
                state,
                ctx,
                (pom, ed, reactor) -> {
                    List<String> msgs = new ArrayList<>();
                    Optional<XmlElement> list = pom.root().child("subprojects");
                    if (!pom.isModel41()
                            || list.isEmpty()
                            || !Objects.equals(pom.packaging(), "pom")
                            || profilesDeclareModules(pom)) {
                        return msgs;
                    }
                    Set<String> declared = new TreeSet<>();
                    list.get()
                            .children()
                            .forEach(s -> declared.add(PathNames.normalize(pom.doc().textOf(s))));
                    Set<String> discovered = new TreeSet<>();
                    for (String sub : ctx.view().subdirectories(pom.dir())) {
                        String pomPath = PathNames.join(pom.dir(), sub + "/pom.xml");
                        if (state.exists(pomPath) || ctx.view().existsOnDisk(pomPath)) {
                            discovered.add(sub);
                        }
                    }
                    if (!declared.isEmpty()
                            && declared.equals(discovered)
                            && !pom.doc().source(list.get()).contains("<!--")) {
                        ed.remove(list.get());
                        msgs.add(
                                "removed <subprojects> "
                                        + declared
                                        + " (discovered automatically)");
                    }
                    return msgs;
                });
    }

    private static boolean profilesDeclareModules(Pom pom) {
        return pom.modelBases().stream()
                .skip(1)
                .anyMatch(
                        p -> p.child("modules").isPresent() || p.child("subprojects").isPresent());
    }
}

/** BOM imports ({@code <scope>import</scope>}) of a reactor. */
final class Imports {
    private Imports() {}

    /**
     * Returns {@code groupId:artifactId} of every imported BOM.
     *
     * @param reactor the reactor
     * @return imported BOM keys
     */
    static Set<String> of(Reactor reactor) {
        Set<String> imported = new HashSet<>();
        for (Pom p : reactor.poms().values()) {
            for (XmlElement c : p.dependencyContainers()) {
                c.children("dependency").stream()
                        .filter(d -> Objects.equals(p.doc().childText(d, "scope"), "import"))
                        .forEach(d ->
                                imported.add(
                                        p.doc().childText(d, "groupId")
                                                + ":"
                                                + p.doc().childText(d, "artifactId")));
            }
        }
        return imported;
    }
}

/** Removes {@code <modelVersion>} when the 4.1.0 namespace already defines it. */
final class ModelVersionElementRule implements MigrationRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "model-version-inference",
                    "Remove <modelVersion> from 4.1.0 POMs that declare the 4.1.0 namespace",
                    "Maven 4 infers the model version from the namespace"
                            + " http://maven.apache.org/POM/4.1.0.",
                    Sources.MVNUP_SRC + "InferenceStrategy.java (applyModelVersionInference)",
                    RuleKind.REMOVAL);

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<Finding> detect(ProjectState state, RuleContext ctx) {
        return PomRules.eachPom(
                state,
                ctx,
                (pom, ed, reactor) -> {
                    List<String> msgs = new ArrayList<>();
                    Optional<XmlElement> mv = pom.root().child("modelVersion");
                    boolean ns =
                            pom.root()
                                    .attribute("xmlns")
                                    .map(a -> Objects.equals(a.value(), Target.MODEL_NAMESPACE))
                                    .orElse(false);
                    if (mv.isPresent()
                            && ns
                            && Objects.equals(pom.doc().textOf(mv.get()), Target.MODEL_VERSION)) {
                        ed.remove(mv.get());
                        msgs.add("removed <modelVersion> (inferred from namespace)");
                    }
                    return msgs;
                });
    }
}

/**
 * Suggests HTTPS for plain-HTTP repository URLs. Only a suggestion: Maven has blocked HTTP
 * repositories by default since 3.8.1, so this is not a Maven 4 change, and rewriting a URL could
 * point the build at a different server.
 */
final class HttpRepositoryRule implements MigrationRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "http-repositories",
                    "Suggest HTTPS for repositories declared with http:// URLs",
                    "rc-7's mvnup rewrites http:// repository URLs to https://. Maven blocks"
                        + " external HTTP repositories by default since 3.8.1"
                        + " (maven-default-http-blocker), so this is not caused by Maven 4, and the"
                        + " HTTPS server may differ or not exist; the script therefore only reports"
                        + " it.",
                    Sources.MVNUP_SRC
                            + "RepositoryHttpsUpgradeStrategy.java;"
                            + " https://maven.apache.org/docs/3.8.1/release-notes.html",
                    RuleKind.ADVICE);

    private static final Set<String> REPOSITORY_ELEMENTS =
            Set.of("repository", "pluginRepository", "snapshotRepository");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<Finding> detect(ProjectState state, RuleContext ctx) {
        List<Finding> findings = new ArrayList<>();
        for (Pom pom : ctx.reactor(state).poms().values()) {
            for (XmlElement e : pom.root().descendants()) {
                String url = Objects.equals(e.localName(), "url") ? pom.doc().textOf(e) : null;
                if (url != null
                        && url.startsWith("http://")
                        && e.parent() != null
                        && REPOSITORY_ELEMENTS.contains(e.parent().localName())) {
                    findings.add(
                            Finding.suggestion(
                                    pom.path(),
                                    "repository URL "
                                            + url
                                            + " uses http://; Maven blocks external HTTP"
                                            + " repositories by default (use https:// if the server"
                                            + " offers it)"));
                }
            }
        }
        return findings;
    }
}

/** Switches dependency-managing BOM projects to {@code <packaging>bom</packaging>}. */
final class BomPackagingRule implements MigrationRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "bom-packaging",
                    "Use packaging 'bom' for projects that are only a bill of materials",
                    "Model 4.1.0 adds packaging bom to distinguish BOMs from parents; Maven"
                        + " generates a Maven-3-compatible consumer POM. Applied to pom-packaged"
                        + " projects that only declare dependencyManagement, are no parent of a"
                        + " reactor project and are imported by one (or are named *-bom).",
                    Sources.WHATS_NEW + "#new-packaging-type-bom",
                    RuleKind.MODERNIZATION);

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<Finding> detect(ProjectState state, RuleContext ctx) {
        Set<String> imported = Imports.of(ctx.reactor(state));
        return PomRules.eachPom(
                state,
                ctx,
                (pom, ed, reactor) -> {
                    List<String> msgs = new ArrayList<>();
                    Optional<XmlElement> packaging = pom.root().child("packaging");
                    if (!pom.isModel41()
                            || packaging.isEmpty()
                            || !Objects.equals(pom.packaging(), "pom")
                            || !isPureBom(pom)
                            || reactor.parents().containsValue(pom.path())) {
                        return msgs;
                    }
                    String ga = reactor.gavs().get(pom.path()).ga();
                    String aid = reactor.gavs().get(pom.path()).artifactId();
                    if (imported.contains(ga)
                            || aid.endsWith("-bom")
                            || Objects.equals(aid, "bom")) {
                        ed.setText(packaging.get(), "bom");
                        msgs.add("packaging pom -> bom");
                    }
                    return msgs;
                });
    }

    private static boolean isPureBom(Pom pom) {
        XmlElement root = pom.root();
        return root.child("dependencyManagement").isPresent()
                && root.child("dependencies").isEmpty()
                && root.child("modules").isEmpty()
                && root.child("subprojects").isEmpty()
                && root.child("build")
                        .map(b ->
                                b.child("plugins").isEmpty()
                                        && b.child("pluginManagement").isEmpty())
                        .orElse(true);
    }
}

/** Removes flatten-maven-plugin declarations that only resolve CI-friendly versions. */
final class FlattenCiFriendlyRule implements MigrationRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "flatten-ci-friendly",
                    "Remove flatten-maven-plugin used only for CI-friendly versions",
                    "Maven 4 supports CI-friendly versions natively and resolves them in the"
                        + " consumer POM; flatten-maven-plugin in mode resolveCiFriendliesOnly is"
                        + " therefore unnecessary. Other flatten modes are kept.",
                    Sources.WHATS_NEW + "#full-support-of-ci-friendly-variables",
                    RuleKind.REMOVAL);
    private static final String FLATTEN = "org.codehaus.mojo:flatten-maven-plugin";

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<Finding> detect(ProjectState state, RuleContext ctx) {
        if (!onlyCiFriendlyUse(ctx.reactor(state))) {
            return List.of();
        }
        return PomRules.eachPom(
                state,
                ctx,
                (pom, ed, reactor) -> {
                    List<String> msgs = new ArrayList<>();
                    for (XmlElement container : pom.pluginContainers()) {
                        List<XmlElement> flatten =
                                container.children("plugin").stream()
                                        .filter(p -> Objects.equals(pom.pluginKey(p), FLATTEN))
                                        .toList();
                        if (!flatten.isEmpty()) {
                            remove(pom, ed, container, flatten);
                            msgs.add("removed " + FLATTEN + " from " + container.pathString());
                        }
                    }
                    return msgs;
                });
    }

    /**
     * Returns true if flatten-maven-plugin is configured somewhere, and only in mode
     * resolveCiFriendliesOnly.
     */
    private static boolean onlyCiFriendlyUse(Reactor r) {
        List<String> modes = new ArrayList<>();
        for (Pom p : r.poms().values()) {
            p.allPlugins().stream()
                    .filter(plugin -> Objects.equals(p.pluginKey(plugin), FLATTEN))
                    .flatMap(plugin -> plugin.descendants().stream())
                    .filter(e -> Objects.equals(e.localName(), "flattenMode"))
                    .forEach(e -> modes.add(p.doc().textOf(e)));
        }
        return !modes.isEmpty() && modes.stream().allMatch("resolveCiFriendliesOnly"::equals);
    }

    /**
     * Removes the plugin declarations; a container left empty (and without comments) is removed as
     * well.
     */
    private static void remove(
            Pom pom, XmlEditor ed, XmlElement container, List<XmlElement> flatten) {
        if (flatten.size() < container.children("plugin").size()
                || pom.doc().source(container).contains("<!--")) {
            flatten.forEach(ed::remove);
            return;
        }
        XmlElement parent = container.parent();
        boolean onlyChild =
                Objects.equals(parent.localName(), "pluginManagement")
                        && parent.children().size() == 1;
        ed.remove(onlyChild ? parent : container);
    }
}

// =====================================================================================================================
// SECTION: RULES - plugins and extensions known to need a Maven-4-compatible version
// =====================================================================================================================

/** Raises declared plugin versions below the known Maven 4 minimum (table from rc-7's mvnup). */
final class KnownPluginMinimumRule implements MigrationRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "known-plugin-minimums",
                    "Upgrade plugins known to fail with Maven 4 to the lowest working version",
                    "rc-7's mvnup lists plugins whose older versions fail with Maven 4 (removed"
                        + " APIs, immutable collections, JDK 17 reflection limits) together with"
                        + " the lowest working version; that version is used (lowest-first policy)."
                        + " Maven 4 pre-releases of a plugin are moved to the pre-release mvnup"
                        + " prescribes.",
                    Sources.MVNUP_SRC
                            + "PluginUpgradeStrategy.java (PLUGIN_UPGRADES,"
                            + " PLUGIN_DEPENDENCY_UPGRADES, PLUGIN_MIGRATIONS)",
                    RuleKind.PLUGIN_UPGRADE);
    private static final String SCALA_TOOLS = "org.scala-tools:maven-scala-plugin";

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<Finding> detect(ProjectState state, RuleContext ctx) {
        Reactor reactor = ctx.reactor(state);
        List<Finding> findings = new ArrayList<>(migrateScalaTools(state, ctx));
        for (KnownPluginMinimum k : Knowledge.PLUGIN_MINIMUMS) {
            if (k.ga().endsWith(":quarkus-maven-plugin") && quarkusPlatformMajor(reactor) == 2) {
                if (PluginEdits.hasDeclaredVersion(reactor, k.ga())) {
                    findings.add(
                            Finding.issue(
                                    reactor.rootPath(),
                                    k.ga()
                                            + " cannot be upgraded to "
                                            + k.minVersion()
                                            + ": the project uses Quarkus platform 2.x, which"
                                            + " plugin 3.x does not support, and the 2.x plugin is"
                                            + " known to fail with Maven 4 ("
                                            + k.reason()
                                            + ")"));
                }
                continue;
            }
            findings.addAll(upgrade(reactor, k));
        }
        findings.addAll(upgradePluginDependencies(state, ctx));
        return findings;
    }

    private static List<Finding> upgrade(Reactor reactor, KnownPluginMinimum k) {
        MultiPomEdit edit = new MultiPomEdit(reactor);
        for (VersionLocation l : VersionLocation.declarations(reactor, k.ga())) {
            String wanted = wantedVersion(l.value(), k);
            if (wanted != null) {
                edit.setText(
                        l.pomPath(),
                        l.element(),
                        wanted,
                        k.ga() + " " + l.value() + " -> " + wanted + ": " + k.reason());
            }
        }
        return edit.findings();
    }

    /**
     * Returns the version to switch to, or null if {@code current} is fine.
     *
     * @param current current version
     * @param k table entry
     * @return new version or null
     */
    static String wantedVersion(String current, KnownPluginMinimum k) {
        MavenVersion cur = MavenVersion.parse(current);
        boolean maven4PreRelease =
                current.startsWith("4.")
                        && cur.isPreRelease()
                        && MavenVersion.compare(current, "4.0.0") < 0
                        && MavenVersion.compare(k.minVersion(), "4") < 0;
        if (maven4PreRelease) {
            if (k.latestPreRelease() == null) {
                return k.minVersion();
            }
            return MavenVersion.compare(current, k.latestPreRelease()) < 0
                    ? k.latestPreRelease()
                    : null;
        }
        return MavenVersion.compare(current, k.minVersion()) < 0 ? k.minVersion() : null;
    }

    private static int quarkusPlatformMajor(Reactor reactor) {
        for (Pom pom : reactor.poms().values()) {
            for (XmlElement c : pom.dependencyContainers()) {
                for (XmlElement d : c.children("dependency")) {
                    String a = pom.doc().childText(d, "artifactId");
                    String v = pom.doc().childText(d, "version");
                    if (Objects.equals(a, "quarkus-bom") && v != null) {
                        String resolved =
                                Reactor.resolveProperties(
                                        pom.path(), v, reactor.poms(), reactor.parents());
                        return Knowledge.javaFeature(resolved);
                    }
                }
            }
        }
        return -1;
    }

    private static List<Finding> upgradePluginDependencies(ProjectState state, RuleContext ctx) {
        return PomRules.eachPom(
                state,
                ctx,
                (pom, ed, reactor) -> {
                    List<String> msgs = new ArrayList<>();
                    for (XmlElement plugin : pom.allPlugins()) {
                        for (XmlElement dep :
                                plugin.path("dependencies")
                                        .map(d -> d.children("dependency"))
                                        .orElse(List.of())) {
                            String ga =
                                    pom.doc().childText(dep, "groupId")
                                            + ":"
                                            + pom.doc().childText(dep, "artifactId");
                            for (KnownPluginMinimum k : Knowledge.PLUGIN_DEPENDENCY_MINIMUMS) {
                                Optional<XmlElement> v = dep.child("version");
                                if (k.ga().equals(ga)
                                        && v.isPresent()
                                        && !pom.doc().textOf(v.get()).contains("${")
                                        && MavenVersion.compare(
                                                        pom.doc().textOf(v.get()), k.minVersion())
                                                < 0) {
                                    msgs.add(
                                            ga
                                                    + " "
                                                    + pom.doc().textOf(v.get())
                                                    + " -> "
                                                    + k.minVersion()
                                                    + ": "
                                                    + k.reason());
                                    ed.setText(v.get(), k.minVersion());
                                }
                            }
                        }
                    }
                    return msgs;
                });
    }

    private static List<Finding> migrateScalaTools(ProjectState state, RuleContext ctx) {
        return PomRules.eachPom(
                state,
                ctx,
                (pom, ed, reactor) -> {
                    List<String> msgs = new ArrayList<>();
                    for (XmlElement plugin : pom.allPlugins()) {
                        if (Objects.equals(pom.pluginKey(plugin), SCALA_TOOLS)) {
                            plugin.child("groupId")
                                    .ifPresent(g -> ed.setText(g, "net.alchim31.maven"));
                            plugin.child("artifactId")
                                    .ifPresent(a -> ed.setText(a, "scala-maven-plugin"));
                            plugin.child("version").ifPresent(v -> ed.setText(v, "4.9.5"));
                            msgs.add(
                                    SCALA_TOOLS
                                            + " -> net.alchim31.maven:scala-maven-plugin:4.9.5"
                                            + " (unmaintained since 2011, fails with Maven 4)");
                        }
                    }
                    return msgs;
                });
    }
}

/**
 * Overrides plugin versions inherited from outside the reactor (e.g. a corporate or framework
 * parent) that are below the known Maven 4 minimum. Needs the effective model of a Maven 4 trial
 * build.
 */
final class InheritedPluginMinimumRule implements MigrationRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "inherited-plugin-minimums",
                    "Override too-old plugin versions inherited from external parents",
                    "Plugins configured by a parent outside the project are as affected as declared"
                        + " ones; mvnup adds pluginManagement (and, if the parent binds the version"
                        + " in build/plugins, a direct build/plugins entry) in the last local"
                        + " parent. The effective POM of a Maven 4 trial build shows which versions"
                        + " are actually used.",
                    Sources.MVNUP_SRC
                            + "PluginUpgradeStrategy.java (analyzePluginsUsingEffectiveModels)",
                    RuleKind.PLUGIN_UPGRADE);

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<Finding> detect(ProjectState state, RuleContext ctx) {
        Optional<EffectiveModel> model = ctx.effectiveModel();
        if (model.isEmpty()) {
            return List.of();
        }
        Reactor reactor = ctx.reactor(state);
        final Pom root = reactor.poms().get(reactor.rootPath());
        Map<String, String> needed = new TreeMap<>();
        for (EffectiveProject p : model.get().projects()) {
            for (Map.Entry<String, String> plugin : p.plugins().entrySet()) {
                Optional<KnownPluginMinimum> k = Knowledge.pluginMinimum(plugin.getKey());
                if (k.isPresent()
                        && plugin.getValue() != null
                        && KnownPluginMinimumRule.wantedVersion(plugin.getValue(), k.get()) != null
                        && !PluginEdits.hasDeclaredVersion(reactor, plugin.getKey())) {
                    needed.put(
                            plugin.getKey(),
                            KnownPluginMinimumRule.wantedVersion(plugin.getValue(), k.get()));
                }
            }
        }
        List<Function<Pom, Optional<Finding>>> steps = new ArrayList<>();
        for (Map.Entry<String, String> e : needed.entrySet()) {
            steps.add(pom ->
                    PluginEdits.manageVersion(
                            pom,
                            e.getKey(),
                            e.getValue(),
                            "pluginManagement: "
                                    + e.getKey()
                                    + " "
                                    + e.getValue()
                                    + " (inherited version is below the Maven 4 minimum)"));
        }
        for (String ga : ctx.pluginsIgnoringManagement()) {
            Optional<KnownPluginMinimum> k = Knowledge.pluginMinimum(ga);
            if (k.isPresent()) {
                steps.add(
                        pom -> Optional.ofNullable(directOverride(pom, ga, k.get().minVersion())));
            }
        }
        return PluginEdits.sequential(state, root.path(), steps);
    }

    private static Finding directOverride(Pom root, String ga, String version) {
        XmlEditor ed = new XmlEditor(root.doc());
        String[] parts = ga.split(":", 2);
        XmlSnippet plugin =
                XmlSnippet.element(
                        "plugin",
                        XmlSnippet.leaf("groupId", parts[0]),
                        XmlSnippet.leaf("artifactId", parts[1]),
                        XmlSnippet.leaf("version", version));
        Optional<XmlElement> plugins = root.root().path("build", "plugins");
        if (plugins.isPresent()) {
            if (plugins.get().children("plugin").stream()
                    .anyMatch(p -> root.pluginKey(p).equals(ga))) {
                return null;
            }
            ed.insertChild(plugins.get(), null, plugin);
        } else {
            ed.insertChildOrdered(
                    root.root().child("build").orElseThrow(),
                    XmlSnippet.element("plugins", plugin),
                    PomRules.BUILD_ORDER);
        }
        return Finding.edit(
                root.path(),
                "build/plugins: "
                        + ga
                        + " "
                        + version
                        + " (the external parent binds the old version directly; pluginManagement"
                        + " alone does not override it)",
                ed);
    }
}

/**
 * Replaces the os-maven-plugin extension, which emits a warning under Maven 4, by the Nisse drop-in
 * replacement.
 */
final class OsDetectorRule implements MigrationRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "os-detector-to-nisse",
                    "Replace kr.motd.maven:os-maven-plugin by the Nisse extension in OS-detector"
                            + " compatibility mode",
                    "Under rc-7 os-maven-plugin prints '[WARNING] Failed to inject repository"
                        + " session properties.' (verified). Nisse is a drop-in replacement that"
                        + " emits the same os.detected.* properties when -Dnisse.compat.osDetector"
                        + " is set in .mvn/maven.config; rc-7's mvnup performs this replacement.",
                    Sources.MVNUP_SRC
                            + "../AbstractUpgradeGoal.java (fixIncompatibleExtensions); "
                            + Sources.NISSE
                            + "; "
                            + Sources.EXPERIMENT,
                    RuleKind.PLUGIN_UPGRADE);
    static final String FLAG = "-Dnisse.compat.osDetector";

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<Finding> detect(ProjectState state, RuleContext ctx) {
        List<Finding> findings =
                new ArrayList<>(
                        PomRules.eachPom(
                                state, ctx, (pom, ed, reactor) -> replaceBuildExtensions(pom, ed)));
        coreExtension(state).ifPresent(findings::add);
        boolean usesNisse = !findings.isEmpty() || mentionsNisse(state);
        if (usesNisse) {
            compatFlag(state).ifPresent(findings::add);
        }
        return findings;
    }

    private static List<String> replaceBuildExtensions(Pom pom, XmlEditor ed) {
        List<String> msgs = new ArrayList<>();
        for (XmlElement base : pom.modelBases()) {
            for (XmlElement ext :
                    base.path("build", "extensions")
                            .map(e -> e.children("extension"))
                            .orElse(List.of())) {
                if (replace(pom.doc(), ed, ext)) {
                    msgs.add(
                            "build extension os-maven-plugin ->"
                                    + " eu.maveniverse.maven.nisse:extension:"
                                    + Knowledge.NISSE_VERSION);
                }
            }
        }
        return msgs;
    }

    private static Optional<Finding> coreExtension(ProjectState state) {
        String path = ".mvn/extensions.xml";
        Optional<String> text = state.text(path);
        if (text.isEmpty()) {
            return Optional.empty();
        }
        XmlDocument doc = XmlDocument.parse(text.get());
        XmlEditor ed = new XmlEditor(doc);
        doc.root().children("extension").forEach(ext -> replace(doc, ed, ext));
        return ed.hasEdits()
                ? Optional.of(
                        Finding.edit(
                                path,
                                "core extension os-maven-plugin ->"
                                        + " eu.maveniverse.maven.nisse:extension:"
                                        + Knowledge.NISSE_VERSION,
                                ed))
                : Optional.empty();
    }

    /**
     * Adds {@code -Dnisse.compat.osDetector} to .mvn/maven.config (creating it) unless it is there.
     */
    private static Optional<Finding> compatFlag(ProjectState state) {
        String config = ".mvn/maven.config";
        String current = state.text(config).orElse(null);
        String why = " (Nisse emits the os-maven-plugin properties)";
        if (current == null) {
            return Optional.of(
                    new Finding(
                            config,
                            "created with " + FLAG + why,
                            FindingType.CHANGE,
                            new FileChange.PutFile(
                                    ProjectFile.created(
                                            config, FLAG + "\n", /* executable= */ false))));
        }
        if (TextFiles.lines(current).stream().anyMatch(l -> Objects.equals(l.trim(), FLAG))) {
            return Optional.empty();
        }
        String sep = TextFiles.dominantLineSeparator(current);
        String newText =
                current + (current.isEmpty() || current.endsWith("\n") ? "" : sep) + FLAG + sep;
        return Optional.of(Finding.replaceText(config, "added " + FLAG + why, current, newText));
    }

    private static boolean mentionsNisse(ProjectState state) {
        boolean inExtensions =
                state.text(".mvn/extensions.xml")
                        .map(t -> t.contains("eu.maveniverse.maven.nisse"))
                        .orElse(false);
        boolean inPoms =
                state.pomPaths().stream()
                        .anyMatch(p ->
                                state.text(p)
                                        .orElse("")
                                        .contains("<groupId>eu.maveniverse.maven.nisse</groupId>"));
        boolean usesOsDetectorProps =
                state.pomPaths().stream()
                        .anyMatch(p -> state.text(p).orElse("").contains("os.detected."));
        return (inExtensions || inPoms) && usesOsDetectorProps;
    }

    private static boolean replace(XmlDocument doc, XmlEditor ed, XmlElement ext) {
        if (!Objects.equals(doc.childText(ext, "groupId"), "kr.motd.maven")
                || !Objects.equals(doc.childText(ext, "artifactId"), "os-maven-plugin")) {
            return false;
        }
        ed.setText(ext.child("groupId").orElseThrow(), "eu.maveniverse.maven.nisse");
        ed.setText(ext.child("artifactId").orElseThrow(), "extension");
        Optional<XmlElement> v = ext.child("version");
        if (v.isPresent()) {
            ed.setText(v.get(), Knowledge.NISSE_VERSION);
        } else {
            ed.insertChild(
                    ext,
                    ext.child("artifactId").orElseThrow(),
                    XmlSnippet.leaf("version", Knowledge.NISSE_VERSION));
        }
        return true;
    }
}

// =====================================================================================================================
// SECTION: RULES - Maven Wrapper, .mvn configuration files, CI and container files
// =====================================================================================================================

/**
 * The wrapper scripts installed by the wrapper rule.
 *
 * @param version wrapper version of the scripts
 * @param mvnw content of {@code mvnw} (LF line endings, as distributed)
 * @param mvnwCmd content of {@code mvnw.cmd} (CRLF line endings, as distributed)
 */
record WrapperScripts(String version, String mvnw, String mvnwCmd) {}

/**
 * Configures the Maven Wrapper for the target Maven version (the way trial builds and users obtain
 * Maven 4).
 */
final class WrapperRule implements MigrationRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "maven-wrapper",
                    "Configure the Maven Wrapper for Maven " + Target.MAVEN_VERSION,
                    "The migrated project is built with Maven "
                            + Target.MAVEN_VERSION
                            + " through the wrapper (migration guide step 2:"
                            + " maven-wrapper.properties). Wrappers older than 3.3.0 or of type"
                            + " bin/source start Maven through maven-wrapper.jar and bypass Maven"
                            + " 4's own bin/mvn (jvm.config parsing, --enc/--up/--debug script"
                            + " options); they are replaced by the script-only wrapper "
                            + Target.WRAPPER_VERSION
                            + ", the current release. "
                            + "distributionSha256Sum pins the verified distribution.",
                    Sources.MIGRATION_GUIDE
                            + "; "
                            + Sources.WRAPPER_DOC
                            + "; "
                            + Sources.MVN_SCRIPT,
                    RuleKind.REQUIRED);
    static final String PROPERTIES = ".mvn/wrapper/maven-wrapper.properties";
    private static final Pattern SCRIPT_VERSION =
            Pattern.compile("Apache Maven Wrapper startup batch script, version (\\S+)");
    private static final Pattern DIST_URL =
            Pattern.compile(
                    "^(.*?/)org/apache/maven/apache-maven/[^/]+/apache-maven-[^/]+-bin\\.zip$");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<Finding> detect(ProjectState state, RuleContext ctx) {
        List<Finding> findings = new ArrayList<>();
        Map<String, String> props =
                state.text(PROPERTIES).map(WrapperRule::parseProperties).orElse(Map.of());
        boolean replaceScripts = needsNewScripts(state, props);
        if (replaceScripts) {
            Optional<WrapperScripts> scripts = ctx.wrapperScripts();
            if (scripts.isEmpty()) {
                findings.add(
                        Finding.issue(
                                "mvnw",
                                "Maven Wrapper "
                                        + Target.WRAPPER_VERSION
                                        + " scripts could not be downloaded; mvnw/mvnw.cmd were not"
                                        + " installed or upgraded (network or ~/.m2 needed)"));
            } else {
                findings.addAll(scriptFindings(state, scripts.get()));
                for (String obsolete :
                        List.of(
                                ".mvn/wrapper/maven-wrapper.jar",
                                ".mvn/wrapper/MavenWrapperDownloader.java")) {
                    if (state.exists(obsolete)) {
                        findings.add(
                                new Finding(
                                        obsolete,
                                        "removed (not used by the script-only wrapper)",
                                        FindingType.CHANGE,
                                        new FileChange.Delete()));
                    }
                }
            }
        }
        boolean scriptOnly =
                replaceScripts || Objects.equals(props.get("distributionType"), "only-script");
        String newText =
                propertiesText(
                        state.text(PROPERTIES).orElse(null), props, replaceScripts, scriptOnly);
        String oldText = state.text(PROPERTIES).orElse(null);
        if (oldText == null) {
            findings.add(
                    new Finding(
                            PROPERTIES,
                            "created: Maven "
                                    + Target.MAVEN_VERSION
                                    + " via wrapper "
                                    + Target.WRAPPER_VERSION,
                            FindingType.CHANGE,
                            new FileChange.PutFile(
                                    new ProjectFile(
                                            PROPERTIES,
                                            newText,
                                            new byte[0],
                                            StandardCharsets.UTF_8,
                                            /* bom= */ false,
                                            /* executable= */ false,
                                            FileScope.ALWAYS))));
        } else if (!newText.equals(oldText)) {
            findings.add(
                    Finding.replaceText(
                            PROPERTIES,
                            "distributionUrl -> Maven "
                                    + Target.MAVEN_VERSION
                                    + (replaceScripts
                                            ? ", wrapper "
                                                    + Target.WRAPPER_VERSION
                                                    + " (only-script)"
                                            : ""),
                            oldText,
                            newText));
        }
        return findings;
    }

    private static boolean needsNewScripts(ProjectState state, Map<String, String> props) {
        if (!state.exists("mvnw") || !state.exists("mvnw.cmd")) {
            return true;
        }
        String type = props.getOrDefault("distributionType", "bin");
        if (!Objects.equals(type, "only-script") && !Objects.equals(type, "script")) {
            return true;
        }
        Optional<String> version = state.text("mvnw").flatMap(WrapperRule::scriptVersion);
        return version.isEmpty() || MavenVersion.compare(version.get(), "3.3.0") < 0;
    }

    /**
     * Reads the wrapper version from a script header.
     *
     * @param script script text
     * @return version, if the header is present
     */
    static Optional<String> scriptVersion(String script) {
        Matcher m = SCRIPT_VERSION.matcher(script);
        return m.find() ? Optional.of(m.group(1)) : Optional.empty();
    }

    private static List<Finding> scriptFindings(ProjectState state, WrapperScripts scripts) {
        List<Finding> result = new ArrayList<>();
        Map<String, String> wanted = Map.of("mvnw", scripts.mvnw(), "mvnw.cmd", scripts.mvnwCmd());
        for (Map.Entry<String, String> e : new TreeMap<>(wanted).entrySet()) {
            if (state.text(e.getKey()).map(t -> t.equals(e.getValue())).orElse(false)) {
                continue;
            }
            ProjectFile f =
                    new ProjectFile(
                            e.getKey(),
                            e.getValue(),
                            new byte[0],
                            StandardCharsets.UTF_8,
                            /* bom= */ false,
                            Objects.equals(e.getKey(), "mvnw"),
                            FileScope.ALWAYS);
            result.add(
                    new Finding(
                            e.getKey(),
                            (state.exists(e.getKey()) ? "replaced by" : "installed")
                                    + " Maven Wrapper "
                                    + scripts.version()
                                    + " script",
                            FindingType.CHANGE,
                            new FileChange.PutFile(f)));
        }
        return result;
    }

    /**
     * Parses {@code key=value} lines of a properties file (no continuation lines are used by the
     * wrapper).
     *
     * @param text file content
     * @return keys and trimmed values
     */
    static Map<String, String> parseProperties(String text) {
        Map<String, String> result = new LinkedHashMap<>();
        for (String line : TextFiles.lines(text)) {
            String l = line.trim();
            if (l.isEmpty() || l.startsWith("#") || l.startsWith("!")) {
                continue;
            }
            int eq = l.indexOf('=');
            if (eq > 0) {
                result.put(l.substring(0, eq).trim(), l.substring(eq + 1).trim());
            }
        }
        return result;
    }

    private static String propertiesText(
            String oldText, Map<String, String> props, boolean newScripts, boolean scriptOnly) {
        Map<String, String> wanted = wantedProperties(props, newScripts);
        if (oldText == null) {
            StringBuilder sb = new StringBuilder();
            wanted.forEach((k, v) -> sb.append(k).append('=').append(v).append('\n'));
            return sb.toString();
        }
        Set<String> removed = scriptOnly ? Set.of("wrapperUrl", "wrapperSha256Sum") : Set.of();
        List<String> out = new ArrayList<>();
        Set<String> written = new HashSet<>();
        for (String line : TextFiles.lines(oldText)) {
            String key = propertyKey(line);
            if (key == null || !removed.contains(key)) {
                out.add(
                        key != null && wanted.containsKey(key)
                                ? updatedLine(line, key, props, wanted)
                                : line);
                written.add(key);
            }
        }
        wanted.forEach((k, v) -> {
            if (!written.contains(k)) {
                out.add(k + "=" + v);
            }
        });
        String sep = TextFiles.dominantLineSeparator(oldText);
        return String.join(sep, out) + sep;
    }

    /**
     * Returns the values the wrapper properties must have; the repository base of an existing URL
     * is kept.
     */
    private static Map<String, String> wantedProperties(
            Map<String, String> props, boolean newScripts) {
        String base = Target.CENTRAL + "/";
        String url = props.get("distributionUrl");
        Matcher m = DIST_URL.matcher(url == null ? "" : url.replace("\\:", ":"));
        if (m.matches()) {
            base = m.group(1);
        }
        Map<String, String> wanted = new LinkedHashMap<>();
        if (newScripts) {
            wanted.put("wrapperVersion", Target.WRAPPER_VERSION);
            wanted.put("distributionType", "only-script");
        }
        wanted.put("distributionUrl", base + Target.distributionPath());
        wanted.put("distributionSha256Sum", Target.DISTRIBUTION_SHA256);
        return wanted;
    }

    private static String propertyKey(String line) {
        String l = line.trim();
        int eq = l.indexOf('=');
        return eq > 0 && !l.startsWith("#") ? l.substring(0, eq).trim() : null;
    }

    /** Keeps the line byte-identical when its value is already right. */
    private static String updatedLine(
            String line, String key, Map<String, String> props, Map<String, String> wanted) {
        String value = wanted.get(key);
        return value.equals(props.get(key)) ? line : key + "=" + value;
    }
}

/**
 * Adapts {@code .mvn/maven.config} to Maven 4's command line (removed and renamed options, UTF-8).
 */
final class MavenConfigRule implements MigrationRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "maven-config-options",
                    "Adapt .mvn/maven.config to the Maven 4 command line",
                    "rc-7 no longer knows -cpu/-npu/-npr/-up (ineffective since Maven 3) and -llr;"
                        + " --debug now starts a JDWP debugger (Maven 3: debug output, = -X);"
                        + " -gs/-gt are deprecated for -is/-it. Maven 4 reads maven.config as UTF-8"
                        + " (Maven 3: platform charset). Unknown options make Maven 4 fail at"
                        + " startup.",
                    Sources.CLI_OPTIONS
                            + "; "
                            + Sources.MVN_SCRIPT
                            + "; https://maven.apache.org/ref/3.9.0/maven-embedder/cli.html; "
                            + Sources.MAVEN_PARSER,
                    RuleKind.REQUIRED);
    static final String PATH = ".mvn/maven.config";
    private static final Set<String> INEFFECTIVE =
            Set.of(
                    "-cpu",
                    "--check-plugin-updates",
                    "-npu",
                    "--no-plugin-updates",
                    "-npr",
                    "--no-plugin-registry",
                    "-up",
                    "--update-plugins");
    private static final Set<String> LEGACY_LOCAL_REPO =
            Set.of("-llr", "--legacy-local-repository");
    private static final Map<String, String> RENAMED =
            Map.of(
                    "--debug",
                    "-X",
                    "-gs",
                    "-is",
                    "--global-settings",
                    "--install-settings",
                    "-gt",
                    "-it",
                    "--global-toolchains",
                    "--install-toolchains");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<Finding> detect(ProjectState state, RuleContext ctx) {
        ProjectFile file = state.files().get(PATH);
        if (file == null || file.binary()) {
            return List.of();
        }
        List<Finding> findings = new ArrayList<>();
        List<String> msgs = new ArrayList<>();
        List<String> out = new ArrayList<>();
        for (String line : TextFiles.lines(file.text())) {
            rewrite(line, msgs, findings).ifPresent(out::add);
        }
        String sep = TextFiles.dominantLineSeparator(file.text());
        String newText =
                msgs.isEmpty() ? file.text() : String.join(sep, out) + (out.isEmpty() ? "" : sep);
        boolean charsetChange =
                !Objects.equals(file.charset(), StandardCharsets.UTF_8) || file.bom();
        if (charsetChange) {
            msgs.add("re-encoded as UTF-8 without BOM (Maven 4 reads maven.config as UTF-8)");
        }
        if (!msgs.isEmpty()) {
            ProjectFile changed =
                    new ProjectFile(
                            PATH,
                            newText,
                            file.bytes(),
                            StandardCharsets.UTF_8,
                            /* bom= */ false,
                            file.executable(),
                            file.scope());
            findings.add(
                    new Finding(
                            PATH,
                            String.join("; ", msgs),
                            FindingType.CHANGE,
                            new FileChange.PutFile(changed)));
        }
        return findings;
    }

    /** Returns the line as Maven 4 needs it, or empty if the option must be dropped. */
    private static Optional<String> rewrite(
            String line, List<String> msgs, List<Finding> findings) {
        String option = line.trim();
        String name = option.contains("=") ? option.substring(0, option.indexOf('=')) : option;
        if (INEFFECTIVE.contains(option)) {
            msgs.add("removed " + option + " (ineffective since Maven 3, unknown to Maven 4)");
            return Optional.empty();
        }
        if (LEGACY_LOCAL_REPO.contains(option)) {
            msgs.add("removed " + option + " (unknown to Maven 4)");
            findings.add(
                    Finding.issue(
                            PATH,
                            option
                                    + " was removed: Maven 4 has no legacy local repository option;"
                                    + " the local repository now records _remote.repositories like"
                                    + " any default Maven 3 build"));
            return Optional.empty();
        }
        if (RENAMED.containsKey(name)) {
            msgs.add(name + " -> " + RENAMED.get(name));
            return Optional.of(line.replace(name, RENAMED.get(name)));
        }
        return Optional.of(line);
    }
}

/** Adapts {@code .mvn/jvm.config} to Maven 4's JvmConfigParser. */
final class JvmConfigRule implements MigrationRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "jvm-config-syntax",
                    "Adapt .mvn/jvm.config to Maven 4's parser",
                    "rc-7 parses jvm.config with JvmConfigParser: arguments are split on spaces"
                        + " only (Maven 3's shell also split on tabs) and '#' starts a comment"
                        + " anywhere on a line. Tabs between arguments become spaces; a '#' inside"
                        + " an argument cannot be expressed and is reported.",
                    Sources.JVM_CONFIG_PARSER + "; " + Sources.MVN_SCRIPT,
                    RuleKind.REQUIRED);
    static final String PATH = ".mvn/jvm.config";

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<Finding> detect(ProjectState state, RuleContext ctx) {
        Optional<String> text = state.text(PATH);
        if (text.isEmpty()) {
            return List.of();
        }
        List<Finding> findings = new ArrayList<>();
        String spaced = tabsToSpaces(text.get());
        if (!spaced.equals(text.get())) {
            findings.add(
                    Finding.replaceText(
                            PATH, "tabs between JVM arguments -> spaces", text.get(), spaced));
        }
        TextFiles.lines(text.get()).stream()
                .map(String::trim)
                .filter(t -> !t.isEmpty() && !t.startsWith("#") && t.contains("#"))
                .forEach(t ->
                        findings.add(
                                Finding.issue(
                                        PATH,
                                        "'#' inside a JVM argument is read as a comment start by"
                                                + " Maven 4: "
                                                + t)));
        return findings;
    }

    /**
     * Replaces tabs outside quotes by spaces (quotes do not span lines).
     *
     * @param text jvm.config content
     * @return the content with argument-separating tabs replaced
     */
    static String tabsToSpaces(String text) {
        StringBuilder sb = new StringBuilder(text.length());
        char quote = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n') {
                quote = 0;
            } else if ((c == '"' || c == '\'') && (quote == 0 || quote == c)) {
                quote = quote == 0 ? c : 0;
            }
            sb.append(c == '\t' && quote == 0 ? ' ' : c);
        }
        return sb.toString();
    }
}

/**
 * Adapts CI workflows and container files that run the build with a Maven or Java version that
 * cannot build the migrated project. These files are outside the always-in-scope set: only the
 * smallest fix is made.
 */
final class CiBuildEnvironmentRule implements MigrationRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "ci-build-environment",
                    "Fix CI/Docker build steps that would run Maven 3 or a JDK older than the"
                            + " minimum build JDK",
                    "Prevents the Maven 4 errors 'requires Java 17' (Maven 4 cannot start on older"
                        + " JDKs) and Maven 3 failing on model 4.1.0 POMs. Fixes: raise setup-java"
                        + " versions, call ./mvnw instead of the runner's Maven 3, use the maven:"
                            + Target.MAVEN_VERSION
                            + "-eclipse-temurin-<jdk> image, replace --debug (now a JDWP option"
                            + " that suspends the JVM) by -X.",
                    Sources.WHATS_NEW
                            + "#required-java-version; https://hub.docker.com/_/maven; "
                            + Sources.MVN_SCRIPT,
                    RuleKind.SCOPED_FIX);
    private static final Pattern JAVA_VERSION =
            Pattern.compile("(java-version\\s*:\\s*)(['\"]?)(1\\.)?(\\d+)(['\"]?)");
    private static final Pattern MVN_CALL = Pattern.compile("(?<![\\w./-])mvn(?=\\s|$)");
    private static final Pattern MAVEN_IMAGE = Pattern.compile("(?<=\\b|\\s)maven:3[\\w.-]*");
    private static final Pattern JDK_IN_TAG =
            Pattern.compile("(?:jdk|temurin|openjdk|corretto|zulu|sapmachine|semeru)-?(\\d+)");
    private static final Set<Integer> IMAGE_JDKS = Set.of(17, 21, 25);

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<Finding> detect(ProjectState state, RuleContext ctx) {
        int jdk = ctx.minimumBuildJdk(state);
        List<Finding> findings = new ArrayList<>();
        for (String path : ctx.view().filesBelow(".github/workflows")) {
            if (path.endsWith(".yml") || path.endsWith(".yaml")) {
                load(state, ctx, path)
                        .ifPresent(f ->
                                fixGithub(f.text(), jdk, new ArrayList<>())
                                        .ifPresent(r -> findings.add(scoped(f, r))));
            }
        }
        for (String path :
                List.of(".gitlab-ci.yml", "Dockerfile", "Containerfile", "docker/Dockerfile")) {
            load(state, ctx, path)
                    .ifPresent(f ->
                            fixImageFile(f.text(), jdk).ifPresent(r -> findings.add(scoped(f, r))));
        }
        load(state, ctx, "Jenkinsfile")
                .filter(f -> f.text().matches("(?s).*tools\\s*\\{[^}]*maven.*"))
                .ifPresent(f ->
                        findings.add(
                                Finding.issue(
                                        "Jenkinsfile",
                                        "the pipeline selects a Maven tool installation by name;"
                                                + " make sure it provides Maven "
                                                + Target.MAVEN_VERSION
                                                + " and JDK "
                                                + jdk
                                                + ", or call ./mvnw")));
        return findings;
    }

    /**
     * A rewritten file text with the log messages describing the rewrite.
     *
     * @param text new text
     * @param messages what changed
     */
    record Rewrite(String text, List<String> messages) {}

    private static Optional<ProjectFile> load(ProjectState state, RuleContext ctx, String path) {
        ProjectFile inState = state.files().get(path);
        if (inState != null) {
            return inState.binary() ? Optional.empty() : Optional.of(inState);
        }
        return ctx.view()
                .read(path)
                .flatMap(bytes -> {
                    try {
                        DecodedText d = TextFiles.decode(path, bytes, /* xml= */ false);
                        return Optional.of(
                                new ProjectFile(
                                        path,
                                        d.text(),
                                        bytes,
                                        d.charset(),
                                        d.bom(),
                                        /* executable= */ false,
                                        FileScope.FIX_ONLY));
                    } catch (IllegalStateException e) {
                        return Optional.empty();
                    }
                });
    }

    private static Finding scoped(ProjectFile file, Rewrite rewrite) {
        return new Finding(
                file.path(),
                String.join("; ", rewrite.messages()),
                FindingType.CHANGE,
                new FileChange.PutFile(file.withText(rewrite.text())));
    }

    private static Optional<Rewrite> fixGithub(String text, int jdk, List<String> msgs) {
        if (!text.matches("(?s).*\\bmvnw?\\b.*")) {
            return Optional.empty();
        }
        Matcher m = JAVA_VERSION.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            int v = Integer.parseInt(m.group(4));
            if (v < jdk) {
                msgs.add("java-version " + (m.group(3) == null ? "" : "1.") + v + " -> " + jdk);
                m.appendReplacement(
                        sb, Matcher.quoteReplacement(m.group(1) + m.group(2) + jdk + m.group(5)));
            } else {
                m.appendReplacement(sb, Matcher.quoteReplacement(m.group()));
            }
        }
        m.appendTail(sb);
        String result = rewriteRunLines(sb.toString(), msgs);
        return result.equals(text) ? Optional.empty() : Optional.of(new Rewrite(result, msgs));
    }

    private static String rewriteRunLines(String text, List<String> msgs) {
        final String sep = TextFiles.dominantLineSeparator(text);
        List<String> out = new ArrayList<>();
        boolean changedMvn = false;
        boolean changedDebug = false;
        for (String line : text.split("\r?\n", -1)) {
            String l = line;
            boolean commandLine = l.contains("run:") || !l.contains(":");
            if (commandLine && MVN_CALL.matcher(l).find()) {
                l = MVN_CALL.matcher(l).replaceAll("./mvnw");
                changedMvn = true;
            }
            if (commandLine && l.contains("mvnw") && l.matches(".*\\s--debug(\\s.*|$)")) {
                l = l.replaceAll("\\s--debug(?=\\s|$)", " -X");
                changedDebug = true;
            }
            out.add(l);
        }
        if (changedMvn) {
            msgs.add("mvn -> ./mvnw (the runner's Maven 3 cannot read model 4.1.0 POMs)");
        }
        if (changedDebug) {
            msgs.add("--debug -> -X");
        }
        return String.join(sep, out);
    }

    private static Optional<Rewrite> fixImageFile(String text, int jdk) {
        if (!text.matches("(?s).*\\bmvnw?\\b.*")) {
            return Optional.empty();
        }
        List<String> msgs = new ArrayList<>();
        Matcher m = MAVEN_IMAGE.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            Matcher j = JDK_IN_TAG.matcher(m.group());
            int imageJdk = j.find() ? Integer.parseInt(j.group(1)) : jdk;
            int wanted =
                    IMAGE_JDKS.stream()
                            .filter(x -> x >= Math.max(jdk, imageJdk))
                            .min(Integer::compare)
                            .orElse(25);
            String image = "maven:" + Target.MAVEN_VERSION + "-eclipse-temurin-" + wanted;
            msgs.add(m.group() + " -> " + image);
            m.appendReplacement(sb, Matcher.quoteReplacement(image));
        }
        m.appendTail(sb);
        String result = sb.toString();
        if (result.contains("mvnw") || result.contains("mvn ")) {
            String replaced =
                    result.replaceAll("(?<=mvnw?\\s[^\\n]{0,200})\\s--debug(?=\\s|$)", " -X");
            if (!replaced.equals(result)) {
                msgs.add("--debug -> -X");
                result = replaced;
            }
        }
        return result.equals(text) ? Optional.empty() : Optional.of(new Rewrite(result, msgs));
    }
}

// =====================================================================================================================
// SECTION: RULES - fix rules (react to problems found by trial builds)
// =====================================================================================================================

/**
 * Minimum plugin versions imposed by other rules (e.g. the compiler version needed for {@code
 * <sources>}).
 */
final class PluginFloors {
    private PluginFloors() {}

    /**
     * Returns the floor for a plugin in a state.
     *
     * @param reactor reactor of the state
     * @param ga plugin key
     * @return minimum version, if a rule requires one
     */
    static Optional<String> of(Reactor reactor, String ga) {
        if (Objects.equals(ga, CompilerForSourcesRule.COMPILER)
                && CompilerForSourcesRule.usesTargetVersion(reactor)) {
            return Optional.of(Target.COMPILER_FOR_SOURCES);
        }
        return Knowledge.pluginMinimum(ga).map(KnownPluginMinimum::minVersion);
    }
}

/**
 * Tries newer versions of a plugin that fails or warns under Maven 4. Candidates: for each release
 * line above the version in use, the newest patch release of that line (patch releases are bug-fix
 * only); ascending; pre-releases only if the version in use or the floor is a pre-release. The fix
 * loop tries the lowest first and then narrows down to the lowest working one.
 */
final class PluginVersionSearchRule implements FixRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "plugin-version-search",
                    "Upgrade a plugin that fails or warns under Maven 4 to the lowest working"
                            + " version",
                    "Plugin upgrade policy (section 4): only plugins that fail or warn under Maven"
                        + " 4 are upgraded, to the lowest release line that works; versions come"
                        + " from maven-metadata.xml of the project's repositories.",
                    Sources.MIGRATION_GUIDE
                            + " (step 2: use Maven-4-specific plugin versions only where needed)",
                    RuleKind.PLUGIN_UPGRADE);

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<FixCandidate> candidates(Problem problem, ProjectState state, RuleContext ctx) {
        if (problem.pluginGa() == null || problem.kind() == ProblemKind.BYTECODE_CHANGE) {
            return List.of();
        }
        String ga = problem.pluginGa();
        Reactor reactor = ctx.reactor(state);
        String current = currentVersion(ga, reactor, ctx).orElse(null);
        List<String> versions = ctx.availableVersions(ga);
        if (current == null || versions.isEmpty()) {
            return List.of();
        }
        String floor = PluginFloors.of(reactor, ga).orElse(null);
        List<String> lines = releaseLines(versions, current, floor);
        List<FixCandidate> result = new ArrayList<>();
        for (String v : lines) {
            result.add(
                    new FixCandidate(
                            ga + " " + current + " -> " + v,
                            "plugin:" + ga,
                            /* needsNetwork= */ true,
                            s -> setVersion(s, ctx, ga, v)));
        }
        return result;
    }

    /**
     * Selects candidate versions: newest patch of each release line above {@code current},
     * ascending.
     *
     * @param versions all available versions
     * @param current version in use
     * @param floor minimum imposed by other rules, or null
     * @return candidate versions
     */
    static List<String> releaseLines(List<String> versions, String current, String floor) {
        boolean allowPre =
                MavenVersion.parse(current).isPreRelease()
                        || (floor != null && MavenVersion.parse(floor).isPreRelease());
        Map<String, String> newestPerLine = new LinkedHashMap<>();
        versions.stream()
                .filter(v -> MavenVersion.compare(v, current) > 0)
                .filter(v -> floor == null || MavenVersion.compare(v, floor) >= 0)
                .filter(v -> allowPre || !MavenVersion.parse(v).isPreRelease())
                .filter(v -> !v.toUpperCase(Locale.ROOT).contains("SNAPSHOT"))
                .sorted(MavenVersion::compare)
                .forEach(v -> newestPerLine.put(lineOf(v), v));
        return new ArrayList<>(newestPerLine.values());
    }

    private static String lineOf(String version) {
        String[] parts = version.split("[.-]");
        if (MavenVersion.parse(version).isPreRelease()) {
            return version;
        }
        return parts.length >= 2 ? parts[0] + "." + parts[1] : parts[0];
    }

    /**
     * Returns the version currently in use: the effective model's version, else the declared one.
     *
     * @param ga plugin key
     * @param reactor reactor
     * @param ctx context
     * @return version
     */
    static Optional<String> currentVersion(String ga, Reactor reactor, RuleContext ctx) {
        for (Pom pom : reactor.poms().values()) {
            for (XmlElement plugin : pom.allPlugins()) {
                if (pom.pluginKey(plugin).equals(ga)) {
                    Optional<VersionLocation> loc = VersionLocation.of(reactor, pom, plugin);
                    if (loc.isPresent() && !loc.get().value().contains("${")) {
                        return Optional.of(loc.get().value());
                    }
                }
            }
        }
        return ctx.effectiveModel()
                .flatMap(m ->
                        m.projects().stream()
                                .map(p -> p.plugins().get(ga))
                                .filter(Objects::nonNull)
                                .findFirst());
    }

    /**
     * Sets a plugin version: in every declaration that has one, else as a pluginManagement entry of
     * the root POM.
     *
     * @param state state
     * @param ctx context
     * @param ga plugin key
     * @param version new version
     * @return findings
     */
    static List<Finding> setVersion(
            ProjectState state, RuleContext ctx, String ga, String version) {
        List<Finding> findings =
                PluginEdits.setDeclaredVersions(
                        state,
                        ctx,
                        ga,
                        version,
                        "Maven 4 problem with the previous version",
                        /* onlyIfLower= */ false);
        if (!findings.isEmpty()) {
            return findings;
        }
        Reactor reactor = ctx.reactor(state);
        Pom root = reactor.poms().get(reactor.rootPath());
        return PluginEdits.manageVersion(
                        root,
                        ga,
                        version,
                        "pluginManagement: "
                                + ga
                                + " "
                                + version
                                + " (Maven 4 problem with the inherited version)")
                .map(List::of)
                .orElse(List.of());
    }
}

/**
 * Pins plugins of the default lifecycle bindings that Maven 4 warns about to the version Maven 4
 * already uses.
 */
final class DefaultBindingVersionRule implements FixRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "default-binding-versions",
                    "Pin default lifecycle plugins Maven 4 warns about to the version rc-7 uses",
                    "Maven 4 warns 'Version not locked for default bindings plugins [...]' when a"
                        + " project relies on the versions of the default lifecycle; pinning"
                        + " exactly the version rc-7 uses removes the warning without changing the"
                        + " build.",
                    Sources.WHATS_NEW
                            + " (Super POM default plugin versions); "
                            + Sources.LIFECYCLE_VERSIONS,
                    RuleKind.REQUIRED);
    private static final Pattern LIST =
            Pattern.compile("Version not locked for default bindings plugins \\[([^]]+)]");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<FixCandidate> candidates(Problem problem, ProjectState state, RuleContext ctx) {
        Matcher m = LIST.matcher(problem.message());
        if (problem.kind() != ProblemKind.WARNING || !m.find()) {
            return List.of();
        }
        List<String> plugins =
                Arrays.stream(m.group(1).split(","))
                        .map(String::trim)
                        .filter(Knowledge.LIFECYCLE_DEFAULTS::containsKey)
                        .toList();
        if (plugins.isEmpty()) {
            return List.of();
        }
        return List.of(
                new FixCandidate(
                        "pin " + plugins + " to the rc-7 default versions",
                        "default-bindings",
                        /* needsNetwork= */ false,
                        s -> {
                            List<Finding> all = new ArrayList<>();
                            ProjectState current = s;
                            for (String a : plugins) {
                                Reactor reactor = ctx.reactor(current);
                                Pom root = reactor.poms().get(reactor.rootPath());
                                String ga = Pom.DEFAULT_PLUGIN_GROUP + ":" + a;
                                Optional<Finding> f =
                                        PluginEdits.manageVersion(
                                                root,
                                                ga,
                                                Knowledge.LIFECYCLE_DEFAULTS.get(a),
                                                "pluginManagement: "
                                                        + ga
                                                        + " "
                                                        + Knowledge.LIFECYCLE_DEFAULTS.get(a)
                                                        + " (version Maven "
                                                        + Target.MAVEN_VERSION
                                                        + " uses by default)");
                                if (f.isPresent()) {
                                    all.add(f.get());
                                    current =
                                            FindingApplier.apply(current, List.of(f.get())).state();
                                }
                            }
                            return all.isEmpty() ? List.of() : List.of(collapse(s, current, all));
                        }));
    }

    private static Finding collapse(ProjectState before, ProjectState after, List<Finding> parts) {
        String path = parts.get(0).path();
        String oldText = before.text(path).orElseThrow();
        String newText = after.text(path).orElseThrow();
        return Finding.replaceText(
                path,
                parts.stream().map(Finding::message).collect(Collectors.joining("; ")),
                oldText,
                newText);
    }
}

/**
 * Upgrades a core extension (from {@code .mvn/extensions.xml} or {@code <build><extensions>}) that
 * fails or reports errors under Maven 4: newer release lines lowest first. For the Develocity /
 * Gradle Enterprise extension, whose Maven 4 support could not be verified, removal is the last
 * candidate (rc-7's mvnup removes it unconditionally).
 */
final class ExtensionVersionSearchRule implements FixRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "extension-version-search",
                    "Upgrade (or, for Develocity, finally remove) a core extension that fails under"
                            + " Maven 4",
                    "Extensions run inside Maven's core and are affected by Maven 4's API changes"
                        + " like plugins; the lowest newer release line that works is used. rc-7's"
                        + " mvnup removes the Develocity/Gradle Enterprise extension because it"
                        + " depends on org.slf4j.impl.SimpleLogger, which Maven 4 does not ship;"
                        + " here removal is only the last resort when no version works. Verified:"
                        + " develocity-maven-extension 1.21.6 reports an internal error under rc-7"
                        + " and breaks the maven-compiler-plugin 4 mojo lookup.",
                    Sources.MVNUP_SRC
                            + "../AbstractUpgradeGoal.java (fixIncompatibleExtensions); "
                            + Sources.EXPERIMENT,
                    RuleKind.PLUGIN_UPGRADE);
    private static final Set<String> REMOVABLE =
            Set.of(
                    "com.gradle:develocity-maven-extension",
                    "com.gradle:gradle-enterprise-maven-extension");
    private static final String EXTENSIONS = ".mvn/extensions.xml";

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<FixCandidate> candidates(Problem problem, ProjectState state, RuleContext ctx) {
        String text =
                (problem.message() + " " + String.join(" ", problem.details()))
                        .toLowerCase(Locale.ROOT);
        return declared(state).stream()
                .filter(d -> related(problem, text, d))
                .findFirst()
                .map(d -> candidatesFor(d, ctx))
                .orElse(List.of());
    }

    private static boolean related(Problem problem, String text, Declared d) {
        String[] ga = d.ga().split(":");
        boolean develocity =
                REMOVABLE.contains(d.ga())
                        && (text.contains("develocity") || text.contains("simplelogger"));
        return Objects.equals(problem.pluginGa(), d.ga())
                || text.contains(ga[0] + ".")
                || text.contains(ga[1])
                || develocity;
    }

    private static List<FixCandidate> candidatesFor(Declared d, RuleContext ctx) {
        String scope = "extension:" + d.ga();
        List<FixCandidate> result = new ArrayList<>();
        for (String v :
                PluginVersionSearchRule.releaseLines(
                        ctx.availableVersions(d.ga()), d.version(), null)) {
            result.add(
                    new FixCandidate(
                            d.ga() + " " + d.version() + " -> " + v,
                            scope,
                            /* needsNetwork= */ true,
                            s -> setVersion(s, d, v)));
        }
        if (REMOVABLE.contains(d.ga())) {
            result.add(
                    new FixCandidate(
                            "remove " + d.ga() + " from " + d.path(),
                            scope,
                            /* needsNetwork= */ false,
                            s -> remove(s, d)));
        }
        return result;
    }

    /**
     * A declared extension.
     *
     * @param path file declaring it
     * @param ga coordinates
     * @param version declared version
     */
    record Declared(String path, String ga, String version) {}

    private static List<Declared> declared(ProjectState state) {
        List<Declared> result = new ArrayList<>();
        List<String> files = new ArrayList<>(state.pomPaths());
        if (state.exists(EXTENSIONS)) {
            files.add(0, EXTENSIONS);
        }
        for (String f : files) {
            XmlDocument doc = XmlDocument.parse(state.text(f).orElseThrow());
            for (XmlElement e : extensionElements(doc, f)) {
                String v = doc.childText(e, "version");
                if (v != null && !v.contains("${")) {
                    result.add(
                            new Declared(
                                    f,
                                    doc.childText(e, "groupId")
                                            + ":"
                                            + doc.childText(e, "artifactId"),
                                    v));
                }
            }
        }
        return result;
    }

    private static List<XmlElement> extensionElements(XmlDocument doc, String file) {
        if (Objects.equals(file, EXTENSIONS)) {
            return doc.root().children("extension");
        }
        return doc.root()
                .path("build", "extensions")
                .map(e -> e.children("extension"))
                .orElse(List.of());
    }

    private static List<Finding> setVersion(ProjectState state, Declared d, String version) {
        XmlDocument doc = XmlDocument.parse(state.text(d.path()).orElseThrow());
        XmlEditor ed = new XmlEditor(doc);
        for (XmlElement e : extensionElements(doc, d.path())) {
            if ((doc.childText(e, "groupId") + ":" + doc.childText(e, "artifactId"))
                    .equals(d.ga())) {
                e.child("version").ifPresent(v -> ed.setText(v, version));
            }
        }
        return ed.hasEdits()
                ? List.of(
                        Finding.edit(
                                d.path(),
                                "extension " + d.ga() + " " + d.version() + " -> " + version,
                                ed))
                : List.of();
    }

    private static List<Finding> remove(ProjectState state, Declared d) {
        XmlDocument doc = XmlDocument.parse(state.text(d.path()).orElseThrow());
        XmlEditor ed = new XmlEditor(doc);
        for (XmlElement e : extensionElements(doc, d.path())) {
            if ((doc.childText(e, "groupId") + ":" + doc.childText(e, "artifactId"))
                    .equals(d.ga())) {
                ed.remove(e);
            }
        }
        return ed.hasEdits()
                ? List.of(
                        Finding.edit(
                                d.path(),
                                "removed extension "
                                        + d.ga()
                                        + " (no version works with Maven "
                                        + Target.MAVEN_VERSION
                                        + ")",
                                ed))
                : List.of();
    }
}

/**
 * Excludes binary files from resource filtering when the resources plugin fails decoding them as
 * UTF-8.
 */
final class FilteredBinaryResourceRule implements FixRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "filtered-binary-resources",
                    "Exclude binary file extensions from resource filtering",
                    "Maven 4 decodes filtered resources strictly as UTF-8, so binary files in a"
                        + " filtered directory fail with MalformedInputException; mvnup adds"
                        + " nonFilteredFileExtensions. Only extensions present in filtered resource"
                        + " directories are added (the files are copied unfiltered, as Maven 3"
                        + " effectively did).",
                    Sources.MVNUP_SRC + "ResourceFilteringStrategy.java (apache/maven#12455)",
                    RuleKind.REQUIRED);
    private static final Set<String> BINARY =
            Set.of(
                    "xlsx",
                    "xls",
                    "docx",
                    "doc",
                    "pptx",
                    "pdf",
                    "zip",
                    "tar",
                    "gz",
                    "jar",
                    "class",
                    "so",
                    "dll",
                    "exe",
                    "png",
                    "jpg",
                    "jpeg",
                    "gif",
                    "bmp",
                    "ico",
                    "ttf",
                    "otf",
                    "woff",
                    "woff2",
                    "eot",
                    "keystore",
                    "jks",
                    "p12",
                    "pfx",
                    "bin");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<FixCandidate> candidates(Problem problem, ProjectState state, RuleContext ctx) {
        String all = problem.message() + " " + String.join(" ", problem.details());
        if (!all.contains("MalformedInputException")
                || !Objects.equals(
                        problem.pluginGa(), Pom.DEFAULT_PLUGIN_GROUP + ":maven-resources-plugin")) {
            return List.of();
        }
        Set<String> extensions = new TreeSet<>();
        for (String file : ctx.view().filesBelow("")) {
            String lower = file.toLowerCase(Locale.ROOT);
            int dot = lower.lastIndexOf('.');
            if (lower.contains("src/")
                    && lower.contains("resources")
                    && dot > 0
                    && BINARY.contains(lower.substring(dot + 1))) {
                extensions.add(lower.substring(dot + 1));
            }
        }
        if (extensions.isEmpty()) {
            return List.of();
        }
        return List.of(
                new FixCandidate(
                        "add nonFilteredFileExtensions " + extensions,
                        "plugin:maven-resources-plugin-config",
                        /* needsNetwork= */ false,
                        s -> configure(s, ctx, extensions)));
    }

    private static List<Finding> configure(
            ProjectState state, RuleContext ctx, Set<String> extensions) {
        Reactor reactor = ctx.reactor(state);
        Pom root = reactor.poms().get(reactor.rootPath());
        String ga = Pom.DEFAULT_PLUGIN_GROUP + ":maven-resources-plugin";
        List<XmlSnippet> ext =
                extensions.stream()
                        .map(e -> XmlSnippet.leaf("nonFilteredFileExtension", e))
                        .toList();
        XmlSnippet config =
                XmlSnippet.element(
                        "configuration", XmlSnippet.element("nonFilteredFileExtensions", ext));
        XmlEditor ed = new XmlEditor(root.doc());
        Optional<XmlElement> managed =
                root.root()
                        .path("build", "pluginManagement", "plugins")
                        .flatMap(ps ->
                                ps.children("plugin").stream()
                                        .filter(p -> root.pluginKey(p).equals(ga))
                                        .findFirst());
        if (managed.isPresent()) {
            Optional<XmlElement> c = managed.get().child("configuration");
            if (c.isPresent() && c.get().child("nonFilteredFileExtensions").isPresent()) {
                return List.of();
            }
            if (c.isPresent()) {
                ed.insertChild(c.get(), null, XmlSnippet.element("nonFilteredFileExtensions", ext));
            } else {
                ed.insertChild(managed.get(), null, config);
            }
            return List.of(
                    Finding.edit(
                            root.path(),
                            "maven-resources-plugin: nonFilteredFileExtensions " + extensions,
                            ed));
        }
        String version =
                PluginVersionSearchRule.currentVersion(ga, reactor, ctx)
                        .orElse(Knowledge.LIFECYCLE_DEFAULTS.get("maven-resources-plugin"));
        Optional<Finding> f =
                PluginEdits.manageVersion(
                        root, ga, version, "pluginManagement entry for maven-resources-plugin");
        if (f.isEmpty()) {
            return List.of();
        }
        ProjectState withEntry = FindingApplier.apply(state, List.of(f.get())).state();
        List<Finding> second = configure(withEntry, ctx, extensions);
        String finalText =
                second.isEmpty()
                        ? withEntry.text(root.path()).orElseThrow()
                        : FindingApplier.apply(withEntry, second)
                                .state()
                                .text(root.path())
                                .orElseThrow();
        return List.of(
                Finding.replaceText(
                        root.path(),
                        "maven-resources-plugin: nonFilteredFileExtensions " + extensions,
                        state.text(root.path()).orElseThrow(),
                        finalText));
    }
}

/**
 * Replaces invalid characters in {@code Automatic-Module-Name} manifest entries when the archiver
 * rejects them.
 */
final class AutomaticModuleNameRule implements FixRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "automatic-module-name",
                    "Make Automatic-Module-Name entries valid Java module names",
                    "maven-archiver 3.3.0+ (used by the plugin versions Maven 4 runs) rejects"
                        + " invalid module names (MSHARED-773); the JVM could not use such a name"
                        + " either. Dashes and other invalid characters become dots.",
                    Sources.MVNUP_SRC + "ModuleNameFixStrategy.java (apache/maven#12984)",
                    RuleKind.REQUIRED);

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<FixCandidate> candidates(Problem problem, ProjectState state, RuleContext ctx) {
        String all = problem.message() + " " + String.join(" ", problem.details());
        if (!all.toLowerCase(Locale.ROOT).contains("automatic-module-name")
                && !all.toLowerCase(Locale.ROOT).contains("module name")) {
            return List.of();
        }
        return List.of(
                new FixCandidate(
                        "sanitize Automatic-Module-Name entries",
                        "manifest:Automatic-Module-Name",
                        /* needsNetwork= */ false,
                        s ->
                                PomRules.eachPom(
                                        s,
                                        ctx,
                                        (pom, ed, reactor) -> {
                                            List<String> msgs = new ArrayList<>();
                                            for (XmlElement e : pom.root().descendants()) {
                                                if (Objects.equals(
                                                                e.localName(),
                                                                "Automatic-Module-Name")
                                                        && e.children().isEmpty()) {
                                                    String value = pom.doc().textOf(e);
                                                    String fixed = sanitize(value);
                                                    if (!fixed.equals(value)
                                                            && !value.contains("${")) {
                                                        ed.setText(e, fixed);
                                                        msgs.add(
                                                                "Automatic-Module-Name "
                                                                        + value
                                                                        + " -> "
                                                                        + fixed);
                                                    }
                                                }
                                            }
                                            return msgs;
                                        })));
    }

    /**
     * Turns a string into a valid module name: invalid characters become dots, repeated dots
     * collapse.
     *
     * @param name original name
     * @return a valid module name
     */
    static String sanitize(String name) {
        String s = name.replaceAll("[^A-Za-z0-9_.$]", ".").replaceAll("\\.{2,}", ".");
        s = s.replaceAll("^\\.|\\.$", "");
        StringBuilder sb = new StringBuilder();
        for (String part : s.split("\\.")) {
            if (part.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append('.');
            }
            sb.append(
                    Character.isJavaIdentifierStart(part.charAt(0))
                                    && !SourceVersion.isKeyword(part)
                            ? part
                            : "_" + part);
        }
        return sb.toString();
    }
}

/**
 * Adds the standalone Nashorn engine to maven-antrun-plugin when inline JavaScript fails on JDK
 * 15+.
 */
final class AntrunNashornRule implements FixRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "antrun-nashorn",
                    "Add org.openjdk.nashorn:nashorn-core to maven-antrun-plugin for <script"
                            + " language=\"javascript\">",
                    "Maven 4 needs JDK 17, which no longer contains Nashorn (removed in JDK 15);"
                        + " antrun's JavaScript runs inside Maven's JVM, so toolchains cannot help."
                        + " The standalone Nashorn "
                            + Knowledge.NASHORN_VERSION
                            + " restores it.",
                    Sources.MVNUP_SRC + "NashornCompatibilityStrategy.java (apache/maven#12988)",
                    RuleKind.REQUIRED);
    private static final String JAVASCRIPT = "javascript";
    private static final String ANTRUN = Pom.DEFAULT_PLUGIN_GROUP + ":maven-antrun-plugin";

    /** Returns true if an antrun declaration contains {@code <script language="javascript">}. */
    private static boolean usesJavascript(XmlElement plugin) {
        return plugin.descendants().stream()
                .filter(e -> Objects.equals(e.localName(), "script"))
                .flatMap(e -> e.attribute("language").stream())
                .anyMatch(a -> JAVASCRIPT.equalsIgnoreCase(a.value()));
    }

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<FixCandidate> candidates(Problem problem, ProjectState state, RuleContext ctx) {
        String all = problem.message() + " " + String.join(" ", problem.details());
        if (!all.contains("script engine for javascript")
                && !(all.contains("javascript") && Objects.equals(problem.pluginGa(), ANTRUN))) {
            return List.of();
        }
        return List.of(
                new FixCandidate(
                        "add nashorn-core " + Knowledge.NASHORN_VERSION + " to maven-antrun-plugin",
                        "plugin:" + ANTRUN + ":deps",
                        /* needsNetwork= */ true,
                        s ->
                                PomRules.eachPom(
                                        s,
                                        ctx,
                                        (pom, ed, reactor) -> {
                                            List<String> msgs = new ArrayList<>();
                                            for (XmlElement plugin : pom.allPlugins()) {
                                                boolean js = usesJavascript(plugin);
                                                if (!Objects.equals(pom.pluginKey(plugin), ANTRUN)
                                                        || !js
                                                        || pom.doc()
                                                                .source(plugin)
                                                                .contains("nashorn-core")) {
                                                    continue;
                                                }
                                                XmlSnippet dep =
                                                        XmlSnippet.element(
                                                                "dependency",
                                                                XmlSnippet.leaf(
                                                                        "groupId",
                                                                        "org.openjdk.nashorn"),
                                                                XmlSnippet.leaf(
                                                                        "artifactId",
                                                                        "nashorn-core"),
                                                                XmlSnippet.leaf(
                                                                        "version",
                                                                        Knowledge.NASHORN_VERSION));
                                                Optional<XmlElement> deps =
                                                        plugin.child("dependencies");
                                                if (deps.isPresent()) {
                                                    ed.insertChild(deps.get(), null, dep);
                                                } else {
                                                    ed.insertChildOrdered(
                                                            plugin,
                                                            XmlSnippet.element("dependencies", dep),
                                                            PomRules.PLUGIN_ORDER);
                                                }
                                                msgs.add(
                                                        "maven-antrun-plugin: added dependency"
                                                            + " org.openjdk.nashorn:nashorn-core:"
                                                                + Knowledge.NASHORN_VERSION);
                                            }
                                            return msgs;
                                        })));
    }
}

/**
 * Allows the model 4.1.0 namespace in the project's NoHttp Checkstyle configuration when the NoHttp
 * check rejects it in a trial build. Maven 4 only accepts the namespace with {@code http://} (it is
 * an identifier, never fetched), and NoHttp's built-in allowlist contains the 4.0.0 namespace but
 * no 4.1.0 one in any release. The configuration file is outside the always-in-scope set, so only
 * the one allowlist pattern is added, mirroring the built-in 4.0.0 entry.
 */
final class NoHttpModelNamespaceRule implements FixRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "nohttp-model-namespace",
                    "Allow the model 4.1.0 namespace in NoHttp Checkstyle configurations",
                    "The NoHttp check fails the build on the http:// namespace of model 4.1.0 POMs:"
                        + " its built-in allowlist has ^http://maven\\.apache\\.org/POM/4\\.0\\.0.*"
                        + " but no 4.1.0 entry (latest release 0.0.11), and Maven 4 accepts no"
                        + " https:// namespace. NoHttpCheck adds the patterns of an 'allowlist'"
                        + " property to the built-in list, so adding the 4.1.0 equivalent of the"
                        + " built-in entry allows exactly that namespace and changes nothing else"
                        + " the check reports.",
                    Sources.NOHTTP_CHECK
                            + "; "
                            + Sources.NOHTTP_ALLOWLIST
                            + "; "
                            + Sources.WHATS_NEW,
                    RuleKind.SCOPED_FIX);

    /**
     * The 4.1.0 counterpart of NoHttp's built-in {@code ^http://maven\.apache\.org/POM/4\.0\.0.*}.
     */
    static final String PATTERN = "^http://maven\\.apache\\.org/POM/4\\.1\\.0.*";

    private static final String NOHTTP_GROUP = "io.spring.nohttp";
    private static final String CHECK_SUFFIX = ".NoHttpCheck";
    private static final Set<String> LIST_PROPERTIES = Set.of("allowlist", "whitelist");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<FixCandidate> candidates(Problem problem, ProjectState state, RuleContext ctx) {
        String all = problem.message() + " " + String.join(" ", problem.details());
        if (!all.contains("NoHttp") || !all.contains(Target.MODEL_NAMESPACE)) {
            return List.of();
        }
        Set<String> configs = new TreeSet<>();
        for (Pom pom : ctx.reactor(state).poms().values()) {
            configs.addAll(configLocations(pom));
        }
        List<ProjectFile> fixable =
                configs.stream()
                        .map(path -> load(state, ctx, path))
                        .flatMap(Optional::stream)
                        .filter(f -> parse(f).map(d -> !modulesToFix(d).isEmpty()).orElse(false))
                        .toList();
        if (fixable.isEmpty()) {
            return List.of();
        }
        List<String> paths = fixable.stream().map(ProjectFile::path).toList();
        return List.of(
                new FixCandidate(
                        "allow " + Target.MODEL_NAMESPACE + " in the NoHttp allowlist of " + paths,
                        "nohttp-allowlist",
                        /* needsNetwork= */ false,
                        s -> fixable.stream().map(NoHttpModelNamespaceRule::allow).toList()));
    }

    /**
     * Returns the project-relative Checkstyle configuration files of the plugins in a POM that
     * depend on NoHttp. Locations are resolved against the POM's directory, as
     * maven-checkstyle-plugin does; URLs, classpath resources, absolute paths and unresolved
     * expressions are skipped.
     *
     * @param pom a reactor POM
     * @return relative paths (the files may not exist)
     */
    static List<String> configLocations(Pom pom) {
        List<String> result = new ArrayList<>();
        for (XmlElement plugin : pom.allPlugins()) {
            boolean usesNoHttp =
                    plugin.path("dependencies").stream()
                            .flatMap(d -> d.children("dependency").stream())
                            .anyMatch(d ->
                                    Objects.equals(
                                            pom.doc().childText(d, "groupId"), NOHTTP_GROUP));
            if (!usesNoHttp) {
                continue;
            }
            for (XmlElement e : plugin.descendants()) {
                if (Objects.equals(e.localName(), "configLocation")) {
                    resolve(pom, pom.doc().textOf(e).trim()).ifPresent(result::add);
                }
            }
        }
        return result;
    }

    private static Optional<String> resolve(Pom pom, String location) {
        String value = location;
        for (String basedir : List.of("${basedir}", "${project.basedir}")) {
            if (value.startsWith(basedir)) {
                value = value.substring(basedir.length()).replaceFirst("^[/\\\\]", "");
            }
        }
        value = value.replace('\\', '/');
        boolean external =
                value.isEmpty()
                        || value.contains("${")
                        || value.contains(":")
                        || value.startsWith("/");
        return external
                ? Optional.empty()
                : Optional.of(PathNames.normalize(PathNames.join(pom.dir(), value)));
    }

    private static Optional<ProjectFile> load(ProjectState state, RuleContext ctx, String path) {
        ProjectFile inState = state.files().get(path);
        if (inState != null) {
            return inState.binary() ? Optional.empty() : Optional.of(inState);
        }
        return ctx.view().read(path).flatMap(bytes -> decode(path, bytes));
    }

    /** Decodes a configuration file read from disk; empty if its bytes are not valid text. */
    private static Optional<ProjectFile> decode(String path, byte[] bytes) {
        try {
            DecodedText d = TextFiles.decode(path, bytes, /* xml= */ true);
            return Optional.of(
                    new ProjectFile(
                            path,
                            d.text(),
                            bytes,
                            d.charset(),
                            d.bom(),
                            /* executable= */ false,
                            FileScope.FIX_ONLY));
        } catch (IllegalStateException e) {
            return Optional.empty();
        }
    }

    /**
     * Returns the NoHttpCheck modules of a Checkstyle configuration that have no inline allowlist
     * yet. Modules with an inline list are left alone: a second pattern cannot be added to an
     * attribute value without guessing its line format.
     *
     * @param doc the parsed configuration file
     * @return modules to extend
     */
    static List<XmlElement> modulesToFix(XmlDocument doc) {
        List<XmlElement> result = new ArrayList<>();
        for (XmlElement e : doc.root().descendants()) {
            boolean check =
                    Objects.equals(e.localName(), "module")
                            && e.attribute("name")
                                    .map(a -> a.value().trim().endsWith(CHECK_SUFFIX))
                                    .orElse(false);
            boolean hasList =
                    e.children("property").stream()
                            .flatMap(p -> p.attribute("name").stream())
                            .anyMatch(a -> LIST_PROPERTIES.contains(a.value().trim()));
            if (check && !hasList) {
                result.add(e);
            }
        }
        return result;
    }

    /** Parses a configuration file; empty if it is not well-formed XML. */
    private static Optional<XmlDocument> parse(ProjectFile file) {
        try {
            return Optional.of(XmlDocument.parse(file.text()));
        } catch (XmlException e) {
            return Optional.empty();
        }
    }

    private static Finding allow(ProjectFile file) {
        XmlDocument doc = XmlDocument.parse(file.text());
        XmlEditor ed = new XmlEditor(doc);
        for (XmlElement module : modulesToFix(doc)) {
            ed.insertChild(
                    module,
                    null,
                    XmlSnippet.verbatim(
                            "property",
                            "<property name=\"allowlist\" value=\"" + PATTERN + "\"/>"));
        }
        return new Finding(
                file.path(),
                "NoHttpCheck: added allowlist property " + PATTERN + " (model 4.1.0 namespace)",
                FindingType.CHANGE,
                new FileChange.PutFile(file.withText(ed.result())));
    }
}

// =====================================================================================================================
// SECTION: Rule registry - the only list to edit when adding, reordering or removing a rule
// =====================================================================================================================

/**
 * The central registry. Migration rules run in this order, repeatedly, until none of them finds
 * anything; fix rules are asked in this order for candidates for each problem a trial build
 * reports.
 */
final class RuleRegistry {
    private RuleRegistry() {}

    /**
     * Returns all migration rules in application order. The order only matters for readability of
     * the change log: the engine repeats all rules until a fixpoint is reached.
     *
     * @return migration rules
     */
    static List<MigrationRule> migrationRules() {
        return List.of(
                // .mvn, wrapper and command-line configuration
                new WrapperRule(),
                new MavenConfigRule(),
                new JvmConfigRule(),
                // plugins and extensions that must change for Maven 4
                new KnownPluginMinimumRule(),
                new InheritedPluginMinimumRule(),
                new OsDetectorRule(),
                // constructs Maven 4 rejects or no longer interpolates
                new CombineAttributeRule(),
                new DuplicateElementRule(),
                new DuplicateDeclarationRule(),
                new DeprecatedExpressionRule(),
                new ParentRelativePathRule(),
                new PhaseAliasRule(),
                new EnforcerMavenVersionRule(),
                // model 4.1.0 and the features that build on it
                new ModelVersionRule(),
                new SubprojectsRule(),
                new RootAttributeRule(),
                new CompilerTargetFloorRule(),
                new BuildSourcesRule(),
                new CompilerForSourcesRule(),
                new EnforcerJavaVersionRule(),
                new BomPackagingRule(),
                new ParentInferenceRule(),
                new ReactorDependencyVersionRule(),
                // removals made possible by Maven 4
                new DefaultEncodingRule(),
                new FlattenCiFriendlyRule(),
                new ReactorManagedDependencyRule(),
                new SubprojectDiscoveryRule(),
                new ModelVersionElementRule(),
                // reported only, never applied
                new HttpRepositoryRule(),
                // files outside the always-in-scope set (fixes only)
                new CiBuildEnvironmentRule());
    }

    /**
     * Returns all fix rules. For each problem the first rule that returns candidates handles it.
     *
     * @return fix rules
     */
    static List<FixRule> fixRules() {
        return List.of(
                new DefaultBindingVersionRule(),
                new ExtensionVersionSearchRule(),
                new FilteredBinaryResourceRule(),
                new AutomaticModuleNameRule(),
                new AntrunNashornRule(),
                new NoHttpModelNamespaceRule(),
                new PluginVersionSearchRule());
    }
}

// =====================================================================================================================
// SECTION: Effective model (output of help:effective-pom), used by rules and by --verify
// =====================================================================================================================

/**
 * The semantic content of one project's effective POM.
 *
 * @param id {@code groupId:artifactId}
 * @param version project version
 * @param properties effective properties
 * @param dependencies {@code g:a:type:classifier} to {@code version|scope}
 * @param managedDependencies managed dependencies in the same format
 * @param plugins {@code g:a} of build/plugins to version
 * @param managedPlugins {@code g:a} of build/pluginManagement to version
 * @param pluginConfigurations {@code g:a} to a canonical form of configuration and executions
 * @param repositories repository id to URL (repositories and pluginRepositories, prefixed)
 */
record EffectiveProject(
        String id,
        String version,
        Map<String, String> properties,
        Map<String, String> dependencies,
        Map<String, String> managedDependencies,
        Map<String, String> plugins,
        Map<String, String> managedPlugins,
        Map<String, String> pluginConfigurations,
        Map<String, String> repositories) {}

/**
 * All projects of an effective POM file.
 *
 * @param projects projects in file order
 */
record EffectiveModel(List<EffectiveProject> projects) {

    /**
     * Parses the file written by {@code help:effective-pom -Doutput=...} (single {@code <project>}
     * or {@code <projects>}).
     *
     * @param text file content
     * @return the model
     */
    static EffectiveModel parse(String text) {
        XmlDocument doc = XmlDocument.parse(text);
        List<XmlElement> projects =
                Objects.equals(doc.root().localName(), "projects")
                        ? doc.root().children("project")
                        : List.of(doc.root());
        List<EffectiveProject> result = new ArrayList<>();
        for (XmlElement p : projects) {
            result.add(project(doc, p));
        }
        return new EffectiveModel(List.copyOf(result));
    }

    /**
     * Returns the project with an id.
     *
     * @param id {@code groupId:artifactId}
     * @return the project
     */
    Optional<EffectiveProject> project(String id) {
        return projects.stream().filter(p -> p.id().equals(id)).findFirst();
    }

    private static EffectiveProject project(XmlDocument doc, XmlElement p) {
        final String id = doc.childText(p, "groupId") + ":" + doc.childText(p, "artifactId");
        Map<String, String> props = new TreeMap<>();
        p.child("properties")
                .ifPresent(
                        ps -> ps.children().forEach(e -> props.put(e.localName(), doc.textOf(e))));
        final Map<String, String> deps = dependencies(doc, p.child("dependencies").orElse(null));
        final Map<String, String> managed =
                dependencies(doc, p.path("dependencyManagement", "dependencies").orElse(null));
        Map<String, String> plugins = new TreeMap<>();
        Map<String, String> configs = new TreeMap<>();
        p.path("build", "plugins")
                .ifPresent(ps ->
                        ps.children("plugin")
                                .forEach(pl -> {
                                    String key = pluginKey(doc, pl);
                                    plugins.put(key, doc.childText(pl, "version"));
                                    configs.put(
                                            key,
                                            canonical(doc, pl.child("configuration").orElse(null))
                                                    + "|"
                                                    + canonical(
                                                            doc,
                                                            pl.child("executions").orElse(null)));
                                }));
        Map<String, String> managedPlugins = new TreeMap<>();
        p.path("build", "pluginManagement", "plugins")
                .ifPresent(ps ->
                        ps.children("plugin")
                                .forEach(pl ->
                                        managedPlugins.put(
                                                pluginKey(doc, pl), doc.childText(pl, "version"))));
        Map<String, String> repos = new TreeMap<>();
        for (String section : List.of("repositories", "pluginRepositories")) {
            p.child(section)
                    .ifPresent(rs ->
                            rs.children()
                                    .forEach(r ->
                                            repos.put(
                                                    section + ":" + doc.childText(r, "id"),
                                                    doc.childText(r, "url"))));
        }
        return new EffectiveProject(
                id,
                doc.childText(p, "version"),
                props,
                deps,
                managed,
                plugins,
                managedPlugins,
                configs,
                repos);
    }

    private static String pluginKey(XmlDocument doc, XmlElement plugin) {
        String g = doc.childText(plugin, "groupId");
        return (g == null ? Pom.DEFAULT_PLUGIN_GROUP : g)
                + ":"
                + doc.childText(plugin, "artifactId");
    }

    private static Map<String, String> dependencies(XmlDocument doc, XmlElement container) {
        Map<String, String> result = new TreeMap<>();
        if (container == null) {
            return result;
        }
        for (XmlElement d : container.children("dependency")) {
            String type = Objects.requireNonNullElse(doc.childText(d, "type"), "jar");
            String classifier = Objects.requireNonNullElse(doc.childText(d, "classifier"), "");
            String scope = Objects.requireNonNullElse(doc.childText(d, "scope"), "compile");
            result.put(
                    doc.childText(d, "groupId")
                            + ":"
                            + doc.childText(d, "artifactId")
                            + ":"
                            + type
                            + ":"
                            + classifier,
                    doc.childText(d, "version") + "|" + scope);
        }
        return result;
    }

    /**
     * Canonical text of a subtree: element names and trimmed texts, ignoring whitespace and
     * comments.
     *
     * @param doc document
     * @param e element or null
     * @return canonical form
     */
    static String canonical(XmlDocument doc, XmlElement e) {
        if (e == null) {
            return "";
        }
        if (e.children().isEmpty()) {
            return e.localName() + "=" + doc.textOf(e);
        }
        StringBuilder sb = new StringBuilder(e.localName()).append('{');
        for (XmlElement c : e.children()) {
            sb.append(canonical(doc, c)).append(';');
        }
        return sb.append('}').toString();
    }
}

// =====================================================================================================================
// SECTION: Environment (JDKs, settings.xml, repositories, local repository, git). Everything here
// only reads, except
// HTTP requests, whose responses are kept in memory.
// =====================================================================================================================

/**
 * An installed JDK.
 *
 * @param home installation directory
 * @param feature feature version (e.g. 17)
 * @param origin where it was found (JAVA_HOME, PATH, toolchains.xml, --jdk)
 */
record Jdk(Path home, int feature, String origin) {}

/** Finds installed JDKs. */
final class JdkFinder {
    private static final Pattern RELEASE_VERSION = Pattern.compile("JAVA_VERSION=\"?([0-9._]+)");

    private JdkFinder() {}

    /**
     * Finds JDKs from explicit options, JAVA_HOME, the PATH and {@code ~/.m2/toolchains.xml}.
     *
     * @param explicit homes given with {@code --jdk}
     * @param env environment variables
     * @param userHome the user's home directory
     * @return distinct JDKs, sorted by feature version
     */
    static List<Jdk> find(List<Path> explicit, Map<String, String> env, Path userHome) {
        Map<Path, Jdk> found = new LinkedHashMap<>();
        explicit.forEach(
                p -> probe(p, "--jdk").ifPresent(j -> found.putIfAbsent(norm(j.home()), j)));
        Optional.ofNullable(env.get("JAVA_HOME"))
                .map(Paths::get)
                .flatMap(p -> probe(p, "JAVA_HOME"))
                .ifPresent(j -> found.putIfAbsent(norm(j.home()), j));
        for (String dir :
                Objects.requireNonNullElse(env.get("PATH"), env.getOrDefault("Path", ""))
                        .split(File.pathSeparator)) {
            if (dir.isBlank()) {
                continue;
            }
            for (String exe : List.of("java", "java.exe")) {
                Path java = Paths.get(dir.trim()).resolve(exe);
                if (Files.isRegularFile(java)) {
                    Path home = resolveHome(java);
                    probe(home, "PATH").ifPresent(j -> found.putIfAbsent(norm(j.home()), j));
                }
            }
        }
        toolchainJdks(userHome.resolve(".m2").resolve("toolchains.xml"))
                .forEach(j -> found.putIfAbsent(norm(j.home()), j));
        List<Jdk> result = new ArrayList<>(found.values());
        result.sort(Comparator.comparingInt(Jdk::feature));
        return result;
    }

    /**
     * Returns the JDKs declared in a toolchains.xml (read only); an unreadable file yields none.
     */
    private static List<Jdk> toolchainJdks(Path toolchains) {
        if (!Files.isRegularFile(toolchains)) {
            return List.of();
        }
        try {
            XmlDocument doc =
                    XmlDocument.parse(
                            TextFiles.decode(
                                            "toolchains.xml",
                                            Files.readAllBytes(toolchains),
                                            /* xml= */ true)
                                    .text());
            return doc.root().children("toolchain").stream()
                    .filter(tc -> Objects.equals(doc.childText(tc, "type"), "jdk"))
                    .flatMap(tc ->
                            tc
                                    .path("configuration", "jdkHome")
                                    .map(doc::textOf)
                                    .map(Paths::get)
                                    .flatMap(p -> probe(p, "toolchains.xml"))
                                    .stream())
                    .toList();
        } catch (IOException | XmlException | IllegalStateException e) {
            return List.of();
        }
    }

    /**
     * Picks the JDK for trial builds: the lowest one that satisfies the minimum, else the newest
     * available.
     *
     * @param jdks candidates
     * @param minimum minimum feature version
     * @return chosen JDK
     */
    static Optional<Jdk> choose(List<Jdk> jdks, int minimum) {
        Optional<Jdk> satisfying =
                jdks.stream()
                        .filter(j -> j.feature() >= minimum)
                        .min(Comparator.comparingInt(Jdk::feature));
        return satisfying.isPresent()
                ? satisfying
                : jdks.stream().max(Comparator.comparingInt(Jdk::feature));
    }

    private static Path norm(Path p) {
        try {
            return p.toRealPath();
        } catch (IOException e) {
            return p.toAbsolutePath().normalize();
        }
    }

    private static Path resolveHome(Path javaExe) {
        Path real = norm(javaExe);
        Path bin = real.getParent();
        return bin == null || bin.getParent() == null ? real : bin.getParent();
    }

    /**
     * Reads the feature version of a JDK from its {@code release} file, or by running {@code java
     * -version}.
     *
     * @param home JDK home
     * @param origin where the path came from
     * @return the JDK, if it is one
     */
    static Optional<Jdk> probe(Path home, String origin) {
        Path release = home.resolve("release");
        try {
            if (Files.isRegularFile(release)) {
                Matcher m =
                        RELEASE_VERSION.matcher(
                                Files.readString(release, StandardCharsets.ISO_8859_1));
                if (m.find() && Files.isDirectory(home.resolve("bin"))) {
                    return Optional.of(new Jdk(home, Knowledge.javaFeature(m.group(1)), origin));
                }
            }
        } catch (IOException e) {
            return Optional.empty();
        }
        return Optional.empty();
    }
}

/**
 * The parts of {@code settings.xml} needed to reach repositories (read only).
 *
 * @param localRepository local repository directory
 * @param mirrors mirrors in declaration order
 * @param servers credentials by server id
 * @param proxy active HTTP proxy, or null
 * @param repositories repositories of active settings profiles
 */
record MavenSettings(
        Path localRepository,
        List<Mirror> mirrors,
        Map<String, Credentials> servers,
        Proxy proxy,
        List<Repository> repositories) {

    /**
     * A mirror definition.
     *
     * @param id mirror id
     * @param url mirror URL
     * @param mirrorOf mirrorOf expression
     */
    record Mirror(String id, String url, String mirrorOf) {}

    /**
     * Credentials of a server.
     *
     * @param username user name
     * @param password password (encrypted passwords are not supported and treated as absent)
     */
    record Credentials(String username, String password) {}

    /**
     * An HTTP proxy.
     *
     * @param host host name
     * @param port port
     */
    record Proxy(String host, int port) {}

    /**
     * Loads settings; missing or unreadable files yield defaults.
     *
     * @param settingsFile user settings file
     * @param userHome user home
     * @return settings
     */
    static MavenSettings load(Path settingsFile, Path userHome) {
        Path defaultRepo = userHome.resolve(".m2").resolve("repository");
        if (!Files.isRegularFile(settingsFile)) {
            return new MavenSettings(defaultRepo, List.of(), Map.of(), null, List.of());
        }
        try {
            XmlDocument doc =
                    XmlDocument.parse(
                            TextFiles.decode(
                                            "settings.xml",
                                            Files.readAllBytes(settingsFile),
                                            /* xml= */ true)
                                    .text());
            String local = doc.childText(doc.root(), "localRepository");
            Path repo =
                    local == null || local.isBlank()
                            ? defaultRepo
                            : Paths.get(local.replace("${user.home}", userHome.toString()));
            return new MavenSettings(
                    repo, mirrors(doc), servers(doc), proxy(doc), activeRepositories(doc));
        } catch (IOException | XmlException | IllegalStateException e) {
            return new MavenSettings(defaultRepo, List.of(), Map.of(), null, List.of());
        }
    }

    private static List<Mirror> mirrors(XmlDocument doc) {
        return doc.root()
                .path("mirrors")
                .map(ms ->
                        ms.children("mirror").stream()
                                .map(m ->
                                        new Mirror(
                                                doc.childText(m, "id"),
                                                doc.childText(m, "url"),
                                                doc.childText(m, "mirrorOf")))
                                .toList())
                .orElse(List.of());
    }

    /**
     * Server credentials; encrypted passwords ({@code {...}}) are not supported and treated as
     * absent.
     */
    private static Map<String, Credentials> servers(XmlDocument doc) {
        Map<String, Credentials> servers = new HashMap<>();
        doc.root()
                .path("servers")
                .ifPresent(ss ->
                        ss.children("server")
                                .forEach(srv -> {
                                    String pw = doc.childText(srv, "password");
                                    servers.put(
                                            doc.childText(srv, "id"),
                                            new Credentials(
                                                    doc.childText(srv, "username"),
                                                    pw != null && pw.startsWith("{") ? null : pw));
                                }));
        return servers;
    }

    private static Proxy proxy(XmlDocument doc) {
        return doc.root()
                .path("proxies")
                .flatMap(ps ->
                        ps.children("proxy").stream()
                                .filter(px -> !Objects.equals(doc.childText(px, "active"), "false"))
                                .findFirst())
                .map(px ->
                        new Proxy(doc.childText(px, "host"), parsePort(doc.childText(px, "port"))))
                .orElse(null);
    }

    /**
     * Repositories and pluginRepositories of profiles that are active by default or listed in
     * activeProfiles.
     */
    private static List<Repository> activeRepositories(XmlDocument doc) {
        Set<String> active = new HashSet<>();
        doc.root()
                .path("activeProfiles")
                .ifPresent(a -> a.children().forEach(e -> active.add(doc.textOf(e))));
        List<Repository> repos = new ArrayList<>();
        for (XmlElement profile :
                doc.root().path("profiles").map(ps -> ps.children("profile")).orElse(List.of())) {
            boolean byDefault =
                    profile.path("activation", "activeByDefault")
                            .map(doc::textOf)
                            .map("true"::equals)
                            .orElse(false);
            if (byDefault || active.contains(doc.childText(profile, "id"))) {
                for (String section : List.of("repositories", "pluginRepositories")) {
                    profile.child(section)
                            .ifPresent(rs ->
                                    rs.children()
                                            .forEach(r ->
                                                    repos.add(
                                                            new Repository(
                                                                    doc.childText(r, "id"),
                                                                    doc.childText(r, "url")))));
                }
            }
        }
        return repos;
    }

    private static int parsePort(String port) {
        try {
            return port == null ? 80 : Integer.parseInt(port.trim());
        } catch (NumberFormatException e) {
            return 80;
        }
    }

    /**
     * Applies mirrors to a repository (first matching mirror wins, like Maven).
     *
     * @param repo the repository
     * @return the mirror as a repository, or the repository itself
     */
    Repository mirrorFor(Repository repo) {
        for (Mirror m : mirrors) {
            if (matches(m.mirrorOf(), repo)) {
                return new Repository(m.id(), m.url());
            }
        }
        return repo;
    }

    private static boolean matches(String mirrorOf, Repository repo) {
        if (mirrorOf == null) {
            return false;
        }
        boolean result = false;
        for (String part : mirrorOf.split(",")) {
            String p = part.trim();
            if (p.startsWith("!") && p.substring(1).equals(repo.id())) {
                return false;
            }
            boolean external = !repo.url().contains("localhost") && !repo.url().startsWith("file:");
            if (Objects.equals(p, "*")
                    || p.equals(repo.id())
                    || (Objects.equals(p, "external:*") && external)
                    || (Objects.equals(p, "external:http:*")
                            && external
                            && repo.url().startsWith("http:"))) {
                result = true;
            }
        }
        return result;
    }
}

/**
 * A remote repository.
 *
 * @param id repository id
 * @param url base URL
 */
record Repository(String id, String url) {}

/** Reads from remote repositories (in memory) and from the local repository (read only). */
final class RepositoryClient {
    private static final Pattern REQUIRED_JAVA =
            Pattern.compile("<requiredJavaVersion>([^<]+)</requiredJavaVersion>");

    private final MavenSettings settings;
    private final HttpClient http;
    private final Map<String, Optional<byte[]>> cache = new HashMap<>();
    private final boolean offline;

    /**
     * Creates a client.
     *
     * @param settings settings with mirrors, credentials and proxy
     * @param offline if true, only the local repository is used
     */
    RepositoryClient(MavenSettings settings, boolean offline) {
        this.settings = settings;
        this.offline = offline;
        HttpClient.Builder b =
                HttpClient.newBuilder()
                        .followRedirects(HttpClient.Redirect.NORMAL)
                        .connectTimeout(Duration.ofSeconds(20));
        if (settings.proxy() != null && settings.proxy().host() != null) {
            b.proxy(
                    ProxySelector.of(
                            new InetSocketAddress(
                                    settings.proxy().host(), settings.proxy().port())));
        }
        this.http = b.build();
    }

    /** Returns the settings used. */
    MavenSettings settings() {
        return settings;
    }

    /**
     * Lists the versions of an artifact from the local repository metadata and every repository's
     * maven-metadata.xml.
     *
     * @param groupId group id
     * @param artifactId artifact id
     * @param repositories repositories the project resolves from
     * @return distinct versions in Maven order
     */
    List<String> versions(String groupId, String artifactId, List<Repository> repositories) {
        String dir = groupId.replace('.', '/') + "/" + artifactId;
        Set<String> versions = new TreeSet<>(MavenVersion::compare);
        versions.addAll(localVersions(settings.localRepository().resolve(dir)));
        for (Repository r : repositories) {
            get(r, dir + "/maven-metadata.xml")
                    .ifPresent(bytes ->
                            versions.addAll(
                                    parseMetadata(new String(bytes, StandardCharsets.UTF_8))));
        }
        return new ArrayList<>(versions);
    }

    /**
     * Returns the versions listed in the local repository's metadata files of an artifact
     * directory.
     */
    private static List<String> localVersions(Path localDir) {
        if (!Files.isDirectory(localDir)) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(localDir)) {
            return s.filter(p ->
                            p.getFileName().toString().startsWith("maven-metadata")
                                    && p.getFileName().toString().endsWith(".xml"))
                    .flatMap(p -> readMetadata(p).stream())
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    private static List<String> readMetadata(Path p) {
        try {
            return parseMetadata(Files.readString(p, StandardCharsets.UTF_8));
        } catch (IOException e) {
            return List.of();
        }
    }

    private static List<String> parseMetadata(String xml) {
        try {
            XmlDocument doc = XmlDocument.parse(xml);
            return doc.root()
                    .path("versioning", "versions")
                    .map(vs -> vs.children("version").stream().map(doc::textOf).toList())
                    .orElse(List.of());
        } catch (XmlException e) {
            return List.of();
        }
    }

    /**
     * Reads a file from the local repository.
     *
     * @param path repository-relative path
     * @return the bytes, if present
     */
    Optional<byte[]> local(String path) {
        Path p = settings.localRepository().resolve(path);
        try {
            return Files.isRegularFile(p) ? Optional.of(Files.readAllBytes(p)) : Optional.empty();
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    /**
     * Downloads a file from a repository (through its mirror) into memory.
     *
     * @param repo repository
     * @param path repository-relative path
     * @return the bytes, if the request succeeded
     */
    Optional<byte[]> get(Repository repo, String path) {
        if (offline) {
            return Optional.empty();
        }
        Repository target = settings.mirrorFor(repo);
        String url = target.url().endsWith("/") ? target.url() + path : target.url() + "/" + path;
        return cache.computeIfAbsent(url, u -> fetch(u, target.id()));
    }

    private Optional<byte[]> fetch(String url, String serverId) {
        try {
            HttpRequest.Builder req =
                    HttpRequest.newBuilder(URI.create(url))
                            .timeout(Duration.ofSeconds(60))
                            .header("User-Agent", "maven4-migrate");
            MavenSettings.Credentials c = settings.servers().get(serverId);
            if (c != null && c.username() != null && c.password() != null) {
                String token =
                        Base64.getEncoder()
                                .encodeToString(
                                        (c.username() + ":" + c.password())
                                                .getBytes(StandardCharsets.UTF_8));
                req.header("Authorization", "Basic " + token);
            }
            HttpResponse<byte[]> resp =
                    http.send(req.GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            return resp.statusCode() == 200 ? Optional.of(resp.body()) : Optional.empty();
        } catch (IOException | IllegalArgumentException e) {
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    /**
     * Returns the Java requirement of a plugin version from its descriptor in the local repository.
     *
     * @param ga plugin key
     * @param version plugin version
     * @return required Java feature version, if the plugin jar is available locally and declares
     *     one
     */
    Optional<Integer> pluginRequiredJava(String ga, String version) {
        String[] p = ga.split(":", 2);
        String path =
                p[0].replace('.', '/')
                        + "/"
                        + p[1]
                        + "/"
                        + version
                        + "/"
                        + p[1]
                        + "-"
                        + version
                        + ".jar";
        return local(path)
                .flatMap(jar -> ZipEntries.read(jar, "META-INF/maven/plugin.xml"))
                .flatMap(xml -> {
                    Matcher m = REQUIRED_JAVA.matcher(new String(xml, StandardCharsets.UTF_8));
                    return m.find()
                            ? Optional.of(
                                    Knowledge.javaFeature(m.group(1).replaceAll("[\\[(>=]", "")))
                            : Optional.empty();
                })
                .filter(v -> v > 0);
    }

    /**
     * Obtains the wrapper scripts: from the local repository if present, else downloaded into
     * memory.
     *
     * @param repositories repositories to try (central first)
     * @return the scripts, if available
     */
    Optional<WrapperScripts> wrapperScripts(List<Repository> repositories) {
        String v = Target.WRAPPER_VERSION;
        String path =
                "org/apache/maven/wrapper/maven-wrapper-distribution/"
                        + v
                        + "/maven-wrapper-distribution-"
                        + v
                        + "-only-script.zip";
        Optional<byte[]> zip = local(path);
        for (Repository r : repositories) {
            if (zip.isPresent()) {
                break;
            }
            zip = get(r, path);
        }
        return zip.flatMap(bytes -> {
            Optional<byte[]> mvnw = ZipEntries.read(bytes, "mvnw");
            Optional<byte[]> cmd = ZipEntries.read(bytes, "mvnw.cmd");
            if (mvnw.isEmpty() || cmd.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(
                    new WrapperScripts(
                            v,
                            new String(mvnw.get(), StandardCharsets.UTF_8),
                            new String(cmd.get(), StandardCharsets.UTF_8)));
        });
    }
}

/** Reads single entries from zip/jar bytes. */
final class ZipEntries {
    private ZipEntries() {}

    /**
     * Returns the content of one entry.
     *
     * @param zip archive bytes
     * @param name entry name
     * @return entry bytes, if present
     */
    static Optional<byte[]> read(byte[] zip, String name) {
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry e = in.getNextEntry(); e != null; e = in.getNextEntry()) {
                if (e.getName().equals(name)) {
                    return Optional.of(in.readAllBytes());
                }
            }
        } catch (IOException e) {
            return Optional.empty();
        }
        return Optional.empty();
    }
}

/** Detects uncommitted changes in a Git working tree. */
final class GitStatus {
    private GitStatus() {}

    /**
     * Returns the uncommitted paths, or empty if the directory is not a Git working tree or Git is
     * not installed.
     *
     * @param dir project directory
     * @return {@code git status --porcelain} lines
     */
    static Optional<List<String>> uncommitted(Path dir) {
        try {
            Process p =
                    new ProcessBuilder("git", "-C", dir.toString(), "status", "--porcelain")
                            .redirectErrorStream(true)
                            .start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!p.waitFor(60, TimeUnit.SECONDS) || p.exitValue() != 0) {
                return Optional.empty();
            }
            return Optional.of(TextFiles.lines(out).stream().filter(l -> !l.isBlank()).toList());
        } catch (IOException e) {
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }
}

// =====================================================================================================================
// SECTION: Trial builds (scratch copies, process execution, log parsing, post-build checks)
// =====================================================================================================================

/** How Maven is started for a build. */
sealed interface MavenCommand permits MavenCommand.Installed, MavenCommand.Wrapper {
    /**
     * An installed Maven (e.g. Maven 3 on the PATH, or an explicit command).
     *
     * @param command command name or path
     */
    record Installed(String command) implements MavenCommand {}

    /** The Maven Wrapper inside the scratch copy. */
    record Wrapper() implements MavenCommand {}
}

/**
 * Parameters of one build.
 *
 * @param label short label for the log file name (e.g. "baseline", "trial-3")
 * @param state files to overlay on the scratch copy
 * @param command how to start Maven
 * @param goals goals and phases
 * @param extraArgs additional arguments
 * @param jdk JDK to run on (null: environment default)
 * @param offline whether to pass {@code -o}
 * @param effectivePom whether to also write the effective POM
 */
record BuildRequest(
        String label,
        ProjectState state,
        MavenCommand command,
        List<String> goals,
        List<String> extraArgs,
        Jdk jdk,
        boolean offline,
        boolean effectivePom) {}

/**
 * Outcome of one build.
 *
 * @param id build id used in change logs ("B1", "B2", ...)
 * @param request the request
 * @param exitCode process exit code (-1 if it could not start)
 * @param timedOut whether the timeout was hit
 * @param log log file (outside the project directory)
 * @param lines log lines
 * @param effectivePom effective POM text, if requested and produced
 * @param bytecode main-class bytecode major versions by module directory
 * @param startError message if Maven could not be started at all
 */
record BuildResult(
        String id,
        BuildRequest request,
        int exitCode,
        boolean timedOut,
        Path log,
        List<String> lines,
        Optional<String> effectivePom,
        Map<String, Integer> bytecode,
        String startError) {

    /** Returns true if Maven produced recognisable output (it started and loaded). */
    boolean mavenRan() {
        return startError == null
                && lines.stream()
                        .anyMatch(l ->
                                l.startsWith("[INFO]")
                                        || l.startsWith("[ERROR]")
                                        || l.startsWith("[WARNING]"));
    }

    /** Returns true if every artifact could be resolved (no transfer or resolution errors). */
    boolean resolvedEverything() {
        return mavenRan()
                && lines.stream()
                        .noneMatch(l ->
                                l.contains("Could not resolve")
                                        || l.contains("Could not transfer")
                                        || l.contains("could not be resolved")
                                        || l.contains("offline mode"));
    }
}

/** Runs builds in scratch copies. */
final class BuildRunner {
    private static final String HELP_PLUGIN =
            "org.apache.maven.plugins:maven-help-plugin:3.5.1:effective-pom";

    /**
     * Makes Maven print its plugin validation report with every issue. The default level (INLINE)
     * prints only "internal" issues and no report, so external issues that Maven 4 adds, such as
     * Plexus @Component requirements, would stay invisible to the fix loop. Placed before the
     * user's build arguments, which can override it.
     */
    static final String PLUGIN_VALIDATION = "-Dmaven.plugin.validation=VERBOSE";

    private static final Set<String> COPY_SKIPPED =
            Set.of(".git", ".svn", ".hg", ".idea", "node_modules");
    private final Path projectDir;
    private final Path logDir;
    private final Duration timeout;
    private final PrintStream progress;
    private int counter;

    /**
     * Creates a runner.
     *
     * @param projectDir the project (only read)
     * @param logDir directory for log files (outside the project)
     * @param timeout timeout per build
     * @param progress stream for progress lines
     */
    BuildRunner(Path projectDir, Path logDir, Duration timeout, PrintStream progress) {
        this.projectDir = projectDir;
        this.logDir = logDir;
        this.timeout = timeout;
        this.progress = progress;
    }

    /**
     * Runs a build. The scratch copy is deleted afterwards; the log file is kept.
     *
     * @param request what to run
     * @return the result
     */
    BuildResult run(BuildRequest request) {
        counter++;
        String id = "B" + counter;
        Path log = logDir.resolve(id + "-" + request.label() + ".log");
        Path scratch = null;
        try {
            scratch = Files.createTempDirectory("maven4-migrate-");
            copyProject(scratch, request.state());
            Optional<String> effective = Optional.empty();
            if (request.effectivePom()) {
                Path out = scratch.resolve("target-effective-pom.xml");
                List<String> args = new ArrayList<>(List.of(HELP_PLUGIN, "-Doutput=" + out));
                args.addAll(request.extraArgs());
                Path effLog = logDir.resolve(id + "-" + request.label() + "-effective-pom.log");
                execute(scratch, request, args, effLog);
                if (Files.isRegularFile(out)) {
                    effective =
                            Optional.of(
                                    withoutScratch(
                                            Files.readString(out, StandardCharsets.UTF_8),
                                            scratch));
                }
            }
            List<String> args = new ArrayList<>(request.goals());
            args.addAll(request.extraArgs());
            progress.println(
                    "  ["
                            + id
                            + "] "
                            + request.label()
                            + ": "
                            + describe(request)
                            + " "
                            + String.join(" ", args));
            Execution ex = execute(scratch, request, args, log);
            return new BuildResult(
                    id,
                    request,
                    ex.exitCode(),
                    ex.timedOut(),
                    log,
                    readLog(log, scratch),
                    effective,
                    Bytecode.scan(scratch),
                    ex.startError());
        } catch (IOException e) {
            return new BuildResult(
                    id,
                    request,
                    -1,
                    /* timedOut= */ false,
                    log,
                    List.of(),
                    Optional.empty(),
                    Map.of(),
                    "I/O error: " + e.getMessage());
        } finally {
            if (scratch != null) {
                ScratchCleaner.delete(scratch);
            }
        }
    }

    /**
     * Replaces the scratch directory in an effective POM by {@code ${project.basedir}}. Every build
     * runs in its own scratch copy, so absolute paths in plugin configurations (output directories,
     * source directories) would otherwise differ between the Maven 3 and the Maven 4 effective POM
     * in --verify although nothing changed. The placeholder is valid XML text.
     *
     * @param text effective POM text
     * @param scratch scratch directory of the build
     * @return the text with the scratch directory replaced
     */
    static String withoutScratch(String text, Path scratch) {
        Set<String> roots = new LinkedHashSet<>();
        roots.add(scratch.toString());
        try {
            roots.add(scratch.toRealPath().toString());
        } catch (IOException e) {
            // the scratch path itself is enough
        }
        String result = text;
        for (String root : roots) {
            result =
                    result.replace(root, "${project.basedir}")
                            .replace(root.replace('\\', '/'), "${project.basedir}");
        }
        return result;
    }

    /**
     * Reads a log leniently (Maven writes in the platform charset; invalid bytes become U+FFFD),
     * removes ANSI colours and replaces the scratch directory by {@code <project>} so that messages
     * are comparable between builds.
     */
    private static List<String> readLog(Path log, Path scratch) throws IOException {
        if (!Files.exists(log)) {
            return List.of();
        }
        String text = new String(Files.readAllBytes(log), StandardCharsets.UTF_8);
        String root = scratch.toString();
        String rootSlash = root.replace('\\', '/');
        return TextFiles.lines(text).stream()
                .map(l ->
                        l.replaceAll("\u001B\\[[0-9;]*m", "")
                                .replace(root, "<project>")
                                .replace(rootSlash, "<project>"))
                .toList();
    }

    private static String describe(BuildRequest r) {
        String m =
                r.command() instanceof MavenCommand.Installed i
                        ? i.command()
                        : "mvnw (Maven " + Target.MAVEN_VERSION + ")";
        return m
                + (r.jdk() == null ? "" : " on JDK " + r.jdk().feature())
                + (r.offline() ? " -o" : "");
    }

    /**
     * Result of starting a process.
     *
     * @param exitCode exit code or -1
     * @param timedOut whether the timeout was hit
     * @param startError message if the process could not be started
     */
    record Execution(int exitCode, boolean timedOut, String startError) {}

    private Execution execute(Path scratch, BuildRequest request, List<String> args, Path log)
            throws IOException {
        List<String> cmd = new ArrayList<>(commandLine(scratch, request.command()));
        cmd.add("-B");
        cmd.add("-e");
        cmd.add("-ntp");
        cmd.add(PLUGIN_VALIDATION);
        if (request.offline()) {
            cmd.add("-o");
        }
        cmd.addAll(args);
        ProcessBuilder pb =
                new ProcessBuilder(cmd)
                        .directory(scratch.toFile())
                        .redirectErrorStream(true)
                        .redirectOutput(log.toFile());
        if (request.jdk() != null) {
            pb.environment().put("JAVA_HOME", request.jdk().home().toString());
            String pathKey = pb.environment().containsKey("Path") ? "Path" : "PATH";
            pb.environment()
                    .put(
                            pathKey,
                            request.jdk().home().resolve("bin")
                                    + File.pathSeparator
                                    + pb.environment().getOrDefault(pathKey, ""));
        }
        Process p;
        try {
            p = pb.start();
        } catch (IOException e) {
            Files.writeString(
                    log,
                    "could not start " + cmd + ": " + e.getMessage() + System.lineSeparator(),
                    StandardCharsets.UTF_8);
            return new Execution(
                    -1,
                    /* timedOut= */ false,
                    "could not start " + cmd.get(0) + ": " + e.getMessage());
        }
        try {
            if (!p.waitFor(timeout.toSeconds(), TimeUnit.SECONDS)) {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
                p.waitFor(30, TimeUnit.SECONDS);
                return new Execution(-1, /* timedOut= */ true, null);
            }
            return new Execution(p.exitValue(), /* timedOut= */ false, null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            p.destroyForcibly();
            return new Execution(-1, /* timedOut= */ false, "interrupted");
        }
    }

    private static List<String> commandLine(Path scratch, MavenCommand command) {
        boolean windows =
                System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        if (command instanceof MavenCommand.Wrapper) {
            return windows
                    ? List.of(scratch.resolve("mvnw.cmd").toString())
                    : List.of("sh", scratch.resolve("mvnw").toString());
        }
        String c = ((MavenCommand.Installed) command).command();
        return List.of(Executables.resolve(c).orElse(c));
    }

    private void copyProject(Path scratch, ProjectState state) throws IOException {
        Set<Path> pomDirs = new HashSet<>();
        Files.walkFileTree(
                projectDir,
                new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs)
                            throws IOException {
                        String name = dir.getFileName() == null ? "" : dir.getFileName().toString();
                        if (!dir.equals(projectDir)
                                && (COPY_SKIPPED.contains(name)
                                        || (Objects.equals(name, "target")
                                                && pomDirs.contains(dir.getParent())))) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        if (Files.isRegularFile(dir.resolve("pom.xml"))) {
                            pomDirs.add(dir);
                        }
                        Files.createDirectories(
                                scratch.resolve(projectDir.relativize(dir).toString()));
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                            throws IOException {
                        Files.copy(
                                file,
                                scratch.resolve(projectDir.relativize(file).toString()),
                                StandardCopyOption.REPLACE_EXISTING,
                                StandardCopyOption.COPY_ATTRIBUTES);
                        return FileVisitResult.CONTINUE;
                    }
                });
        for (ProjectFile f : state.files().values()) {
            Path target = scratch.resolve(f.path());
            Files.createDirectories(target.getParent());
            Files.write(target, f.encoded());
            if (f.executable() || Objects.equals(f.path(), "mvnw")) {
                target.toFile().setExecutable(true, false);
            }
        }
        for (String d : state.deleted()) {
            Files.deleteIfExists(scratch.resolve(d));
        }
    }
}

/** Resolves command names on the PATH (needed on Windows for {@code mvn.cmd}). */
final class Executables {
    private Executables() {}

    /**
     * Finds an executable on the PATH.
     *
     * @param command command name or path
     * @return absolute path, if found
     */
    static Optional<String> resolve(String command) {
        Path direct = Paths.get(command);
        if (direct.isAbsolute() || command.contains("/") || command.contains("\\")) {
            return Files.exists(direct)
                    ? Optional.of(direct.toAbsolutePath().toString())
                    : Optional.empty();
        }
        String path = Objects.requireNonNullElse(System.getenv("PATH"), "");
        boolean windows =
                System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        List<String> suffixes = windows ? List.of(".cmd", ".bat", ".exe", "") : List.of("");
        for (String dir : path.split(File.pathSeparator)) {
            for (String s : suffixes) {
                if (dir.isBlank()) {
                    continue;
                }
                Path candidate = Paths.get(dir.trim()).resolve(command + s);
                if (Files.isRegularFile(candidate) && (windows || Files.isExecutable(candidate))) {
                    return Optional.of(candidate.toString());
                }
            }
        }
        return Optional.empty();
    }
}

/** Deletes scratch directories best-effort. */
final class ScratchCleaner {
    private ScratchCleaner() {}

    /**
     * Deletes a directory tree; failures are ignored (the directory is in the system temp
     * directory).
     *
     * @param dir directory to delete
     */
    static void delete(Path dir) {
        try (Stream<Path> s = Files.walk(dir)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException ignored) {
            // best effort: the directory is in the system temp directory
        }
    }
}

/** Reads the bytecode level of compiled main classes. */
final class Bytecode {
    private Bytecode() {}

    /**
     * Returns, per module directory (relative), the highest class-file major version below {@code
     * target/classes}.
     *
     * @param root scratch copy root
     * @return module directory to Java feature version
     */
    static Map<String, Integer> scan(Path root) {
        Map<String, Integer> result = new TreeMap<>();
        try (Stream<Path> s = Files.walk(root)) {
            s.filter(p ->
                            p.toString().endsWith(".class")
                                    && p.toString().replace('\\', '/').contains("/target/classes/"))
                    .forEach(p -> {
                        String rel = root.relativize(p).toString().replace('\\', '/');
                        String module =
                                rel.substring(0, rel.indexOf("target/classes/"))
                                        .replaceAll("/$", "");
                        int v = major(p);
                        if (v > 0) {
                            result.merge(module, v, Math::max);
                        }
                    });
        } catch (IOException e) {
            return result;
        }
        return result;
    }

    private static int major(Path classFile) {
        try (InputStream in = Files.newInputStream(classFile)) {
            byte[] h = in.readNBytes(8);
            if (h.length < 8 || (h[0] & 0xFF) != 0xCA || (h[1] & 0xFF) != 0xFE) {
                return -1;
            }
            return ((h[6] & 0xFF) << 8 | (h[7] & 0xFF)) - 44;
        } catch (IOException e) {
            return -1;
        }
    }
}

/**
 * Turns Maven output into problems. Lines are matched by stable markers (log levels, mojo headers,
 * "Failed to execute goal", model problem blocks, exception class names), never by complete message
 * texts.
 */
final class LogParser {
    private LogParser() {}

    /**
     * Parses a build log.
     *
     * @param result the build
     * @param prefixes plugin prefix to {@code groupId:artifactId} (from an effective model), may be
     *     empty
     * @return problems in log order
     */
    static List<Problem> parse(BuildResult result, Map<String, String> prefixes) {
        LogScan scan = new LogScan(result.lines(), prefixes);
        if (result.timedOut()) {
            scan.add(
                    new Problem(
                            ProblemKind.TIMEOUT,
                            "TIMEOUT",
                            "*",
                            null,
                            "the build exceeded the timeout",
                            List.of()));
        }
        for (int i = 0; i < result.lines().size(); i++) {
            scan.accept(i);
        }
        boolean failedBuild =
                result.exitCode() != 0
                        || result.lines().stream().anyMatch(l -> l.contains("BUILD FAILURE"));
        if (failedBuild
                && scan.problems().stream().allMatch(p -> p.kind() == ProblemKind.WARNING)) {
            scan.add(GenericFailure.of(result, scan.lastMojoByModule()));
        }
        return detachSharedWarnings(scan.problems());
    }

    /**
     * Returns the plugin executions a build reached, as {@code module|groupId:artifactId}. A
     * problem in an execution that the previous build did not reach was unmasked (the build simply
     * got further), not caused by a change.
     *
     * @param result a build
     * @param prefixes plugin prefix mapping
     * @return reached executions
     */
    static Set<String> executions(BuildResult result, Map<String, String> prefixes) {
        Set<String> reached = new HashSet<>();
        for (String line : result.lines()) {
            Matcher header = LogText.MOJO_HEADER.matcher(line);
            if (header.find()) {
                reached.add(header.group(5) + "|" + LogText.gaForPrefix(header.group(1), prefixes));
            }
        }
        return reached;
    }

    /**
     * Derives the prefix mapping from an effective model's plugins.
     *
     * @param model effective model
     * @return prefix to plugin key
     */
    static Map<String, String> prefixes(EffectiveModel model) {
        Map<String, String> result = new HashMap<>();
        for (EffectiveProject p : model.projects()) {
            for (String ga : p.plugins().keySet()) {
                result.putIfAbsent(LogText.prefixOf(ga.substring(ga.indexOf(':') + 1)), ga);
            }
        }
        return result;
    }

    /**
     * A warning printed with the same text inside the sections of several different plugins does
     * not come from those plugins but from Maven core or an extension (e.g. Develocity's "Could not
     * extract goal execution properties"). Such warnings are merged into one problem without plugin
     * attribution, so that no plugin is upgraded for them.
     */
    private static List<Problem> detachSharedWarnings(List<Problem> problems) {
        Map<String, Set<String>> pluginsPerMessage = new HashMap<>();
        for (Problem p : problems) {
            if (isMessage(p)) {
                pluginsPerMessage
                        .computeIfAbsent(LogText.normalize(p.message()), k -> new HashSet<>())
                        .add(String.valueOf(p.pluginGa()));
            }
        }
        Map<String, Problem> result = new LinkedHashMap<>();
        for (Problem p : problems) {
            Set<String> plugins = pluginsPerMessage.get(LogText.normalize(p.message()));
            if (isMessage(p) && plugins != null && plugins.size() > 1) {
                String key = p.kind() + "|*|shared|" + LogText.normalize(p.message());
                result.putIfAbsent(
                        key,
                        new Problem(
                                p.kind(),
                                key,
                                "*",
                                null,
                                p.message() + " (printed during several plugins' executions)",
                                p.details()));
            } else {
                result.putIfAbsent(p.key(), p);
            }
        }
        return List.copyOf(result.values());
    }

    private static boolean isMessage(Problem p) {
        return (p.kind() == ProblemKind.WARNING || p.kind() == ProblemKind.ERROR_LINE)
                && !p.key().startsWith(LogText.VALIDATION_KEY);
    }
}

/**
 * State of one pass over a log: the current plugin execution, model-problem blocks, and the
 * problems found so far.
 */
final class LogScan {
    private final List<String> lines;
    private final Map<String, String> prefixes;
    private final Map<String, Problem> problems = new LinkedHashMap<>();
    private final Map<String, String> lastMojoByModule = new HashMap<>();
    private String mojoGa;
    private String mojoModule = "*";
    private String modelModule = "*";
    private boolean inModelBlock;
    private boolean anyFailure;
    private boolean inValidationReport;
    private String reportGa = "";
    private String reportGav = "";
    private String reportSection = "";
    private String reportLocality = "";
    private String reportMojo = "";

    /**
     * Creates a scan.
     *
     * @param lines log lines
     * @param prefixes plugin prefix mapping
     */
    LogScan(List<String> lines, Map<String, String> prefixes) {
        this.lines = lines;
        this.prefixes = prefixes;
    }

    /** Returns the problems found so far, in log order. */
    List<Problem> problems() {
        return List.copyOf(problems.values());
    }

    /** Returns the last plugin execution seen per module. */
    Map<String, String> lastMojoByModule() {
        return Map.copyOf(lastMojoByModule);
    }

    /**
     * Records a problem unless one with the same key was already recorded.
     *
     * @param p the problem
     */
    void add(Problem p) {
        problems.putIfAbsent(p.key(), p);
    }

    /**
     * Interprets one line; the first handler that recognises it wins.
     *
     * @param i line index
     */
    void accept(int i) {
        String line = lines.get(i);
        boolean handled =
                onValidationReport(line)
                        || onMojoHeader(line)
                        || onFailedGoal(line, i)
                        || onProjectErrors(line)
                        || onModelProblem(line);
        if (handled) {
            return;
        }
        if (line.startsWith("[ERROR]") && !line.startsWith("[ERROR]   ")) {
            inModelBlock = false;
        }
        if (!onReactorFailure(line) && !onErrorLine(line, i)) {
            onWarning(line);
        }
    }

    /**
     * Reads the plugin validation report printed at the end of a build. Each issue becomes a
     * warning of the plugin the report lists it under (not of the last plugin execution), so that
     * it can be compared with the baseline and fixed by a plugin upgrade. Structure lines of the
     * report are consumed.
     */
    private boolean onValidationReport(String line) {
        if (!line.startsWith("[WARNING]")) {
            inValidationReport = false;
            return false;
        }
        String msg = line.substring("[WARNING]".length());
        msg = msg.startsWith(" ") ? msg.substring(1) : msg;
        if (LogText.VALIDATION_REPORT.matcher(msg).find()) {
            inValidationReport = true;
            reportGa = "";
            return true;
        }
        if (!inValidationReport) {
            return false;
        }
        if (msg.startsWith(LogText.VALIDATION_REPORT_END)) {
            inValidationReport = false;
            return true;
        }
        Matcher plugin = LogText.VALIDATION_PLUGIN.matcher(msg);
        Matcher section = LogText.VALIDATION_SECTION.matcher(msg);
        if (plugin.matches()) {
            reportGa = plugin.group(1);
            reportGav = plugin.group(1) + ":" + plugin.group(2);
            reportSection = "";
        } else if (section.matches()) {
            reportSection = Objects.requireNonNullElse(section.group(2), "");
            reportLocality = Objects.requireNonNullElse(section.group(3), "");
            reportMojo = "";
        } else if (!reportGa.isEmpty()) {
            onValidationItem(msg);
        }
        return true;
    }

    private void onValidationItem(String msg) {
        Matcher item = LogText.VALIDATION_ITEM.matcher(msg);
        Matcher mojoIssue = LogText.VALIDATION_MOJO_ISSUE.matcher(msg);
        String issue = null;
        if (Objects.equals(reportSection, "Mojo") && item.matches()) {
            reportMojo = item.group(1);
        } else if (Objects.equals(reportSection, "Mojo") && mojoIssue.matches()) {
            issue = mojoIssue.group(1).trim();
        } else if (Objects.equals(reportSection, "Plugin") && item.matches()) {
            issue = item.group(1).trim();
        }
        if (issue == null) {
            return;
        }
        add(
                new Problem(
                        ProblemKind.WARNING,
                        LogText.VALIDATION_KEY + reportGa + "|" + LogText.normalize(issue),
                        "*",
                        reportGa,
                        issue,
                        List.of(
                                "plugin validation ("
                                        + reportLocality
                                        + ") of "
                                        + reportGav
                                        + (reportMojo.isEmpty() ? "" : ", " + reportMojo))));
    }

    private boolean onMojoHeader(String line) {
        Matcher header = LogText.MOJO_HEADER.matcher(line);
        if (!header.find()) {
            return false;
        }
        mojoGa = LogText.gaForPrefix(header.group(1), prefixes);
        mojoModule = header.group(5);
        lastMojoByModule.put(mojoModule, mojoGa);
        inModelBlock = false;
        return true;
    }

    private boolean onFailedGoal(String line, int i) {
        Matcher failed = LogText.FAILED_GOAL.matcher(line);
        if (!failed.find()) {
            return false;
        }
        anyFailure = true;
        String ga = failed.group(1) + ":" + failed.group(2);
        String msg = failed.group(7);
        boolean tests =
                (ga.endsWith(":maven-surefire-plugin") || ga.endsWith(":maven-failsafe-plugin"))
                        && msg.contains("test");
        ProblemKind kind = tests ? ProblemKind.TEST_FAILURE : ProblemKind.MOJO_FAILURE;
        add(
                new Problem(
                        kind,
                        kind + "|" + failed.group(6) + "|" + ga + "|" + failed.group(4),
                        failed.group(6),
                        ga,
                        msg,
                        LogText.details(lines, i)));
        return true;
    }

    private boolean onProjectErrors(String line) {
        Matcher project = LogText.PROJECT_ERRORS.matcher(line);
        if (!project.find()) {
            return false;
        }
        modelModule = project.group(2);
        inModelBlock = true;
        anyFailure = true;
        return true;
    }

    private boolean onModelProblem(String line) {
        if (!inModelBlock
                || !line.startsWith("[ERROR]   ")
                || line.trim().length() <= "[ERROR]".length()) {
            return false;
        }
        String msg = line.substring("[ERROR]".length()).trim();
        add(
                new Problem(
                        ProblemKind.MODEL_ERROR,
                        "MODEL|" + modelModule + "|" + LogText.normalize(msg),
                        modelModule,
                        LogText.pluginInMessage(msg),
                        msg,
                        List.of()));
        return true;
    }

    private boolean onReactorFailure(String line) {
        if (LogText.REACTOR_FAILURE.matcher(line).find()) {
            anyFailure = true;
            return true;
        }
        return false;
    }

    /**
     * Returns {@code a} if it is not null, else {@code b}, which may be null too (unlike
     * Objects.requireNonNullElse).
     */
    private static String firstNonNull(String a, String b) {
        return a != null ? a : b;
    }

    private boolean onErrorLine(String line, int i) {
        if (!line.startsWith("[ERROR] ") || anyFailure || LogText.isFailureFooter(line)) {
            return false;
        }
        String msg = line.substring("[ERROR] ".length()).trim();
        String ga = firstNonNull(LogText.pluginInMessage(msg), LogText.extensionInMessage(msg));
        add(
                new Problem(
                        ProblemKind.ERROR_LINE,
                        "ERRLINE|" + mojoModule + "|" + ga + "|" + LogText.normalize(msg),
                        mojoModule,
                        ga,
                        msg,
                        LogText.details(lines, i)));
        return true;
    }

    private void onWarning(String line) {
        if (!line.startsWith("[WARNING] ")) {
            return;
        }
        String msg = line.substring("[WARNING] ".length()).trim();
        if (msg.isEmpty() || LogText.isBoilerplate(msg) || LogText.isToolOutput(mojoGa, msg)) {
            return;
        }
        String ga = firstNonNull(LogText.pluginInMessage(msg), mojoGa);
        add(
                new Problem(
                        ProblemKind.WARNING,
                        "WARN|" + mojoModule + "|" + ga + "|" + LogText.normalize(msg),
                        mojoModule,
                        ga,
                        msg,
                        List.of()));
    }
}

/** Builds the problem for a failed build whose log contains no recognisable failure report. */
final class GenericFailure {
    private GenericFailure() {}

    /**
     * Describes the failure: attributed to the last plugin execution of the failing module, with
     * the exception class names found anywhere in the log (stable markers) as details.
     *
     * @param result the build
     * @param lastMojoByModule last plugin execution per module
     * @return the problem
     */
    static Problem of(BuildResult result, Map<String, String> lastMojoByModule) {
        List<String> lines = result.lines();
        List<String> exceptions =
                lines.stream()
                        .flatMap(l -> LogText.EXCEPTION.matcher(l).results().map(m -> m.group(1)))
                        .distinct()
                        .limit(5)
                        .toList();
        String failedModule = failedModule(lines);
        String module = "*";
        String ga = null;
        for (Map.Entry<String, String> e : lastMojoByModule.entrySet()) {
            if (failedModule != null && failedModule.contains(e.getKey())) {
                ga = e.getValue();
                module = e.getKey();
            }
        }
        List<String> errorLines =
                lines.stream()
                        .filter(l ->
                                l.startsWith("[ERROR]")
                                        && l.length() > 9
                                        && !LogText.isFailureFooter(l))
                        .limit(8)
                        .toList();
        List<String> details = new ArrayList<>(errorLines);
        exceptions.forEach(e -> details.add("exception: " + e));
        ProblemKind kind = ga != null ? ProblemKind.MOJO_FAILURE : ProblemKind.BUILD_FAILURE;
        return new Problem(
                kind,
                kind + "|" + module + "|" + ga + "|generic",
                module,
                ga,
                message(result, ga, exceptions, errorLines),
                details);
    }

    private static String failedModule(List<String> lines) {
        String failed = null;
        for (String l : lines) {
            Matcher m = LogText.REACTOR_FAILURE.matcher(l);
            if (m.find()) {
                failed = m.group(1).trim();
            }
        }
        return failed;
    }

    private static String message(
            BuildResult result, String ga, List<String> exceptions, List<String> errorLines) {
        if (ga != null) {
            return "failed without a 'Failed to execute goal' message"
                    + (exceptions.isEmpty() ? "" : ": " + exceptions);
        }
        if (!errorLines.isEmpty()) {
            return errorLines.get(0).substring("[ERROR]".length()).trim();
        }
        return result.startError() != null ? result.startError() : "exit code " + result.exitCode();
    }
}

/** Stable markers and text helpers for Maven log lines. */
final class LogText {
    /** {@code [INFO] --- prefix:version:goal (execution) @ artifactId ---}. */
    static final Pattern MOJO_HEADER =
            Pattern.compile("^\\[INFO\\] --- (\\S+?):(\\S+?):(\\S+) \\(([^)]*)\\) @ (\\S+) ---");

    /**
     * First line of the plugin validation report that Maven prints at the end of a build
     * (DefaultPluginValidationManager, Maven 3.9 and 4): {@code Plugin [EXTERNAL, ...] validation
     * issues were detected in following plugin(s)}. The report lines below are matched on the
     * message with the one space after {@code [WARNING]} removed.
     */
    static final Pattern VALIDATION_REPORT =
            Pattern.compile("^Plugin \\[[A-Z, ]+\\] validation issues were detected");

    /** Last line of the plugin validation report. */
    static final String VALIDATION_REPORT_END =
            "For more or less details, use 'maven.plugin.validation'";

    /** A plugin entry of the report, "* groupId:artifactId:version" indented by one space. */
    static final Pattern VALIDATION_PLUGIN = Pattern.compile("^ \\* ([^:\\s]+:[^:\\s]+):(\\S+)$");

    /**
     * Key prefix of problems from the validation report. The report names the plugin of each issue,
     * so these problems are never merged into plugin-less "shared" warnings, although the same
     * issue text (e.g. Plexus @Component) is listed for several plugins.
     */
    static final String VALIDATION_KEY = "VALIDATION|";

    /** A section of a report entry: declarations, plugin issues or mojo issues of a locality. */
    static final Pattern VALIDATION_SECTION =
            Pattern.compile(
                    "^  (Declared at location\\(s\\)|(Plugin|Mojo) ([A-Z]+) issue\\(s\\)):$");

    /** An item of a section, "* text" indented by three spaces (declaration, issue or mojo). */
    static final Pattern VALIDATION_ITEM = Pattern.compile("^   \\* (.+)$");

    /** An issue of a mojo, "- text" indented by five spaces. */
    static final Pattern VALIDATION_MOJO_ISSUE = Pattern.compile("^     - (.+)$");

    /** {@code [ERROR] Failed to execute goal g:a:v:goal (execution) on project p: message}. */
    static final Pattern FAILED_GOAL =
            Pattern.compile(
                    "^\\[ERROR\\] Failed to execute goal (\\S+?):(\\S+?):(\\S+?):(\\S+)"
                            + " \\(([^)]*)\\) on project (\\S+?): (.*)$");

    /** Header of a model-problem block. */
    static final Pattern PROJECT_ERRORS =
            Pattern.compile(
                    "^\\[ERROR\\]\\s+The project (\\S+?):(\\S+?):\\S* \\(.*\\) has \\d+ errors?");

    /** A FAILURE line of the reactor summary. */
    static final Pattern REACTOR_FAILURE = Pattern.compile("^\\[ERROR\\] (.+?) \\.+ FAILURE");

    /** A fully qualified exception class name. */
    static final Pattern EXCEPTION =
            Pattern.compile("\\b((?:[a-z_$][\\w$]*\\.)+[A-Z][\\w$]*(?:Exception|Error))\\b");

    private static final Pattern VERSIONISH =
            Pattern.compile("\\b\\d+(?:\\.\\d+)+(?:[-.][A-Za-z0-9]+)*\\b");
    private static final Pattern PLUGIN_COORDINATES =
            Pattern.compile("\\b([a-z][\\w.-]*\\.[\\w.-]+):([\\w.-]*(?:plugin|maven)[\\w.-]*)\\b");
    private static final List<String> JAVAC_MARKERS =
            List.of(
                    ".java:",
                    "source value",
                    "target value",
                    "bootstrap class path",
                    "system modules path",
                    "[options]",
                    "To suppress warnings",
                    "location of system modules",
                    "uses unchecked",
                    "uses or overrides a deprecated",
                    "Recompile with");
    private static final List<String> BOILERPLATE =
            List.of(
                    "It is highly recommended to fix these problems",
                    "For this reason, future Maven versions",
                    "Some problems were encountered while building the effective model",
                    "Some problems were encountered while processing the POMs",
                    "problem was encountered while building the effective model",
                    "problems were encountered while building the effective model",
                    "Total model problems reported");
    private static final List<String> FOOTERS =
            List.of(
                    "BUILD FAILURE",
                    "-> [Help",
                    "To see the full stack trace",
                    "Re-run Maven",
                    "re-run Maven",
                    "For more information about the errors",
                    "[Help ",
                    "After correcting the problems",
                    "mvn <args> -rf",
                    "mvn [args] -r",
                    "Failed to execute goal",
                    "could not read",
                    "The project ",
                    "Encountered ");
    private static final Set<String> APACHE_PREFIXES =
            Set.of(
                    "clean",
                    "compiler",
                    "deploy",
                    "install",
                    "jar",
                    "resources",
                    "surefire",
                    "failsafe",
                    "site",
                    "enforcer",
                    "shade",
                    "antrun",
                    "assembly",
                    "dependency",
                    "war",
                    "ear",
                    "ejb",
                    "rar",
                    "source",
                    "javadoc",
                    "plugin",
                    "help",
                    "remote-resources",
                    "checkstyle",
                    "pmd",
                    "toolchains",
                    "release",
                    "gpg",
                    "invoker",
                    "jlink",
                    "jmod",
                    "acr",
                    "scm",
                    "wrapper",
                    "surefire-report",
                    "project-info-reports");

    private LogText() {}

    /**
     * Returns a key-friendly form of a message: no versions, numbers, paths or URLs.
     *
     * @param msg message
     * @return normalized message
     */
    static String normalize(String msg) {
        String s =
                msg.replaceAll("file:/+[^\\s,)]+", "<file>")
                        .replaceAll("<project>[^\\s,)'\"]*", "<path>");
        s = VERSIONISH.matcher(s).replaceAll("#");
        return s.replaceAll("\\d+", "#").replaceAll("\\s+", " ").trim();
    }

    /**
     * Returns {@code groupId:artifactId} of plugin coordinates mentioned in a message.
     *
     * @param msg message
     * @return plugin key or null
     */
    static String pluginInMessage(String msg) {
        Matcher m = PLUGIN_COORDINATES.matcher(msg);
        return m.find() ? m.group(1) + ":" + m.group(2) : null;
    }

    /**
     * Maps well-known core extensions, which log under their product name, to their coordinates.
     *
     * @param msg message
     * @return extension key or null
     */
    static String extensionInMessage(String msg) {
        String lower = msg.toLowerCase(Locale.ROOT);
        return lower.contains("develocity") || lower.contains("gradle enterprise")
                ? "com.gradle:develocity-maven-extension"
                : null;
    }

    /**
     * Returns true for standard lines of a failure report (not problems of their own).
     *
     * @param line log line
     * @return whether it is a footer line
     */
    static boolean isFailureFooter(String line) {
        return Objects.equals(line.trim(), "[ERROR]") || FOOTERS.stream().anyMatch(line::contains);
    }

    /**
     * Returns true for the generic sentences around model-problem blocks.
     *
     * @param msg warning text
     * @return whether it is boilerplate
     */
    static boolean isBoilerplate(String msg) {
        return BOILERPLATE.stream().anyMatch(msg::contains);
    }

    /**
     * Returns true for compiler or test output (not Maven or plugin warnings, section 6 of the
     * specification). Maven 4 logs every line written to System.err as {@code [WARNING] [stderr]
     * ...} (LookupInvoker, {@link Sources#STDERR_PREFIX}); during a surefire or failsafe execution
     * these lines are the stderr of the forked test JVM, which Maven 3 printed without a level.
     *
     * @param mojoGa plugin of the current execution
     * @param msg warning text
     * @return whether to ignore it
     */
    static boolean isToolOutput(String mojoGa, String msg) {
        if (mojoGa != null && mojoGa.endsWith(":maven-compiler-plugin")) {
            return JAVAC_MARKERS.stream().anyMatch(msg::contains)
                    || msg.startsWith("/")
                    || msg.matches("^[A-Za-z]:\\\\.*");
        }
        boolean testPlugin =
                mojoGa != null
                        && (mojoGa.endsWith(":maven-surefire-plugin")
                                || mojoGa.endsWith(":maven-failsafe-plugin"));
        return testPlugin && (msg.startsWith("Tests run:") || msg.startsWith("[stderr] "));
    }

    /**
     * Collects the {@code [ERROR]} lines (and "Caused by" lines) following a failure line.
     *
     * @param lines log
     * @param from index of the failure line
     * @return up to twelve detail lines
     */
    static List<String> details(List<String> lines, int from) {
        List<String> d = new ArrayList<>();
        for (int i = from + 1; i < lines.size() && d.size() < 12; i++) {
            String l = lines.get(i);
            if (l.startsWith("Caused by:")) {
                d.add(l.trim());
            } else if (l.startsWith("[ERROR]")
                    && (l.contains("-> [Help") || l.contains("To see the full stack trace"))) {
                break;
            } else if (l.startsWith("[ERROR]")) {
                d.add(l.substring("[ERROR]".length()).trim());
            } else if (l.startsWith("[")) {
                break;
            }
        }
        return d;
    }

    /**
     * Maps a plugin prefix from a mojo header to {@code groupId:artifactId}.
     *
     * @param prefix plugin prefix (e.g. {@code compiler})
     * @param prefixes known mapping from an effective model
     * @return plugin key, or {@code prefix:<prefix>} if unknown
     */
    static String gaForPrefix(String prefix, Map<String, String> prefixes) {
        if (prefix.contains(".")) {
            return prefix;
        }
        String known = prefixes.get(prefix);
        if (known != null) {
            return known;
        }
        return APACHE_PREFIXES.contains(prefix)
                ? Pom.DEFAULT_PLUGIN_GROUP + ":maven-" + prefix + "-plugin"
                : "prefix:" + prefix;
    }

    /**
     * Derives the conventional goal prefix of a plugin artifactId.
     *
     * @param artifactId plugin artifactId
     * @return prefix
     */
    static String prefixOf(String artifactId) {
        if (artifactId.startsWith("maven-") && artifactId.endsWith("-plugin")) {
            return artifactId.substring(6, artifactId.length() - 7);
        }
        if (artifactId.endsWith("-maven-plugin")) {
            return artifactId.substring(0, artifactId.length() - 13);
        }
        return artifactId.endsWith("-plugin")
                ? artifactId.substring(0, artifactId.length() - 7)
                : artifactId;
    }
}

// =====================================================================================================================
// SECTION: Rule context and fix loop (phase "fix" of section 1, details in section 6 of the
// specification)
// =====================================================================================================================

/**
 * The {@link RuleContext} used at run time. Caches are pure memoization; facts change only via
 * {@link #afterBuild}.
 */
final class DefaultRuleContext implements RuleContext {
    private final ProjectView view;
    private final RepositoryClient repositories;
    private final List<Repository> repositoryList;
    private final Optional<WrapperScripts> scripts;
    private final EffectiveModel effective;
    private final Set<String> ignoringManagement;
    private final Map<String, Reactor> reactors = new HashMap<>();
    private final Map<String, Optional<Integer>> javaRequirements = new HashMap<>();
    private final Map<String, List<String>> versions;

    /**
     * Creates a context without trial-build facts.
     *
     * @param view project view
     * @param repositories repository client
     * @param repositoryList repositories the project resolves from
     * @param scripts wrapper scripts, if available
     */
    DefaultRuleContext(
            ProjectView view,
            RepositoryClient repositories,
            List<Repository> repositoryList,
            Optional<WrapperScripts> scripts) {
        this(view, repositories, repositoryList, scripts, null, Set.of(), new HashMap<>());
    }

    private DefaultRuleContext(
            ProjectView view,
            RepositoryClient repositories,
            List<Repository> repositoryList,
            Optional<WrapperScripts> scripts,
            EffectiveModel effective,
            Set<String> ignoringManagement,
            Map<String, List<String>> versions) {
        this.view = view;
        this.repositories = repositories;
        this.repositoryList = repositoryList;
        this.scripts = scripts;
        this.effective = effective;
        this.ignoringManagement = Set.copyOf(ignoringManagement);
        this.versions = versions;
    }

    /**
     * Returns the context to use after a trial build of {@code state}.
     *
     * <ul>
     *   <li>Rules always see the effective model of the first trial build (the migrated base
     *       state): every round re-applies rules to the base state, so a rule that reacted to that
     *       model must see the same model again, or it would undo its own change in the next round.
     *   <li>{@link #pluginsIgnoringManagement()} grows by plugins whose effective version in {@code
     *       model} is still below the known minimum although the reactor manages a newer version.
     *   <li>Java requirements are re-read because the build may have downloaded new plugin
     *       versions.
     * </ul>
     *
     * @param model effective model of the latest build, or null
     * @param state the state that was built
     * @return the context for the next round
     */
    DefaultRuleContext afterBuild(EffectiveModel model, ProjectState state) {
        Set<String> stuck = new TreeSet<>(ignoringManagement);
        if (model != null) {
            Reactor reactor = reactor(state);
            for (EffectiveProject p : model.projects()) {
                p.plugins()
                        .forEach((ga, v) -> {
                            Optional<KnownPluginMinimum> k = Knowledge.pluginMinimum(ga);
                            if (k.isPresent()
                                    && v != null
                                    && KnownPluginMinimumRule.wantedVersion(v, k.get()) != null
                                    && PluginEdits.hasDeclaredVersion(reactor, ga)) {
                                stuck.add(ga);
                            }
                        });
            }
        }
        return new DefaultRuleContext(
                view,
                repositories,
                repositoryList,
                scripts,
                effective != null ? effective : model,
                stuck,
                versions);
    }

    @Override
    public Set<String> pluginsIgnoringManagement() {
        return ignoringManagement;
    }

    @Override
    public ProjectView view() {
        return view;
    }

    @Override
    public Optional<EffectiveModel> effectiveModel() {
        return Optional.ofNullable(effective);
    }

    @Override
    public Optional<WrapperScripts> wrapperScripts() {
        return scripts;
    }

    @Override
    public Optional<String> repositoryPom(Gav gav) {
        String path =
                gav.groupId().replace('.', '/')
                        + "/"
                        + gav.artifactId()
                        + "/"
                        + gav.version()
                        + "/"
                        + gav.artifactId()
                        + "-"
                        + gav.version()
                        + ".pom";
        return repositories.local(path).map(b -> new String(b, StandardCharsets.UTF_8));
    }

    @Override
    public Reactor reactor(ProjectState state) {
        return reactors.computeIfAbsent(state.fingerprint(), k -> Reactor.of(state));
    }

    @Override
    public List<String> availableVersions(String ga) {
        return versions.computeIfAbsent(
                ga,
                k -> {
                    String[] p = k.split(":", 2);
                    return p.length < 2
                            ? List.of()
                            : repositories.versions(p[0], p[1], repositoryList);
                });
    }

    @Override
    public int minimumBuildJdk(ProjectState state) {
        return JavaRequirements.minimumBuildJdk(
                pluginVersions(state),
                (ga, v) ->
                        javaRequirements.computeIfAbsent(
                                ga + ":" + v, k -> repositories.pluginRequiredJava(ga, v)));
    }

    /**
     * Returns the plugin versions a state uses: literal (or property-resolved) declarations plus
     * effective-model versions of undeclared plugins.
     *
     * @param state project state
     * @return plugin key to version
     */
    Map<String, String> pluginVersions(ProjectState state) {
        Reactor reactor = reactor(state);
        Map<String, String> result = new TreeMap<>();
        if (effective != null) {
            effective
                    .projects()
                    .forEach(p ->
                            p.plugins()
                                    .forEach((ga, v) -> {
                                        if (v != null) {
                                            result.merge(
                                                    ga,
                                                    v,
                                                    (a, b) ->
                                                            MavenVersion.compare(a, b) >= 0
                                                                    ? a
                                                                    : b);
                                        }
                                    }));
        }
        for (Pom pom : reactor.poms().values()) {
            for (XmlElement plugin : pom.allPlugins()) {
                VersionLocation.of(reactor, pom, plugin)
                        .map(VersionLocation::value)
                        .filter(v -> !v.contains("${"))
                        .ifPresent(v -> result.put(pom.pluginKey(plugin), v));
            }
        }
        return result;
    }
}

/** Computes the minimum build JDK (section 3). */
final class JavaRequirements {
    private JavaRequirements() {}

    /**
     * Returns the maximum of Java 17 (Maven 4) and the Java requirements of all plugin versions.
     *
     * @param plugins plugin key to version
     * @param lookup Java requirement of a plugin version, if known
     * @return minimum JDK feature version
     */
    static int minimumBuildJdk(
            Map<String, String> plugins, BiFunction<String, String, Optional<Integer>> lookup) {
        int min = Target.MAVEN_MIN_JAVA;
        for (Map.Entry<String, String> e : plugins.entrySet()) {
            min = Math.max(min, lookup.apply(e.getKey(), e.getValue()).orElse(0));
        }
        return min;
    }

    /**
     * Explains the minimum: which plugins (if any) require more than Java 17.
     *
     * @param plugins plugin key to version
     * @param lookup Java requirement lookup
     * @return human-readable reasons
     */
    static List<String> reasons(
            Map<String, String> plugins, BiFunction<String, String, Optional<Integer>> lookup) {
        List<String> r = new ArrayList<>();
        r.add("Java " + Target.MAVEN_MIN_JAVA + ": required by Maven " + Target.MAVEN_VERSION);
        for (Map.Entry<String, String> e : plugins.entrySet()) {
            lookup.apply(e.getKey(), e.getValue())
                    .filter(v -> v > Target.MAVEN_MIN_JAVA)
                    .ifPresent(v ->
                            r.add(
                                    "Java "
                                            + v
                                            + ": required by "
                                            + e.getKey()
                                            + ":"
                                            + e.getValue()
                                            + " (plugin descriptor requiredJavaVersion)"));
        }
        return r;
    }
}

/**
 * One fix attempt.
 *
 * @param number attempt number (1-based) for its fix target
 * @param description what was tried
 * @param buildId trial build that judged it
 * @param success whether it removed every problem of its target without causing a new one there
 * @param reason why it failed (or "fixed")
 */
record Attempt(int number, String description, String buildId, boolean success, String reason) {}

/**
 * Final state of a fix target after the fix loop.
 *
 * @param problems the problems attributed to the target (first one first)
 * @param cause likely cause (applied changes or Maven 4 itself)
 * @param attempts all attempts
 * @param fixed whether all its problems are gone
 * @param resolution what fixed it, or why it is unresolved
 * @param firstBuild build that first reported it
 */
record ProblemOutcome(
        List<Problem> problems,
        String cause,
        List<Attempt> attempts,
        boolean fixed,
        String resolution,
        String firstBuild) {

    /** Returns the first (representative) problem. */
    Problem problem() {
        return problems.get(0);
    }
}

/**
 * A fix target: every problem that a fix rule attributes to the same scope (e.g. one plugin or one
 * extension). All of them share one candidate list, one search and one attempt budget, so that
 * fixes for different symptoms of the same cause cannot undo each other. A candidate succeeds when
 * no problem of its scope remains.
 */
final class FixTarget {
    final String scope;
    final String ruleId;
    final List<FixCandidate> candidates;
    final String firstBuild;
    final Map<String, Problem> problems = new LinkedHashMap<>();
    final List<Attempt> attempts = new ArrayList<>();
    final Set<Integer> tried = new HashSet<>();
    String cause;
    int lowestWorking = -1;
    int highestFailing = -1;
    int tentative = -1;
    boolean closed;
    boolean fixed;
    boolean inconclusive;
    String judgedIn;
    String resolution = "";

    /**
     * Creates a target.
     *
     * @param scope scope key (from the candidates, or "problem:<key>" when no rule applies)
     * @param ruleId fix rule id, or null
     * @param candidates candidates in preference order (may be empty)
     * @param firstBuild build that first reported a problem of this target
     */
    FixTarget(String scope, String ruleId, List<FixCandidate> candidates, String firstBuild) {
        this.scope = scope;
        this.ruleId = ruleId;
        this.candidates = List.copyOf(candidates);
        this.firstBuild = firstBuild;
    }

    /** Returns true if the search has not started and has candidates to try. */
    boolean startable() {
        return !closed && tentative < 0 && tried.isEmpty() && !candidates.isEmpty();
    }

    /** Returns true if the target is open but nothing is being tried. */
    boolean idle() {
        return !closed && tentative < 0;
    }

    /** Returns the accepted candidate (lowest known working), if any. */
    Optional<FixCandidate> accepted() {
        return lowestWorking < 0 ? Optional.empty() : Optional.of(candidates.get(lowestWorking));
    }

    /** Returns the candidate active in the next build: the tentative one, else the accepted one. */
    Optional<FixCandidate> active() {
        return tentative >= 0 ? Optional.of(candidates.get(tentative)) : accepted();
    }

    /**
     * Chooses the next candidate: the lowest first; after a failure of the lowest, the highest
     * (does any work?); then bisection between the highest failing and the lowest working
     * candidate. Assumes that once a version works, later versions work too.
     *
     * @return next index, or -1 if nothing is left to try
     */
    int nextIndex() {
        if (lowestWorking >= 0) {
            int mid = (highestFailing + lowestWorking) / 2;
            return mid > highestFailing && mid < lowestWorking && !tried.contains(mid) ? mid : -1;
        }
        if (!tried.contains(0)) {
            return 0;
        }
        int last = candidates.size() - 1;
        return last > 0 && !tried.contains(last) ? last : -1;
    }

    /**
     * Starts the next attempt or closes the target when the budget or the candidates are exhausted.
     */
    void continueSearch() {
        int next = attempts.size() >= Target.MAX_FIX_ATTEMPTS ? -1 : nextIndex();
        if (next < 0) {
            close();
            return;
        }
        tentative = next;
        tried.add(next);
    }

    /** Ends the search; the target is fixed if a working candidate was found. */
    void close() {
        closed = true;
        tentative = -1;
        fixed = accepted().isPresent();
        resolution =
                fixed
                        ? "fixed by: " + accepted().get().description()
                        : candidates.isEmpty() ? "no fix rule applies" : "no attempt fixed it";
    }

    /** Returns the outcome record. */
    ProblemOutcome outcome() {
        return new ProblemOutcome(
                List.copyOf(problems.values()),
                cause,
                List.copyOf(attempts),
                fixed,
                resolution,
                firstBuild);
    }
}

/**
 * Settings of the trial builds.
 *
 * @param goals goals to run
 * @param extraArgs extra arguments
 * @param jdks available JDKs
 * @param baseline problems of the baseline (null if no baseline ran)
 * @param baselineBuild the baseline build whose log gave {@code baseline} (null if none ran); its
 *     log is parsed again with the plugin prefixes of trial builds
 * @param baselineBytecode main-class bytecode levels of the baseline
 */
record TrialSettings(
        List<String> goals,
        List<String> extraArgs,
        List<Jdk> jdks,
        List<Problem> baseline,
        BuildResult baselineBuild,
        Map<String, Integer> baselineBytecode) {}

/**
 * Result of the fix loop.
 *
 * @param state final state
 * @param changes change records of accepted fixes and of migration rules re-applied after builds
 * @param outcomes fix-target outcomes (fixed and unresolved)
 * @param preexisting problems that also occur in the baseline
 * @param builds all builds run
 * @param lastBuild the build of the final state, if any
 * @param context the context reflecting the final state
 * @param buildJdk JDK used for trial builds
 */
record FixLoopResult(
        ProjectState state,
        List<ChangeRecord> changes,
        List<ProblemOutcome> outcomes,
        List<Problem> preexisting,
        List<BuildResult> builds,
        Optional<BuildResult> lastBuild,
        DefaultRuleContext context,
        Optional<Jdk> buildJdk) {}

/** Drives trial builds and fix rules until nothing more can be done (section 6). */
final class FixLoop {
    private static final int MAX_ROUNDS = 40;
    private final TrialBuilds builds;
    private final StateComposer composer;
    private final ProblemTriage triage;
    private final PrintStream progress;

    /**
     * Creates a fix loop.
     *
     * @param runner build runner
     * @param migrationRules migration rules (re-applied after every build)
     * @param fixRules fix rules
     * @param settings trial settings
     * @param progress progress output
     */
    FixLoop(
            BuildRunner runner,
            List<MigrationRule> migrationRules,
            List<FixRule> fixRules,
            TrialSettings settings,
            PrintStream progress) {
        this.builds = new TrialBuilds(runner, settings);
        this.composer = new StateComposer(migrationRules, fixRules);
        this.triage = new ProblemTriage(fixRules, settings);
        this.progress = progress;
    }

    /**
     * Runs the loop: build, classify problems into fix targets, judge the attempts of the previous
     * round, start or continue searches, and repeat until the state no longer changes.
     *
     * @param base state after the migration rules
     * @param baseChanges change records of the migration rules (used to name likely causes)
     * @param initialContext rule context without trial-build facts
     * @return the result
     */
    FixLoopResult run(
            ProjectState base, List<ChangeRecord> baseChanges, DefaultRuleContext initialContext) {
        FixRun run = new FixRun(base, baseChanges, initialContext);
        for (int round = 1; round <= MAX_ROUNDS; round++) {
            Optional<FixLoopResult> done = round(run, round);
            if (done.isPresent()) {
                return done.get();
            }
        }
        FixDecisions.finish(run.targets, Map.of());
        StateComposer.Composed end = composer.compose(base, run.targets, run.ctx, run.lastId());
        return run.result(end, builds.built(end));
    }

    /** Runs one round; returns the result when the loop is finished. */
    private Optional<FixLoopResult> round(FixRun run, int round) {
        StateComposer.Composed composed =
                composer.compose(run.base, run.targets, run.ctx, run.lastId());
        ProjectState state = composed.state();
        run.jdk = JdkFinder.choose(builds.settings().jdks(), run.ctx.minimumBuildJdk(state));
        BuildResult build = builds.build(state, run.jdk.orElse(null), run.offline(composed), round);
        run.record(build);
        if (!build.mavenRan()) {
            progress.println(
                    "  Maven "
                            + Target.MAVEN_VERSION
                            + " could not run; continuing without trial-build verification");
            return Optional.of(run.result(composed, Optional.of(build)));
        }
        EffectiveModel latest = ProblemTriage.parseModel(build).orElse(null);
        run.ctx = run.ctx.afterBuild(latest, state);
        Map<String, Problem> open =
                triage.openProblems(build, latest, state, run.ctx, run.preexisting);
        Set<String> reached =
                LogParser.executions(build, latest == null ? Map.of() : LogParser.prefixes(latest));
        Set<String> caused =
                ProblemTriage.causedCandidates(open, run.previousKeys, run.previousExecutions);
        run.previousKeys = open.keySet();
        run.previousExecutions = reached;
        Map<String, List<Problem>> byScope =
                triage.classify(open, run.targets, state, run.ctx, run.baseChanges, build);
        boolean failed = FixJudge.judge(run.targets, byScope, caused, build, reached);
        FixDecisions.advance(run.targets, byScope, failed ? caused : Set.of(), build);
        StateComposer.Composed next = composer.compose(run.base, run.targets, run.ctx, build.id());
        Optional<BuildResult> alreadyBuilt = builds.built(next);
        if (run.targets.values().stream().noneMatch(t -> t.tentative >= 0)
                && alreadyBuilt.isPresent()) {
            FixDecisions.finish(run.targets, byScope);
            return Optional.of(run.result(next, alreadyBuilt));
        }
        return Optional.empty();
    }
}

/** Mutable state of one fix-loop run (kept in one place so that the round logic stays readable). */
final class FixRun {
    final ProjectState base;
    final List<ChangeRecord> baseChanges;
    final Map<String, FixTarget> targets = new LinkedHashMap<>();
    final Map<String, Problem> preexisting = new LinkedHashMap<>();
    final List<BuildResult> builds = new ArrayList<>();
    DefaultRuleContext ctx;
    Optional<Jdk> jdk = Optional.empty();
    Set<String> previousKeys = Set.of();
    Set<String> previousExecutions;
    private boolean resolvedOnce;
    private BuildResult last;

    /**
     * Starts a run.
     *
     * @param base migrated base state
     * @param baseChanges changes of the migration rules
     * @param ctx initial rule context
     */
    FixRun(ProjectState base, List<ChangeRecord> baseChanges, DefaultRuleContext ctx) {
        this.base = base;
        this.baseChanges = baseChanges;
        this.ctx = ctx;
    }

    /** Returns the id of the latest build, or null before the first build. */
    String lastId() {
        return last == null ? null : last.id();
    }

    /**
     * Decides whether the next build may run offline: once every artifact was resolved, and as long
     * as no candidate needs a new download.
     *
     * @param composed the state to build
     * @return whether to pass {@code -o}
     */
    boolean offline(StateComposer.Composed composed) {
        boolean needsNetwork =
                targets.values().stream()
                        .anyMatch(t ->
                                t.tentative >= 0 && t.candidates.get(t.tentative).needsNetwork());
        return resolvedOnce && !needsNetwork && !composed.changedVersions();
    }

    /**
     * Records a finished build.
     *
     * @param build the build
     */
    void record(BuildResult build) {
        if (!builds.contains(build)) {
            builds.add(build);
        }
        last = build;
        resolvedOnce |= build.resolvedEverything();
    }

    /**
     * Assembles the result for a composed state.
     *
     * @param composed final state with its change records
     * @param build build of that state, if known
     * @return the result
     */
    FixLoopResult result(StateComposer.Composed composed, Optional<BuildResult> build) {
        List<ProblemOutcome> outcomes = targets.values().stream().map(FixTarget::outcome).toList();
        return new FixLoopResult(
                composed.state(),
                composed.changes(),
                outcomes,
                List.copyOf(preexisting.values()),
                List.copyOf(builds),
                build.isPresent() ? build : Optional.ofNullable(last),
                ctx,
                jdk);
    }
}

/**
 * Runs trial builds with a cache (same state, JDK and mode give the same result) and an online
 * retry.
 */
final class TrialBuilds {
    private final BuildRunner runner;
    private final TrialSettings settings;
    private final Map<String, BuildResult> cache = new HashMap<>();
    private final Map<String, BuildResult> byState = new HashMap<>();

    /**
     * Creates the build service.
     *
     * @param runner runner
     * @param settings goals, arguments and JDKs
     */
    TrialBuilds(BuildRunner runner, TrialSettings settings) {
        this.runner = runner;
        this.settings = settings;
    }

    /** Returns the trial settings. */
    TrialSettings settings() {
        return settings;
    }

    /**
     * Builds a state, reusing an earlier identical build. An offline build that misses artifacts is
     * repeated online.
     *
     * @param state the state
     * @param jdk JDK, or null
     * @param offline whether to try offline first
     * @param round round number (for the log file name)
     * @return the build result
     */
    BuildResult build(ProjectState state, Jdk jdk, boolean offline, int round) {
        BuildResult r = cached(state, jdk, offline, round);
        if (offline && !r.resolvedEverything()) {
            r = cached(state, jdk, /* offline= */ false, round);
        }
        byState.put(state.fingerprint(), r);
        return r;
    }

    /**
     * Returns the build of a state if it was already built.
     *
     * @param composed the state
     * @return the earlier build, if any
     */
    Optional<BuildResult> built(StateComposer.Composed composed) {
        return Optional.ofNullable(byState.get(composed.state().fingerprint()));
    }

    private BuildResult cached(ProjectState state, Jdk jdk, boolean offline, int round) {
        String key = state.fingerprint() + "|" + (jdk == null ? "" : jdk.home()) + "|" + offline;
        return cache.computeIfAbsent(
                key,
                k ->
                        runner.run(
                                new BuildRequest(
                                        "trial-" + round,
                                        state,
                                        new MavenCommand.Wrapper(),
                                        settings.goals(),
                                        settings.extraArgs(),
                                        jdk,
                                        offline,
                                        /* effectivePom= */ true)));
    }
}

/**
 * Turns the base state plus the active candidates of all fix targets into the state of the next
 * build.
 */
final class StateComposer {
    private final List<MigrationRule> migrationRules;
    private final List<FixRule> fixRules;

    /**
     * A composed state with its change records.
     *
     * @param state the state
     * @param changes records of candidate and re-applied migration-rule changes
     * @param changedVersions whether tentative candidates change versions (the build must be
     *     online)
     */
    record Composed(ProjectState state, List<ChangeRecord> changes, boolean changedVersions) {}

    /**
     * Creates the composer.
     *
     * @param migrationRules migration rules re-applied after the candidates
     * @param fixRules fix rules (for change-log metadata)
     */
    StateComposer(List<MigrationRule> migrationRules, List<FixRule> fixRules) {
        this.migrationRules = migrationRules;
        this.fixRules = fixRules;
    }

    /**
     * Applies the active candidate of every target to the base state, then re-applies the migration
     * rules (so that, for example, a raised minimum JDK is written to the enforcer rule again).
     *
     * @param base migrated base state
     * @param targets fix targets
     * @param ctx rule context
     * @param buildId latest build id (for change records of re-applied rules)
     * @return the composed state
     */
    Composed compose(
            ProjectState base,
            Map<String, FixTarget> targets,
            DefaultRuleContext ctx,
            String buildId) {
        ProjectState s = base;
        List<ChangeRecord> changes = new ArrayList<>();
        boolean versions = false;
        for (FixTarget t : targets.values()) {
            Optional<FixCandidate> c = t.active();
            if (c.isEmpty()) {
                continue;
            }
            ApplyResult r = FindingApplier.apply(s, plan(c.get(), s));
            s = r.state();
            versions |= c.get().needsNetwork() && t.tentative >= 0;
            changes.addAll(records(t, r.applied()));
        }
        MigrationResult rerun = MigrationEngine.run(s, migrationRules, ctx, buildId);
        changes.addAll(rerun.changes());
        return new Composed(rerun.state(), changes, versions);
    }

    private static List<Finding> plan(FixCandidate c, ProjectState s) {
        try {
            return c.plan().apply(s);
        } catch (XmlException | IllegalStateException e) {
            return List.of();
        }
    }

    private List<ChangeRecord> records(FixTarget t, List<Finding> applied) {
        RuleInfo info =
                fixRules.stream()
                        .filter(fr -> fr.info().id().equals(t.ruleId))
                        .findFirst()
                        .map(FixRule::info)
                        .orElse(PluginVersionSearchRule.INFO);
        String judged =
                t.attempts.stream()
                        .filter(Attempt::success)
                        .reduce((a, b) -> b)
                        .map(Attempt::buildId)
                        .orElse(null);
        String fixes = t.problems.values().iterator().next().describe();
        return applied.stream()
                .map(f ->
                        new ChangeRecord(
                                info.id(),
                                info.kind(),
                                f.path(),
                                f.message() + " [fixes: " + fixes + "]",
                                info.rationale(),
                                info.source(),
                                judged))
                .toList();
    }
}

/** Turns a build into open problems and assigns them to fix targets. */
final class ProblemTriage {
    private final List<FixRule> fixRules;
    private final TrialSettings settings;
    private final Map<Map<String, String>, List<Problem>> baselineByPrefixes = new HashMap<>();

    /**
     * Creates the triage.
     *
     * @param fixRules fix rules (asked in order for candidates)
     * @param settings trial settings (baseline problems and bytecode levels)
     */
    ProblemTriage(List<FixRule> fixRules, TrialSettings settings) {
        this.fixRules = fixRules;
        this.settings = settings;
    }

    /**
     * Parses the effective POM written by a build.
     *
     * @param build the build
     * @return the model, if present and parseable
     */
    static Optional<EffectiveModel> parseModel(BuildResult build) {
        try {
            return build.effectivePom().map(EffectiveModel::parse);
        } catch (XmlException e) {
            return Optional.empty();
        }
    }

    /**
     * Parses a build, adds post-build checks, drops artifacts of offline builds, and separates
     * pre-existing problems (also in the baseline) from open ones.
     *
     * @param build the build
     * @param latest effective model of the build, or null
     * @param state the state that was built
     * @param ctx rule context
     * @param preexisting receives pre-existing problems
     * @return open problems by key
     */
    Map<String, Problem> openProblems(
            BuildResult build,
            EffectiveModel latest,
            ProjectState state,
            RuleContext ctx,
            Map<String, Problem> preexisting) {
        List<Problem> problems =
                new ArrayList<>(
                        LogParser.parse(
                                build, latest == null ? Map.of() : LogParser.prefixes(latest)));
        problems.addAll(
                bytecodeProblems(
                        build,
                        settings.baselineBytecode(),
                        Knowledge.lowestSourceLevel(ctx.minimumBuildJdk(state))));
        List<Problem> baseline = baselineProblems(latest);
        Map<String, Problem> open = new LinkedHashMap<>();
        for (Problem p : problems) {
            boolean offlineArtifact =
                    build.request().offline()
                            && p.kind() != ProblemKind.MOJO_FAILURE
                            && p.message().toLowerCase(Locale.ROOT).contains("offline");
            if (offlineArtifact) {
                continue;
            }
            if (baseline != null && Baselines.isPreexisting(p, baseline)) {
                preexisting.putIfAbsent(p.key(), p);
            } else {
                open.put(p.key(), p);
            }
        }
        return open;
    }

    /**
     * Returns the baseline problems parsed with the same plugin prefixes as the trial build. The
     * baseline has an effective POM only with --verify; without it, a problem of a plugin outside
     * org.apache.maven.plugins gets the plugin {@code prefix:<goal prefix>}, while the trial build
     * names the plugin by groupId:artifactId, so a pre-existing problem would never match and be
     * "fixed" with a plugin upgrade. The prefixes of the trial build's effective model are
     * completed with the baseline's own (which win, as they describe the baseline's plugins).
     *
     * @param latest effective model of the trial build, or null
     * @return baseline problems, or null if no baseline ran
     */
    private List<Problem> baselineProblems(EffectiveModel latest) {
        BuildResult build = settings.baselineBuild();
        if (settings.baseline() == null || build == null || latest == null) {
            return settings.baseline();
        }
        Map<String, String> prefixes = new HashMap<>(LogParser.prefixes(latest));
        parseModel(build).ifPresent(m -> prefixes.putAll(LogParser.prefixes(m)));
        return baselineByPrefixes.computeIfAbsent(prefixes, p -> LogParser.parse(build, p));
    }

    /**
     * Assigns every open problem to a fix target (creating targets as needed) and returns the open
     * problems per scope. The scope is the scope key of the first candidate of the first fix rule
     * that handles the problem.
     *
     * @param open open problems
     * @param targets fix targets (updated)
     * @param state current state
     * @param ctx rule context
     * @param baseChanges migration changes (to name likely causes)
     * @param build the build
     * @return problems per scope
     */
    Map<String, List<Problem>> classify(
            Map<String, Problem> open,
            Map<String, FixTarget> targets,
            ProjectState state,
            RuleContext ctx,
            List<ChangeRecord> baseChanges,
            BuildResult build) {
        Map<String, List<Problem>> byScope = new LinkedHashMap<>();
        for (Problem p : open.values()) {
            FixTarget t = targetFor(p, targets, state, ctx, build);
            if (t.cause == null) {
                t.cause = Causes.likelyCause(p, baseChanges, settings.baseline() == null);
            }
            t.problems.putIfAbsent(p.key(), p);
            byScope.computeIfAbsent(t.scope, k -> new ArrayList<>()).add(p);
        }
        return byScope;
    }

    private FixTarget targetFor(
            Problem p,
            Map<String, FixTarget> targets,
            ProjectState state,
            RuleContext ctx,
            BuildResult build) {
        for (FixTarget t : targets.values()) {
            if (t.tentative >= 0 && t.problems.containsKey(p.key())) {
                // The problem is judged by the target whose candidate is being tried. Asking the
                // rules again fails for the last candidate (the newest plugin version has no newer
                // version to offer), so the problem would move to a new target and the attempt
                // would count as a fix although the problem is still reported.
                return t;
            }
        }
        for (FixRule rule : fixRules) {
            List<FixCandidate> c = rule.candidates(p, state, ctx);
            if (!c.isEmpty()) {
                return targets.computeIfAbsent(
                        c.get(0).scopeKey(),
                        scope -> new FixTarget(scope, rule.info().id(), c, build.id()));
            }
        }
        return targets.computeIfAbsent(
                "problem:" + p.key(), scope -> new FixTarget(scope, null, List.of(), build.id()));
    }

    /**
     * Returns the keys of new problems that a change can have caused: problems not reported by the
     * previous build in a plugin execution the previous build also reached, or from Maven core.
     * Problems in executions the previous build never reached were only unmasked because the build
     * got further.
     *
     * @param open open problems
     * @param previousKeys open problem keys of the previous build
     * @param previousExecutions executions reached by the previous build (null for the first build)
     * @return keys of problems a change may have caused
     */
    static Set<String> causedCandidates(
            Map<String, Problem> open, Set<String> previousKeys, Set<String> previousExecutions) {
        Set<String> result = new HashSet<>();
        if (previousExecutions == null) {
            return result;
        }
        for (Problem p : open.values()) {
            boolean reachedBefore =
                    p.pluginGa() == null
                            || previousExecutions.contains(p.module() + "|" + p.pluginGa());
            if (!previousKeys.contains(p.key()) && reachedBefore) {
                result.add(p.key());
            }
        }
        return result;
    }

    /**
     * Compares main-class bytecode levels with the baseline. A level the compile-target floor
     * raised is expected.
     */
    private static List<Problem> bytecodeProblems(
            BuildResult build, Map<String, Integer> baseline, int floor) {
        List<Problem> result = new ArrayList<>();
        for (Map.Entry<String, Integer> e : build.bytecode().entrySet()) {
            Integer before = baseline.get(e.getKey());
            Integer expected = before == null ? null : Math.max(before, floor);
            if (expected != null && !expected.equals(e.getValue())) {
                String module = e.getKey().isEmpty() ? "(root)" : e.getKey();
                result.add(
                        new Problem(
                                ProblemKind.BYTECODE_CHANGE,
                                "BYTECODE|" + module,
                                module,
                                CompilerForSourcesRule.COMPILER,
                                "main classes compiled for Java "
                                        + e.getValue()
                                        + " instead of Java "
                                        + expected,
                                List.of()));
            }
        }
        return result;
    }
}

/** Judges the candidates tried in a trial build (success, failure or inconclusive). */
final class FixJudge {
    private FixJudge() {}

    /**
     * Judges the tentative candidates against this build. A candidate fails if problems of its
     * scope remain or, when it was the only candidate in the round, if the build reports a problem
     * it may have caused. A success that relies on executions the failed build never reached is
     * inconclusive while other targets can still make progress.
     *
     * @param targets fix targets
     * @param byScope open problems per scope
     * @param causedKeys problems a change may have caused
     * @param build the build
     * @param reached executions the build reached
     * @return true if any candidate failed
     */
    static boolean judge(
            Map<String, FixTarget> targets,
            Map<String, List<Problem>> byScope,
            Set<String> causedKeys,
            BuildResult build,
            Set<String> reached) {
        List<FixTarget> active =
                targets.values().stream().filter(t -> t.tentative >= 0 && !t.closed).toList();
        boolean anyFailed = false;
        for (FixTarget t : active) {
            t.judgedIn = build.id();
            t.inconclusive = false;
            List<Problem> remaining = byScope.getOrDefault(t.scope, List.of());
            List<Problem> caused =
                    active.size() == 1 ? causedBy(t, byScope, causedKeys) : List.of();
            if (!build.timedOut()
                    && remaining.isEmpty()
                    && caused.isEmpty()
                    && unreached(t, build, reached)
                    && othersCanProgress(t, targets, byScope)) {
                t.inconclusive = true;
                continue;
            }
            Attempt a = attempt(t, build, remaining, caused);
            t.attempts.add(a);
            if (a.success()) {
                t.lowestWorking = t.tentative;
            } else {
                t.highestFailing = Math.max(t.highestFailing, t.tentative);
                anyFailed = true;
            }
            t.tentative = -1;
            t.continueSearch();
        }
        return anyFailed;
    }

    private static Attempt attempt(
            FixTarget t, BuildResult build, List<Problem> remaining, List<Problem> caused) {
        String tried = t.candidates.get(t.tentative).description();
        int number = t.attempts.size() + 1;
        if (build.timedOut()) {
            return new Attempt(
                    number, tried, build.id(), /* success= */ false, "the trial build timed out");
        }
        if (remaining.isEmpty() && caused.isEmpty()) {
            return new Attempt(number, tried, build.id(), /* success= */ true, "fixed");
        }
        String why =
                remaining.isEmpty()
                        ? "caused a new problem: " + caused.get(0).describe()
                        : "still reported: " + remaining.get(0).describe();
        return new Attempt(number, tried, build.id(), /* success= */ false, why);
    }

    private static List<Problem> causedBy(
            FixTarget t, Map<String, List<Problem>> byScope, Set<String> causedKeys) {
        return byScope.entrySet().stream()
                .filter(e -> !e.getKey().equals(t.scope))
                .flatMap(e -> e.getValue().stream())
                .filter(p -> causedKeys.contains(p.key()))
                .toList();
    }

    private static boolean unreached(FixTarget t, BuildResult build, Set<String> reached) {
        return build.exitCode() != 0
                && t.problems.values().stream()
                        .anyMatch(p ->
                                p.pluginGa() != null
                                        && !reached.contains(p.module() + "|" + p.pluginGa()));
    }

    private static boolean othersCanProgress(
            FixTarget t, Map<String, FixTarget> targets, Map<String, List<Problem>> byScope) {
        return byScope.keySet().stream()
                .filter(s -> !s.equals(t.scope))
                .map(targets::get)
                .anyMatch(o -> o != null && !o.closed && !o.candidates.isEmpty());
    }
}

/** Starts, continues, reopens or closes the searches of the fix loop. */
final class FixDecisions {
    private FixDecisions() {}

    /**
     * Returns true for targets whose fix can affect the whole build (core extensions,
     * default-binding pins, file-level changes). They are tried alone in a round so that their
     * effect can be judged.
     *
     * @param t the target
     * @return whether it is global
     */
    static boolean global(FixTarget t) {
        return !t.scope.startsWith("plugin:");
    }

    /**
     * Starts searches for new targets, reopens targets whose problems came back, and closes targets
     * whose problems vanished. Problems that a failed candidate may have caused are left alone for
     * one round: the candidate is reverted first and they are judged again in the next build.
     *
     * @param targets fix targets
     * @param byScope open problems per scope
     * @param deferredKeys problems to leave alone this round
     * @param build the build
     */
    static void advance(
            Map<String, FixTarget> targets,
            Map<String, List<Problem>> byScope,
            Set<String> deferredKeys,
            BuildResult build) {
        Busy busy = new Busy(targets);
        for (FixTarget t : targets.values()) {
            List<Problem> reported = byScope.get(t.scope);
            if (leaveAlone(t, reported, deferredKeys, build)) {
                continue;
            }
            if (reported != null && t.startable()) {
                busy.tryStart(t);
            } else if (reported != null && t.closed && t.fixed) {
                reopen(t, reported.get(0), build);
            } else if (t.idle()) {
                closeIdle(t, reported != null);
            }
        }
    }

    /**
     * Returns true for targets judged in this build, and for targets whose problems may have been
     * caused by a candidate that failed in this build (they are looked at again after the revert).
     */
    private static boolean leaveAlone(
            FixTarget t, List<Problem> reported, Set<String> deferredKeys, BuildResult build) {
        boolean deferred =
                reported != null && reported.stream().allMatch(p -> deferredKeys.contains(p.key()));
        return build.id().equals(t.judgedIn) || (deferred && (t.tried.isEmpty() || t.closed));
    }

    private static void reopen(FixTarget t, Problem back, BuildResult build) {
        t.attempts.add(
                new Attempt(
                        t.attempts.size() + 1,
                        "keep "
                                + t.accepted()
                                        .map(FixCandidate::description)
                                        .orElse("the earlier state"),
                        build.id(),
                        /* success= */ false,
                        "the problem came back: " + back.describe()));
        t.closed = false;
        t.fixed = false;
        t.highestFailing = Math.max(t.highestFailing, t.lowestWorking);
        t.lowestWorking = -1;
        t.continueSearch();
    }

    private static void closeIdle(FixTarget t, boolean reported) {
        if (reported && !t.candidates.isEmpty()) {
            return;
        }
        t.close();
        if (!reported && !t.fixed) {
            t.fixed = true;
            t.resolution = "no longer reported after other changes";
        }
    }

    /**
     * Closes all targets at the end; a target whose problems are no longer reported counts as
     * fixed.
     *
     * @param targets fix targets
     * @param byScope open problems of the final build per scope (empty if unknown)
     */
    static void finish(Map<String, FixTarget> targets, Map<String, List<Problem>> byScope) {
        for (FixTarget t : targets.values()) {
            if (!t.closed) {
                t.close();
            }
            if (!t.fixed && !byScope.containsKey(t.scope) && !byScope.isEmpty()) {
                t.fixed = true;
                t.resolution = "no longer reported";
            }
        }
    }

    /** Tracks which targets are being tried in the next build (global targets run alone). */
    private static final class Busy {
        private boolean any;
        private boolean global;

        Busy(Map<String, FixTarget> targets) {
            any = targets.values().stream().anyMatch(t -> t.tentative >= 0 && !t.inconclusive);
            global =
                    targets.values().stream()
                            .anyMatch(t -> t.tentative >= 0 && global(t) && !t.inconclusive);
        }

        void tryStart(FixTarget t) {
            boolean g = global(t);
            if (global || (g && any)) {
                return;
            }
            t.tentative = 0;
            t.tried.add(0);
            any = true;
            global |= g;
        }
    }
}

/** Decides whether a problem also occurs in the Maven 3 baseline. */
final class Baselines {
    private static final double SIMILAR = 0.6;

    private Baselines() {}

    /**
     * Returns true if the baseline contains the same problem, or (for warnings) a warning of the
     * same plugin in the same module whose words overlap by at least 60 percent. The second case
     * covers warnings an upgraded plugin version merely rewords (e.g. maven-shade-plugin 3.2.4 vs
     * 3.5.0 "class files" / "files").
     *
     * @param p problem of a trial build
     * @param baseline problems of the baseline
     * @return whether the problem is pre-existing
     */
    static boolean isPreexisting(Problem p, List<Problem> baseline) {
        for (Problem b : baseline) {
            boolean failure =
                    p.kind() == ProblemKind.MOJO_FAILURE
                            || p.kind() == ProblemKind.TEST_FAILURE
                            || p.kind() == ProblemKind.BUILD_FAILURE;
            if (b.key().equals(p.key())
                    && (!failure || similarity(b.message(), p.message()) >= SIMILAR)) {
                return true;
            }
            if (p.kind() == ProblemKind.WARNING
                    && b.kind() == ProblemKind.WARNING
                    && b.module().equals(p.module())
                    && Objects.equals(b.pluginGa(), p.pluginGa())
                    && similarity(b.message(), p.message()) >= SIMILAR) {
                return true;
            }
        }
        return false;
    }

    /**
     * Jaccard similarity of the normalized word sets of two messages.
     *
     * @param a first message
     * @param b second message
     * @return value between 0 and 1
     */
    static double similarity(String a, String b) {
        Set<String> x = words(a);
        Set<String> y = words(b);
        if (x.isEmpty() || y.isEmpty()) {
            return 0;
        }
        Set<String> union = new HashSet<>(x);
        union.addAll(y);
        Set<String> inter = new HashSet<>(x);
        inter.retainAll(y);
        return (double) inter.size() / union.size();
    }

    private static Set<String> words(String s) {
        String n = LogText.normalize(s).replace("https://", "http://").toLowerCase(Locale.ROOT);
        return Arrays.stream(n.split("[^a-z0-9#:/._-]+"))
                .filter(w -> !w.isEmpty())
                .collect(Collectors.toSet());
    }
}

/** Names the likely cause of a problem from the applied changes. */
final class Causes {
    /**
     * Maven 4 messages about constructs that already existed and that no migration rule can change
     * without restructuring the project (marker text to explanation).
     */
    private static final Pattern PROJECT_FILE = Pattern.compile("<project>/([^,\\s]+\\.xml)");

    private static final Map<String, String> KNOWN_MAVEN4_WARNINGS =
            Map.of(
                    "BOM imports from within reactor should be avoided",
                    "Maven "
                            + Target.MAVEN_VERSION
                            + " itself: the project imports a BOM that is built in the same reactor"
                            + " (unchanged by the migration; Maven 3 accepted it silently). Fixing"
                            + " it requires moving the BOM to its own build, which is not a"
                            + " migration change (whatsnewinmaven4.html: 'Maven 4.0 will show a"
                            + " warning if a BOM comes from the same reactor')");

    private Causes() {}

    /**
     * Returns the likely cause: applied changes touching the same plugin, else changes to the
     * module's POM, else Maven 4 itself.
     *
     * @param p the problem
     * @param changes applied migration changes
     * @param unverified true when no Maven 3 baseline was available
     * @return description
     */
    static String likelyCause(Problem p, List<ChangeRecord> changes, boolean unverified) {
        String suffix = unverified ? " (attribution unverified: no Maven 3 baseline)" : "";
        for (Map.Entry<String, String> known : KNOWN_MAVEN4_WARNINGS.entrySet()) {
            if (p.message().contains(known.getKey())) {
                return known.getValue() + suffix;
            }
        }
        if (p.pluginGa() != null) {
            String artifact = p.pluginGa().substring(p.pluginGa().indexOf(':') + 1);
            Set<String> rules =
                    changes.stream()
                            .filter(c -> c.message().contains(artifact))
                            .map(ChangeRecord::ruleId)
                            .collect(Collectors.toCollection(TreeSet::new));
            if (!rules.isEmpty()) {
                return "applied change(s) " + rules + " touching " + p.pluginGa() + suffix;
            }
            return "Maven "
                    + Target.MAVEN_VERSION
                    + " running "
                    + p.pluginGa()
                    + " (no applied change touches this plugin)"
                    + suffix;
        }
        Matcher file = PROJECT_FILE.matcher(p.message());
        String pomPath = file.find() ? file.group(1) : null;
        Set<String> rules =
                changes.stream()
                        .filter(c ->
                                c.path().equals(pomPath) || c.path().startsWith(p.module() + "/"))
                        .map(ChangeRecord::ruleId)
                        .collect(Collectors.toCollection(TreeSet::new));
        if (!rules.isEmpty()) {
            return "Maven "
                    + Target.MAVEN_VERSION
                    + " reporting "
                    + (pomPath != null ? pomPath : p.module())
                    + ", which applied change(s) "
                    + rules
                    + " modified"
                    + suffix;
        }
        return "Maven "
                + Target.MAVEN_VERSION
                + " itself (the construct already existed; no applied change relates to it)"
                + suffix;
    }
}

// =====================================================================================================================
// SECTION: --verify (semantic comparison of the effective POMs before and after the migration)
// =====================================================================================================================

/**
 * One difference between the effective POMs.
 *
 * @param project project id
 * @param aspect dependency, plugin, configuration, repository or property
 * @param key the element compared
 * @param before value before (Maven 3), or null if absent
 * @param after value after (Maven 4), or null if absent
 * @param expected whether an applied rule or Maven 4 explains it
 * @param explanation the rule or reason that explains it, or why it is a warning
 */
record PomDifference(
        String project,
        String aspect,
        String key,
        String before,
        String after,
        boolean expected,
        String explanation) {}

/** Compares two effective models. */
final class EffectivePomComparison {
    private static final Set<String> MAVEN4_PROPERTIES =
            Set.of(
                    "project.build.sourceEncoding",
                    "project.reporting.outputEncoding",
                    "project.build.outputTimestamp");

    /**
     * Explanation for the central repository that only the Maven 3 effective POM lists: Maven 3's
     * super POM declares it, rc-7's super POMs (4.0.0 and 4.1.0) declare no repositories. Central
     * is still used; it is just no longer part of the effective model.
     */
    static final String CENTRAL_REMOVED =
            "Maven "
                    + Target.MAVEN_VERSION
                    + " super POM declares no repositories (Maven 3's declares central); "
                    + Sources.SUPER_POM;

    private EffectivePomComparison() {}

    /**
     * Returns true for the central repository of the Maven 3 super POM that is absent after the
     * migration (repository keys are {@code repositories:<id>} and {@code
     * pluginRepositories:<id>}).
     */
    private static boolean superPomCentral(String aspect, String key, String after) {
        return Objects.equals(aspect, "repository")
                && after == null
                && (Objects.equals(key, "repositories:central")
                        || Objects.equals(key, "pluginRepositories:central"));
    }

    /**
     * Compares dependencies (versions and scopes), plugins (versions and configuration),
     * repositories and properties.
     *
     * @param before Maven 3 effective model of the unmodified project
     * @param after Maven 4 effective model of the migrated project
     * @param changes applied changes (to classify differences)
     * @return all differences
     */
    static List<PomDifference> compare(
            EffectiveModel before, EffectiveModel after, List<ChangeRecord> changes) {
        List<PomDifference> result = new ArrayList<>();
        for (EffectiveProject b : before.projects()) {
            Optional<EffectiveProject> a = after.project(b.id());
            if (a.isEmpty()) {
                result.add(
                        new PomDifference(
                                b.id(),
                                "project",
                                b.id(),
                                "present",
                                null,
                                /* expected= */ false,
                                "project missing after migration"));
                continue;
            }
            diff(result, b.id(), "dependency", b.dependencies(), a.get().dependencies(), changes);
            diff(
                    result,
                    b.id(),
                    "managed dependency",
                    b.managedDependencies(),
                    a.get().managedDependencies(),
                    changes);
            diff(result, b.id(), "plugin", b.plugins(), a.get().plugins(), changes);
            diff(
                    result,
                    b.id(),
                    "plugin configuration",
                    b.pluginConfigurations(),
                    a.get().pluginConfigurations(),
                    changes);
            diff(result, b.id(), "repository", b.repositories(), a.get().repositories(), changes);
            diff(result, b.id(), "property", b.properties(), a.get().properties(), changes);
        }
        for (EffectiveProject a : after.projects()) {
            if (before.project(a.id()).isEmpty()) {
                result.add(
                        new PomDifference(
                                a.id(),
                                "project",
                                a.id(),
                                null,
                                "present",
                                /* expected= */ false,
                                "new project after migration"));
            }
        }
        return result;
    }

    private static void diff(
            List<PomDifference> out,
            String project,
            String aspect,
            Map<String, String> b,
            Map<String, String> a,
            List<ChangeRecord> changes) {
        Set<String> keys = new TreeSet<>(b.keySet());
        keys.addAll(a.keySet());
        for (String k : keys) {
            String vb = b.get(k);
            String va = a.get(k);
            if (Objects.equals(vb, va)) {
                continue;
            }
            String explanation =
                    superPomCentral(aspect, k, va) ? CENTRAL_REMOVED : explain(aspect, k, changes);
            out.add(
                    new PomDifference(
                            project,
                            aspect,
                            k,
                            vb,
                            va,
                            explanation != null,
                            explanation != null
                                    ? explanation
                                    : "not explained by an applied rule"));
        }
    }

    private static String explain(String aspect, String key, List<ChangeRecord> changes) {
        String artifact = key.contains(":") ? key.split(":")[1] : key;
        List<String> rules =
                changes.stream()
                        .filter(c -> c.message().contains(artifact) || c.message().contains(key))
                        .map(ChangeRecord::ruleId)
                        .distinct()
                        .toList();
        if (!rules.isEmpty()) {
            return "explained by " + rules;
        }
        if (Objects.equals(aspect, "property")
                && (MAVEN4_PROPERTIES.contains(key)
                        || key.startsWith("maven.compiler.")
                        || key.startsWith("lifecycle."))) {
            return "Maven " + Target.MAVEN_VERSION + " super POM / rule build-sources";
        }
        if (aspect.startsWith("plugin")
                && key.startsWith(Pom.DEFAULT_PLUGIN_GROUP + ":")
                && Knowledge.LIFECYCLE_DEFAULTS.containsKey(artifact)) {
            return "default lifecycle plugin version of Maven " + Target.MAVEN_VERSION;
        }
        return null;
    }
}

// =====================================================================================================================
// SECTION: Report (summary model, text and JSON output, unified diff)
// =====================================================================================================================

/**
 * An unresolved issue in the format of section 6.
 *
 * @param what what is broken
 * @param cause which applied change(s) caused it
 * @param attempts every fix attempt
 * @param consequence what this means for the build
 */
record UnresolvedIssue(String what, String cause, List<Attempt> attempts, String consequence) {}

/**
 * Everything the summary reports; the text and JSON outputs are two renderings of this record.
 *
 * @param targetMavenVersion target Maven version
 * @param projectDir project directory
 * @param dryRun whether nothing was written
 * @param minimumBuildJdk determined minimum build JDK
 * @param jdkReasons why
 * @param buildJdk JDK used for trial builds, or null
 * @param baseline description of the baseline build
 * @param goals goals and arguments of the trial builds
 * @param changes change log
 * @param unresolved unresolved issues
 * @param preexisting problems that also occur with Maven 3
 * @param fixedProblems problems the fix loop fixed
 * @param suggestions optional suggestions
 * @param logDir directory with all build logs
 * @param buildLogs build id to log file
 * @param verification --verify differences (empty if not requested)
 * @param verificationNote message about --verify (skipped, not requested, ...)
 * @param filesWritten files written or deleted
 */
record Summary(
        String targetMavenVersion,
        String projectDir,
        boolean dryRun,
        int minimumBuildJdk,
        List<String> jdkReasons,
        String buildJdk,
        String baseline,
        String goals,
        List<ChangeRecord> changes,
        List<UnresolvedIssue> unresolved,
        List<String> preexisting,
        List<String> fixedProblems,
        List<String> suggestions,
        String logDir,
        Map<String, String> buildLogs,
        List<PomDifference> verification,
        String verificationNote,
        List<String> filesWritten) {

    /** Returns the process exit code: 0 without unresolved issues, 1 otherwise. */
    int exitCode() {
        return unresolved.isEmpty() ? 0 : 1;
    }
}

/** Renders a summary as text. */
final class TextReport {
    private TextReport() {}

    /**
     * Renders the summary.
     *
     * @param s summary
     * @return text
     */
    static String render(Summary s) {
        List<String> out = new ArrayList<>();
        header(out, s);
        changes(out, s.changes());
        unresolved(out, s.unresolved());
        section(out, "Fixed problems", s.fixedProblems());
        section(
                out,
                "Pre-existing problems (also in the baseline build, not touched)",
                s.preexisting());
        section(out, "Optional suggestions", s.suggestions());
        verification(out, s);
        section(
                out,
                "Files " + (s.dryRun() ? "that would be written" : "written"),
                s.filesWritten());
        out.add("");
        out.add("Build logs: " + s.logDir());
        s.buildLogs().forEach((id, path) -> out.add("  " + id + ": " + path));
        out.add("Target Maven version: " + s.targetMavenVersion() + " | exit code " + s.exitCode());
        String nl = System.lineSeparator();
        return nl + String.join(nl, out) + nl;
    }

    private static void header(List<String> out, Summary s) {
        out.add("==== Maven 4 migration summary ====");
        out.add("Target Maven version : " + s.targetMavenVersion());
        out.add(
                "Project              : "
                        + s.projectDir()
                        + (s.dryRun() ? " (dry run: nothing written)" : ""));
        out.add("Minimum build JDK    : " + s.minimumBuildJdk());
        s.jdkReasons().forEach(r -> out.add("    - " + r));
        out.add("Trial-build JDK      : " + Objects.requireNonNullElse(s.buildJdk(), "none"));
        out.add("Baseline             : " + s.baseline());
        out.add("Trial builds ran     : " + s.goals());
    }

    private static void changes(List<String> out, List<ChangeRecord> changes) {
        out.add("");
        out.add("Changes (" + changes.size() + "):");
        for (ChangeRecord c : changes) {
            String judged = c.buildId() == null ? "" : " (judged by " + c.buildId() + ")";
            out.add("  [" + c.ruleId() + "] " + c.path() + ": " + c.message() + judged);
        }
    }

    private static void unresolved(List<String> out, List<UnresolvedIssue> issues) {
        out.add("");
        out.add("Unresolved issues (" + issues.size() + "):");
        for (UnresolvedIssue u : issues) {
            out.add("  - " + u.what());
            out.add("    cause: " + u.cause());
            u.attempts()
                    .forEach(a ->
                            out.add(
                                    "    attempt "
                                            + a.number()
                                            + ": "
                                            + a.description()
                                            + " -> "
                                            + a.reason()
                                            + " ("
                                            + a.buildId()
                                            + ")"));
            out.add("    consequence: " + u.consequence());
        }
    }

    private static void verification(List<String> out, Summary s) {
        if (s.verification().isEmpty() && s.verificationNote() == null) {
            return;
        }
        out.add("");
        out.add("Verification (--verify): " + Objects.requireNonNullElse(s.verificationNote(), ""));
        for (PomDifference d : s.verification()) {
            out.add(
                    "  "
                            + (d.expected() ? "expected" : "WARNING ")
                            + " "
                            + d.project()
                            + " "
                            + d.aspect()
                            + " "
                            + d.key()
                            + ": "
                            + d.before()
                            + " -> "
                            + d.after()
                            + " ("
                            + d.explanation()
                            + ")");
        }
    }

    private static void section(List<String> out, String title, List<String> items) {
        out.add("");
        out.add(title + " (" + items.size() + "):");
        items.forEach(i -> out.add("  - " + i));
    }
}

/** Renders a summary as JSON (stable field order, no external library). */
final class JsonReport {
    private JsonReport() {}

    /**
     * Renders the summary as a JSON object.
     *
     * @param s summary
     * @return JSON text
     */
    static String render(Summary s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("schemaVersion", 1);
        m.put("targetMavenVersion", s.targetMavenVersion());
        m.put("projectDir", s.projectDir());
        m.put("dryRun", s.dryRun());
        m.put("exitCode", s.exitCode());
        m.put("minimumBuildJdk", s.minimumBuildJdk());
        m.put("minimumBuildJdkReasons", s.jdkReasons());
        m.put("trialBuildJdk", s.buildJdk());
        m.put("baseline", s.baseline());
        m.put("trialBuilds", s.goals());
        m.put("changes", s.changes().stream().map(JsonReport::change).toList());
        m.put("unresolvedIssues", s.unresolved().stream().map(JsonReport::issue).toList());
        m.put("fixedProblems", s.fixedProblems());
        m.put("preexistingProblems", s.preexisting());
        m.put("suggestions", s.suggestions());
        m.put("verificationNote", s.verificationNote());
        m.put("verification", s.verification().stream().map(JsonReport::difference).toList());
        m.put("filesWritten", s.filesWritten());
        m.put("logDir", s.logDir());
        m.put("buildLogs", s.buildLogs());
        StringBuilder sb = new StringBuilder(4096);
        write(sb, m, "");
        return sb.append(System.lineSeparator()).toString();
    }

    private static Map<String, Object> change(ChangeRecord c) {
        return ordered(
                "rule",
                c.ruleId(),
                "kind",
                c.kind().name(),
                "file",
                c.path(),
                "change",
                c.message(),
                "rationale",
                c.rationale(),
                "source",
                c.source(),
                "judgedBy",
                c.buildId());
    }

    private static Map<String, Object> issue(UnresolvedIssue u) {
        List<Map<String, Object>> attempts =
                u.attempts().stream()
                        .map(a ->
                                ordered(
                                        "number",
                                        a.number(),
                                        "tried",
                                        a.description(),
                                        "result",
                                        a.reason(),
                                        "success",
                                        a.success(),
                                        "build",
                                        a.buildId()))
                        .toList();
        return ordered(
                "problem",
                u.what(),
                "cause",
                u.cause(),
                "consequence",
                u.consequence(),
                "attempts",
                attempts);
    }

    private static Map<String, Object> difference(PomDifference d) {
        return ordered(
                "project",
                d.project(),
                "aspect",
                d.aspect(),
                "key",
                d.key(),
                "before",
                d.before(),
                "after",
                d.after(),
                "expected",
                d.expected(),
                "explanation",
                d.explanation());
    }

    private static Map<String, Object> ordered(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    private static void write(StringBuilder sb, Object v, String indent) {
        if (v instanceof Map<?, ?> map) {
            writeMap(sb, map, indent);
        } else if (v instanceof Collection<?> c) {
            writeArray(sb, c, indent);
        } else if (v == null || v instanceof Number || v instanceof Boolean) {
            sb.append(v);
        } else {
            sb.append(quote(v.toString()));
        }
    }

    private static void writeMap(StringBuilder sb, Map<?, ?> map, String indent) {
        if (map.isEmpty()) {
            sb.append("{}");
            return;
        }
        String inner = indent + "  ";
        sb.append("{\n");
        Iterator<? extends Map.Entry<?, ?>> it = map.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<?, ?> e = it.next();
            sb.append(inner).append(quote(String.valueOf(e.getKey()))).append(": ");
            write(sb, e.getValue(), inner);
            sb.append(it.hasNext() ? ",\n" : "\n");
        }
        sb.append(indent).append('}');
    }

    private static void writeArray(StringBuilder sb, Collection<?> c, String indent) {
        if (c.isEmpty()) {
            sb.append("[]");
            return;
        }
        String inner = indent + "  ";
        sb.append("[\n");
        Iterator<?> it = c.iterator();
        while (it.hasNext()) {
            sb.append(inner);
            write(sb, it.next(), inner);
            sb.append(it.hasNext() ? ",\n" : "\n");
        }
        sb.append(indent).append(']');
    }

    /**
     * Quotes a JSON string.
     *
     * @param s text
     * @return quoted and escaped text
     */
    static String quote(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            sb.append(escape(s.charAt(i)));
        }
        return sb.append('"').toString();
    }

    private static String escape(char c) {
        return switch (c) {
            case '"' -> "\\\"";
            case '\\' -> "\\\\";
            case '\n' -> "\\n";
            case '\r' -> "\\r";
            case '\t' -> "\\t";
            default ->
                    c < 0x20 ? String.format(Locale.ROOT, "\\u%04x", (int) c) : String.valueOf(c);
        };
    }
}

/** Unified diff of two texts (Myers' algorithm on lines, three lines of context). */
final class UnifiedDiff {
    private static final int CONTEXT = 3;

    private UnifiedDiff() {}

    /**
     * One edit operation of the shortest edit script.
     *
     * @param kind 0 keep, -1 delete, +1 insert
     * @param a index of the line in the old text (next line for inserts)
     * @param b index of the line in the new text (next line for deletes)
     */
    private record Op(int kind, int a, int b) {}

    /**
     * Produces a unified diff.
     *
     * @param path file name for the header
     * @param before old text (null for a new file)
     * @param after new text (null for a deleted file)
     * @return diff text (empty if equal)
     */
    static String diff(String path, String before, String after) {
        List<String> a = before == null ? List.of() : TextFiles.lines(before);
        List<String> b = after == null ? List.of() : TextFiles.lines(after);
        String header =
                "--- "
                        + (before == null ? "/dev/null" : "a/" + path)
                        + "\n+++ "
                        + (after == null ? "/dev/null" : "b/" + path)
                        + "\n";
        if (a.equals(b)) {
            boolean bytesOnly = before != null && after != null && !before.equals(after);
            return bytesOnly ? header + "(line endings, encoding or BOM changed)\n" : "";
        }
        List<Op> ops = edits(a, b);
        StringBuilder sb = new StringBuilder(header);
        int i = 0;
        while (i < ops.size()) {
            if (ops.get(i).kind() == 0) {
                i++;
            } else {
                i = hunk(sb, ops, i, a, b);
            }
        }
        return sb.toString();
    }

    /** Writes the hunk around the change at {@code first}; returns the index after it. */
    private static int hunk(
            StringBuilder sb, List<Op> ops, int first, List<String> a, List<String> b) {
        int start = Math.max(0, first - CONTEXT);
        int lastChange = first;
        int k = first;
        while (k < ops.size() && (ops.get(k).kind() != 0 || k - lastChange <= 2 * CONTEXT)) {
            if (ops.get(k).kind() != 0) {
                lastChange = k;
            }
            k++;
        }
        int end = Math.min(ops.size(), lastChange + CONTEXT + 1);
        StringBuilder body = new StringBuilder();
        int aCount = 0;
        int bCount = 0;
        for (Op op : ops.subList(start, end)) {
            aCount += op.kind() <= 0 ? 1 : 0;
            bCount += op.kind() >= 0 ? 1 : 0;
            body.append(line(op, a, b)).append('\n');
        }
        Op s = ops.get(start);
        sb.append("@@ -")
                .append(s.a() + 1)
                .append(',')
                .append(aCount)
                .append(" +")
                .append(s.b() + 1)
                .append(',')
                .append(bCount)
                .append(" @@\n")
                .append(body);
        return end;
    }

    private static String line(Op op, List<String> a, List<String> b) {
        if (op.kind() == 0) {
            return " " + a.get(op.a());
        }
        return op.kind() < 0 ? "-" + a.get(op.a()) : "+" + b.get(op.b());
    }

    /** Returns the shortest edit script from {@code a} to {@code b}. */
    private static List<Op> edits(List<String> a, List<String> b) {
        List<int[]> trace = forward(a, b);
        return backtrack(trace, a.size(), b.size());
    }

    /** Myers' forward pass; returns the V array of every step. */
    private static List<int[]> forward(List<String> a, List<String> b) {
        int max = a.size() + b.size();
        int[] v = new int[2 * max + 2];
        List<int[]> trace = new ArrayList<>();
        for (int d = 0; d <= max; d++) {
            trace.add(v.clone());
            for (int k = -d; k <= d; k += 2) {
                int x = down(v, max, k, d) ? v[max + k + 1] : v[max + k - 1] + 1;
                int y = x - k;
                while (x < a.size() && y < b.size() && a.get(x).equals(b.get(y))) {
                    x++;
                    y++;
                }
                v[max + k] = x;
                if (x >= a.size() && y >= b.size()) {
                    return trace;
                }
            }
        }
        return trace;
    }

    private static boolean down(int[] v, int max, int k, int d) {
        return k == -d || (k != d && v[max + k - 1] < v[max + k + 1]);
    }

    /** Walks the trace backwards and returns the operations in forward order. */
    private static List<Op> backtrack(List<int[]> trace, int n, int m) {
        int max = n + m;
        List<Op> ops = new ArrayList<>();
        int x = n;
        int y = m;
        for (int d = trace.size() - 1; d >= 0; d--) {
            int[] v = trace.get(d);
            int k = x - y;
            int prevK = down(v, max, k, d) ? k + 1 : k - 1;
            int prevX = v[max + prevK];
            int prevY = prevX - prevK;
            while (x > prevX && y > prevY) {
                x--;
                y--;
                ops.add(new Op(0, x, y));
            }
            if (d > 0) {
                ops.add(x == prevX ? new Op(1, x, y - 1) : new Op(-1, x - 1, y));
            }
            x = prevX;
            y = prevY;
        }
        Collections.reverse(ops);
        return ops;
    }
}

// =====================================================================================================================
// SECTION: Orchestration (one run: load, baseline, apply, fix, write, verify, report)
// =====================================================================================================================

/**
 * One run of the script. Each step is one method; the I/O-heavy collaborators are created in {@link
 * Environment}.
 */
final class Migration {
    private final Options options;
    private final PrintStream progress;

    /**
     * Creates a run.
     *
     * @param options parsed options
     * @param progress stream for progress messages (stderr when JSON goes to stdout)
     */
    Migration(Options options, PrintStream progress) {
        this.options = options;
        this.progress = progress;
    }

    /**
     * Runs the migration and prints the summary.
     *
     * @param out stream for the summary (and diffs)
     * @return exit code
     */
    int run(PrintStream out) {
        progress.println("Maven 4 migration - target Maven version " + Target.MAVEN_VERSION);
        Environment env = Environment.create(options, progress);
        SummaryAssembler summary = new SummaryAssembler(options);
        Baseline baseline =
                options.noBuild()
                        ? Baseline.skipped("skipped (--no-build)")
                        : new BaselineBuilder(options, env, progress).build();
        baseline.build().ifPresent(b -> summary.log(b, "baseline"));
        summary.baseline(baseline.description());
        progress.println("Applying migration rules ...");
        MigrationResult migrated =
                MigrationEngine.run(
                        env.original(), RuleRegistry.migrationRules(), env.context(), null);
        summary.migrated(migrated);
        ProjectState finalState = migrated.state();
        DefaultRuleContext finalCtx = env.context();
        Optional<BuildResult> lastBuild = Optional.empty();
        if (options.noBuild()) {
            summary.unresolved(
                    new UnresolvedIssue(
                            "not verified by a trial build",
                            "--no-build was given",
                            List.of(),
                            "all changes were determined from file contents only"));
        } else {
            FixLoopResult r = fix(env, baseline, migrated);
            summary.fixLoop(r);
            finalState = r.state();
            finalCtx = r.context();
            lastBuild = r.lastBuild();
        }
        summary.javaRequirements(finalCtx, finalState, env.offlineClient());
        SortedSet<String> changed = finalState.changedPaths(env.original());
        write(out, env, finalState, changed);
        summary.files(changed);
        if (options.verify()) {
            summary.verification(
                    new Verification(options, env).run(baseline, finalState, lastBuild, summary));
        }
        Summary s = summary.build();
        out.print(options.json() ? JsonReport.render(s) : TextReport.render(s));
        return s.exitCode();
    }

    private FixLoopResult fix(Environment env, Baseline baseline, MigrationResult migrated) {
        progress.println(
                "Running the fix loop (trial builds with Maven " + Target.MAVEN_VERSION + ") ...");
        TrialSettings ts =
                new TrialSettings(
                        options.goals(),
                        options.buildArgs(),
                        env.jdks(),
                        baseline.problems().orElse(null),
                        baseline.problems().isPresent() ? baseline.build().orElse(null) : null,
                        baseline.build().map(BuildResult::bytecode).orElse(Map.of()));
        return new FixLoop(
                        env.runner(),
                        RuleRegistry.migrationRules(),
                        RuleRegistry.fixRules(),
                        ts,
                        progress)
                .run(migrated.state(), migrated.changes(), env.context());
    }

    private void write(
            PrintStream out, Environment env, ProjectState finalState, SortedSet<String> changed) {
        if (options.dryRun()) {
            out.println("==== Planned changes (dry run) ====");
            for (String path : changed) {
                out.print(
                        UnifiedDiff.diff(
                                path,
                                textOrNull(env.original(), path),
                                textOrNull(finalState, path)));
            }
            return;
        }
        try {
            FileWriterAtomic.write(options.projectDir(), finalState, changed);
        } catch (IOException e) {
            throw new MigrationAbort("writing failed: " + e.getMessage(), e);
        }
    }

    private static String textOrNull(ProjectState state, String path) {
        return state.files().containsKey(path) ? state.text(path).orElse("(binary file)") : null;
    }
}

/**
 * Everything a run needs from the environment, created once and read-only afterwards.
 *
 * @param original the project as loaded from disk
 * @param settings settings.xml facts
 * @param client repository client (online)
 * @param context rule context without trial-build facts
 * @param jdks installed JDKs
 * @param runner build runner
 */
record Environment(
        ProjectState original,
        MavenSettings settings,
        RepositoryClient client,
        DefaultRuleContext context,
        List<Jdk> jdks,
        BuildRunner runner) {

    /**
     * Checks preconditions, loads the project and prepares repositories, JDKs and the log
     * directory.
     *
     * @param options options
     * @param progress progress output
     * @return the environment
     * @throws MigrationAbort if the project cannot be migrated safely
     */
    static Environment create(Options options, PrintStream progress) {
        Path dir = options.projectDir();
        if (!Files.isRegularFile(dir.resolve("pom.xml"))) {
            throw new MigrationAbort("no pom.xml in " + dir);
        }
        checkGit(options);
        ProjectState original = load(dir);
        Path userHome = Paths.get(System.getProperty("user.home"));
        MavenSettings settings = MavenSettings.load(options.settings(), userHome);
        RepositoryClient client = new RepositoryClient(settings, /* offline= */ false);
        List<Repository> repositories = ProjectFacts.repositories(original, settings);
        DefaultRuleContext ctx =
                new DefaultRuleContext(
                        new DiskProjectView(dir),
                        client,
                        repositories,
                        client.wrapperScripts(repositories));
        createLogDir(options.logDir());
        BuildRunner runner = new BuildRunner(dir, options.logDir(), options.timeout(), progress);
        return new Environment(
                original,
                settings,
                client,
                ctx,
                JdkFinder.find(options.jdks(), System.getenv(), userHome),
                runner);
    }

    /**
     * Returns a client that only reads the local repository (for facts that must not trigger
     * downloads).
     */
    RepositoryClient offlineClient() {
        return new RepositoryClient(settings, /* offline= */ true);
    }

    private static void checkGit(Options options) {
        Optional<List<String>> dirty = GitStatus.uncommitted(options.projectDir());
        if (dirty.isPresent() && !dirty.get().isEmpty() && !options.force() && !options.dryRun()) {
            throw new MigrationAbort(
                    "the Git working tree has uncommitted changes ("
                            + dirty.get().size()
                            + " paths); commit them or pass --force");
        }
    }

    private static ProjectState load(Path dir) {
        try {
            return ProjectLoader.load(dir);
        } catch (IOException | IllegalStateException | XmlException e) {
            throw new MigrationAbort("cannot load the project safely: " + e.getMessage(), e);
        }
    }

    private static void createLogDir(Path logDir) {
        try {
            Files.createDirectories(logDir);
        } catch (IOException e) {
            throw new MigrationAbort(
                    "cannot create the log directory " + logDir + ": " + e.getMessage(), e);
        }
    }
}

/** Facts derived from the project files for the orchestration (pure functions). */
final class ProjectFacts {
    private ProjectFacts() {}

    /**
     * Returns the repositories the project resolves from: central, repositories and
     * pluginRepositories of all POMs and profiles (without expressions), and those of active
     * settings profiles.
     *
     * @param state project state
     * @param settings settings
     * @return repositories, central first
     */
    static List<Repository> repositories(ProjectState state, MavenSettings settings) {
        Map<String, Repository> repos = new LinkedHashMap<>();
        repos.put("central", new Repository("central", Target.CENTRAL));
        for (String path : state.pomPaths()) {
            Pom pom = Pom.of(state, path);
            for (XmlElement base : pom.modelBases()) {
                for (String section : List.of("pluginRepositories", "repositories")) {
                    base.child(section)
                            .ifPresent(
                                    rs -> rs.children().forEach(r -> addRepository(repos, pom, r)));
                }
            }
        }
        settings.repositories().forEach(r -> repos.putIfAbsent(r.id(), r));
        return List.copyOf(repos.values());
    }

    private static void addRepository(Map<String, Repository> repos, Pom pom, XmlElement r) {
        String id = pom.doc().childText(r, "id");
        String url = pom.doc().childText(r, "url");
        if (id != null && url != null && !url.contains("${")) {
            repos.putIfAbsent(id, new Repository(id, url));
        }
    }

    /**
     * Returns true if the unmodified project can only be built with Maven 4: every reactor POM uses
     * model 4.1.0 and the wrapper already points to the target version (typically a project this
     * script migrated before).
     *
     * @param original unmodified state
     * @return whether the project is already Maven-4-only
     */
    static boolean alreadyMaven4Only(ProjectState original) {
        boolean allModel41 =
                original.pomPaths().stream().allMatch(p -> Pom.of(original, p).isModel41());
        boolean wrapper =
                original.text(WrapperRule.PROPERTIES)
                        .map(t -> t.contains("apache-maven-" + Target.MAVEN_VERSION + "-bin.zip"))
                        .orElse(false);
        return allModel41 && wrapper && original.exists("mvnw") && original.exists("mvnw.cmd");
    }

    /**
     * Returns the JDK for the Maven 3 baseline. It approximates the project's original environment:
     * the lowest JDK at or above max(8, the compile level the POMs declare), else the newest
     * available.
     *
     * @param original unmodified state
     * @param jdks installed JDKs
     * @return the JDK, if any is installed
     */
    static Optional<Jdk> baselineJdk(ProjectState original, List<Jdk> jdks) {
        int level = 8;
        for (String path : original.pomPaths()) {
            Map<String, String> props = Pom.of(original, path).properties();
            for (String prop :
                    List.of(
                            "maven.compiler.release",
                            "maven.compiler.target",
                            "maven.compiler.source")) {
                String v = props.get(prop);
                if (v != null && !v.contains("${")) {
                    level = Math.max(level, Knowledge.javaFeature(v));
                }
            }
        }
        int wanted = level;
        return jdks.stream()
                .filter(j -> j.feature() >= wanted)
                .min(Comparator.comparingInt(Jdk::feature))
                .or(() -> jdks.stream().max(Comparator.comparingInt(Jdk::feature)));
    }

    /**
     * Returns true if some POM declares an enforcer requireJavaVersion rule.
     *
     * @param state project state
     * @return whether the minimum build JDK can be written to the project
     */
    static boolean enforcerDeclaresJava(ProjectState state) {
        return state.pomPaths().stream()
                .anyMatch(p -> state.text(p).orElse("").contains("<requireJavaVersion>"));
    }
}

/**
 * Baseline result.
 *
 * @param build the baseline build, if it ran
 * @param problems problems of the baseline, if it ran
 * @param description text for the summary
 */
record Baseline(Optional<BuildResult> build, Optional<List<Problem>> problems, String description) {

    /**
     * Creates a baseline that did not run.
     *
     * @param why reason, shown in the summary
     * @return the baseline
     */
    static Baseline skipped(String why) {
        return new Baseline(Optional.empty(), Optional.empty(), why);
    }
}

/** Builds the unmodified project once (section 6, "Baseline"). */
final class BaselineBuilder {
    private final Options options;
    private final Environment env;
    private final PrintStream progress;

    /**
     * Creates the builder.
     *
     * @param options options (Maven 3 command, goals)
     * @param env environment
     * @param progress progress output
     */
    BaselineBuilder(Options options, Environment env, PrintStream progress) {
        this.options = options;
        this.env = env;
        this.progress = progress;
    }

    /**
     * Runs the baseline: Maven 3 for a Maven 3 project; the project's own Maven 4 wrapper for a
     * project that is already Maven-4-only (Maven 3 cannot read model 4.1.0).
     *
     * @return the baseline
     */
    Baseline build() {
        if (ProjectFacts.alreadyMaven4Only(env.original())) {
            progress.println(
                    "The project already uses model 4.1.0 and Maven "
                            + Target.MAVEN_VERSION
                            + "; baseline build with its own wrapper ...");
            Optional<Jdk> jdk =
                    JdkFinder.choose(env.jdks(), env.context().minimumBuildJdk(env.original()));
            return run(
                    new MavenCommand.Wrapper(),
                    jdk,
                    "Maven "
                            + Target.MAVEN_VERSION
                            + " via the project's wrapper (project is already Maven-4-only)");
        }
        Optional<String> mvn = Executables.resolve(options.maven3());
        if (mvn.isEmpty()) {
            progress.println(
                    "No Maven 3 found ("
                            + options.maven3()
                            + "); every problem is treated as possibly caused by the migration"
                            + " (attribution unverified)");
            return Baseline.skipped(
                    "no Maven 3 available ("
                            + options.maven3()
                            + "): problem attribution is unverified");
        }
        progress.println("Baseline build with Maven 3 ...");
        return run(
                new MavenCommand.Installed(mvn.get()),
                ProjectFacts.baselineJdk(env.original(), env.jdks()),
                mvn.get());
    }

    private Baseline run(MavenCommand command, Optional<Jdk> jdk, String label) {
        BuildResult b =
                env.runner()
                        .run(
                                new BuildRequest(
                                        "baseline",
                                        env.original(),
                                        command,
                                        options.goals(),
                                        options.buildArgs(),
                                        jdk.orElse(null),
                                        /* offline= */ false,
                                        options.verify()));
        if (!b.mavenRan()) {
            return new Baseline(
                    Optional.of(b),
                    Optional.empty(),
                    label
                            + " could not run ("
                            + Objects.requireNonNullElse(b.startError(), "see log")
                            + "): problem attribution is unverified");
        }
        EffectiveModel model = ProblemTriage.parseModel(b).orElse(null);
        List<Problem> problems =
                LogParser.parse(b, model == null ? Map.of() : LogParser.prefixes(model));
        String outcome =
                b.exitCode() == 0 ? " (succeeded)" : " (failed, exit " + b.exitCode() + ")";
        return new Baseline(
                Optional.of(b),
                Optional.of(problems),
                label + outcome + jdk.map(j -> " on JDK " + j.feature()).orElse(""));
    }
}

/** Collects the parts of the summary while the run progresses. */
final class SummaryAssembler {
    private final Options options;
    private final List<ChangeRecord> changes = new ArrayList<>();
    private final List<UnresolvedIssue> unresolved = new ArrayList<>();
    private final List<String> preexisting = new ArrayList<>();
    private final List<String> fixed = new ArrayList<>();
    private final List<String> suggestions = new ArrayList<>();
    private final Map<String, String> logs = new LinkedHashMap<>();
    private final List<String> jdkReasons = new ArrayList<>();
    private final List<String> files = new ArrayList<>();
    private String baselineText = "";
    private String buildJdk;
    private int minimumJdk = Target.MAVEN_MIN_JAVA;
    private VerifyOutcome verification = new VerifyOutcome(List.of(), null);

    /**
     * Creates the assembler.
     *
     * @param options options (dry run, goals)
     */
    SummaryAssembler(Options options) {
        this.options = options;
    }

    /** Returns the change log collected so far. */
    List<ChangeRecord> changes() {
        return List.copyOf(changes);
    }

    /**
     * Records the log file of a build.
     *
     * @param b the build
     * @param what short description
     */
    void log(BuildResult b, String what) {
        logs.put(b.id() + " (" + what + ")", b.log().toString());
    }

    /**
     * Records the baseline description.
     *
     * @param description text
     */
    void baseline(String description) {
        baselineText = description;
    }

    /**
     * Records the results of the migration rules.
     *
     * @param migrated migration result
     */
    void migrated(MigrationResult migrated) {
        changes.addAll(migrated.changes());
        migrated.issues()
                .forEach(n ->
                        unresolved.add(
                                new UnresolvedIssue(
                                        n.finding().path() + ": " + n.finding().message(),
                                        "rule " + n.rule().id(),
                                        List.of(),
                                        "detected from file contents; the script cannot change this"
                                                + " automatically")));
        migrated.suggestions()
                .forEach(n -> suggestions.add(n.finding().path() + ": " + n.finding().message()));
    }

    /**
     * Records an unresolved issue.
     *
     * @param issue the issue
     */
    void unresolved(UnresolvedIssue issue) {
        unresolved.add(issue);
    }

    /**
     * Records the results of the fix loop.
     *
     * @param r fix-loop result
     */
    void fixLoop(FixLoopResult r) {
        changes.addAll(r.changes());
        r.builds().forEach(b -> log(b, b.request().label() + ", Maven " + Target.MAVEN_VERSION));
        buildJdk =
                r.buildJdk()
                        .map(j -> j.feature() + " (" + j.home() + ", from " + j.origin() + ")")
                        .orElse(null);
        r.preexisting().forEach(p -> preexisting.add(p.describe()));
        for (ProblemOutcome o : r.outcomes()) {
            if (o.fixed()) {
                fixed.add(
                        describe(o)
                                + " - "
                                + o.resolution()
                                + " (first seen in "
                                + o.firstBuild()
                                + ")");
            } else {
                unresolved.add(
                        new UnresolvedIssue(
                                describe(o), o.cause(), o.attempts(), consequence(o.problem())));
            }
        }
        r.lastBuild()
                .filter(b -> !b.mavenRan())
                .ifPresent(b ->
                        unresolved.add(
                                new UnresolvedIssue(
                                        "not verified by a trial build",
                                        "Maven "
                                                + Target.MAVEN_VERSION
                                                + " could not be started: "
                                                + Objects.requireNonNullElse(
                                                        b.startError(), "see " + b.log()),
                                        List.of(),
                                        "changes were determined from file contents only (network"
                                            + " access or a pre-populated ~/.m2 is needed for the"
                                            + " wrapper)")));
        int needed = r.context().minimumBuildJdk(r.state());
        if (r.buildJdk().map(j -> j.feature() < needed).orElse(true)) {
            unresolved.add(
                    new UnresolvedIssue(
                            "no JDK " + needed + " or newer was found for trial builds",
                            "minimum build JDK " + needed,
                            List.of(),
                            "problems reported by the trial builds may be caused by the missing JDK"
                                    + " "
                                    + needed
                                    + " (pass one with --jdk)"));
        }
    }

    /**
     * Records the minimum build JDK and why (section 3).
     *
     * @param ctx final rule context
     * @param state final state
     * @param offline client reading only the local repository
     */
    void javaRequirements(DefaultRuleContext ctx, ProjectState state, RepositoryClient offline) {
        minimumJdk = ctx.minimumBuildJdk(state);
        jdkReasons.addAll(
                JavaRequirements.reasons(ctx.pluginVersions(state), offline::pluginRequiredJava));
        if (!ProjectFacts.enforcerDeclaresJava(state)) {
            jdkReasons.add(
                    "not written to the project: it declares no requireJavaVersion rule (build with"
                            + " JDK "
                            + minimumJdk
                            + " or newer)");
        }
    }

    /**
     * Records the files written (or that would be written).
     *
     * @param changed changed paths
     */
    void files(Collection<String> changed) {
        files.addAll(changed);
    }

    /**
     * Records the --verify outcome.
     *
     * @param outcome outcome
     */
    void verification(VerifyOutcome outcome) {
        verification = outcome;
    }

    /** Returns the summary. */
    Summary build() {
        String goals =
                options.noBuild()
                        ? "none"
                        : String.join(" ", options.goals())
                                + (options.buildArgs().isEmpty()
                                        ? ""
                                        : " " + String.join(" ", options.buildArgs()));
        return new Summary(
                Target.MAVEN_VERSION,
                options.projectDir().toString(),
                options.dryRun(),
                minimumJdk,
                List.copyOf(jdkReasons),
                buildJdk,
                baselineText,
                goals,
                List.copyOf(changes),
                List.copyOf(unresolved),
                List.copyOf(preexisting),
                List.copyOf(fixed),
                List.copyOf(suggestions),
                options.logDir().toString(),
                Map.copyOf(logs),
                verification.differences(),
                verification.note(),
                List.copyOf(files));
    }

    /**
     * Describes a fix target: its first problem with up to three detail lines, plus related
     * problems.
     */
    private static String describe(ProblemOutcome o) {
        Problem p = o.problem();
        String details =
                p.details().isEmpty()
                        ? ""
                        : " | " + String.join(" | ", p.details().stream().limit(3).toList());
        int related = o.problems().size() - 1;
        String others =
                related > 0
                        ? " (+"
                                + related
                                + " related problem(s): "
                                + o.problems().stream()
                                        .skip(1)
                                        .limit(3)
                                        .map(Problem::message)
                                        .collect(Collectors.joining("; "))
                                + ")"
                        : "";
        return p.describe() + details + others;
    }

    private static String consequence(Problem p) {
        return switch (p.kind()) {
            case WARNING -> "the build succeeds but prints this warning";
            case ERROR_LINE ->
                    "an error is logged; the build may still succeed, but the affected feature does"
                            + " not work";
            case BYTECODE_CHANGE ->
                    "the built artifact targets a different Java version than before";
            case TIMEOUT -> "the build could not be judged within the timeout";
            default -> "the build will fail";
        };
    }
}

/**
 * Outcome of --verify.
 *
 * @param differences the differences
 * @param note explanation or skip message
 */
record VerifyOutcome(List<PomDifference> differences, String note) {}

/** Runs --verify: effective POM before (Maven 3) and after (Maven 4), compared semantically. */
final class Verification {
    private final Options options;
    private final Environment env;

    /**
     * Creates the verification.
     *
     * @param options options (Maven commands)
     * @param env environment
     */
    Verification(Options options, Environment env) {
        this.options = options;
        this.env = env;
    }

    /**
     * Produces both effective POMs (reusing the baseline and the final trial build when possible)
     * and compares them.
     *
     * @param baseline baseline
     * @param finalState migrated state
     * @param lastBuild final trial build
     * @param summary receives the log paths of extra builds and provides the change log
     * @return the outcome (skipped with a message if a Maven command is missing)
     */
    VerifyOutcome run(
            Baseline baseline,
            ProjectState finalState,
            Optional<BuildResult> lastBuild,
            SummaryAssembler summary) {
        Optional<String> before = baseline.build().flatMap(BuildResult::effectivePom);
        if (before.isEmpty()) {
            Optional<String> mvn = Executables.resolve(options.maven3());
            if (mvn.isEmpty()) {
                return new VerifyOutcome(
                        List.of(), "skipped: Maven 3 command '" + options.maven3() + "' not found");
            }
            before =
                    effectivePom(
                            env.original(),
                            new MavenCommand.Installed(mvn.get()),
                            ProjectFacts.baselineJdk(env.original(), env.jdks()),
                            "verify-maven3",
                            summary);
        }
        Optional<String> after =
                options.maven4() == null
                        ? lastBuild
                                .filter(b ->
                                        b.request()
                                                .state()
                                                .fingerprint()
                                                .equals(finalState.fingerprint()))
                                .flatMap(BuildResult::effectivePom)
                        : Optional.empty();
        if (after.isEmpty()) {
            Optional<MavenCommand> cmd = maven4Command();
            if (cmd.isEmpty()) {
                return new VerifyOutcome(
                        List.of(), "skipped: Maven 4 command '" + options.maven4() + "' not found");
            }
            after =
                    effectivePom(
                            finalState,
                            cmd.get(),
                            JdkFinder.choose(env.jdks(), Target.MAVEN_MIN_JAVA),
                            "verify-maven4",
                            summary);
        }
        return compare(before, after, summary.changes());
    }

    private Optional<MavenCommand> maven4Command() {
        if (options.maven4() == null) {
            return Optional.of(new MavenCommand.Wrapper());
        }
        return Executables.resolve(options.maven4()).map(MavenCommand.Installed::new);
    }

    private Optional<String> effectivePom(
            ProjectState state,
            MavenCommand cmd,
            Optional<Jdk> jdk,
            String label,
            SummaryAssembler summary) {
        BuildResult b =
                env.runner()
                        .run(
                                new BuildRequest(
                                        label,
                                        state,
                                        cmd,
                                        List.of("validate"),
                                        options.buildArgs(),
                                        jdk.orElse(null),
                                        /* offline= */ false,
                                        /* effectivePom= */ true));
        summary.log(b, label);
        return b.effectivePom();
    }

    private static VerifyOutcome compare(
            Optional<String> before, Optional<String> after, List<ChangeRecord> changes) {
        if (before.isEmpty() || after.isEmpty()) {
            return new VerifyOutcome(
                    List.of(),
                    "skipped: the effective POM could not be produced "
                            + (before.isEmpty() ? "with Maven 3" : "with Maven 4")
                            + " (see build logs)");
        }
        try {
            List<PomDifference> d =
                    EffectivePomComparison.compare(
                            EffectiveModel.parse(before.get()),
                            EffectiveModel.parse(after.get()),
                            changes);
            long warnings = d.stream().filter(x -> !x.expected()).count();
            return new VerifyOutcome(
                    d,
                    d.size() + " difference(s), " + warnings + " not explained by an applied rule");
        } catch (XmlException e) {
            return new VerifyOutcome(
                    List.of(), "skipped: an effective POM could not be parsed: " + e.getMessage());
        }
    }
}
