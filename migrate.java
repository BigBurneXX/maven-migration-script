/*
 * migrate.java - migrates a Maven 3 project to Maven 4 (target: see Target.MAVEN_VERSION).
 *
 * RUN
 *   java migrate.java [options] <project-dir>        (JDK 17 or newer, nothing else needed)
 *   java migrate.java --help
 *
 * OVERVIEW (read this first)
 *   The program is one source file so that it runs with the JDK source launcher and needs no
 *   build step and no third-party library. It is organised in sections, top to bottom:
 *
 *     1. Target          the single place that names the Maven version this script targets
 *     2. Entry point     main(), command-line parsing, the overall flow
 *     3. Rule registry   RULES: the ordered list of every migration rule  <-- add new rules here
 *     4. Rules           one self-contained class per rule (id, description, rationale,
 *                        source, detect, apply). Rules are pure functions of a ProjectState.
 *                        4a helpers, 4b POM model, 4c plugins/Java, 4d .mvn/wrapper/CI,
 *                        4e super-POM changes, 4f plugin catalog (data used by 4c/4e)
 *     5. Engine          runs the rules to a fixpoint, enforces the write scope, collects the log
 *     6. Domain          ProjectState, POM views, the reactor index, Java requirement analysis
 *     7. XML             a lossless XML reader plus text-span editing helpers (formatting and
 *                        comments outside an edited element stay byte-identical)
 *     8. Support         version comparison, text formats, unified diff, JSON writer
 *     9. I/O edge        project loading, transactional writing, git check, --verify
 *    10. Reporting       text and JSON output
 *    11. Embedded        Maven Wrapper launch scripts (verbatim, checksum-verified)
 *
 *   Data flow: load files (I/O) -> ProjectState (immutable) -> Engine applies RULES repeatedly
 *   until no rule changes anything -> list of Changes + Findings -> dry-run diff or atomic write
 *   -> optional --verify (runs Maven 3 before and Maven 4 after, compares effective POMs).
 *
 * ADDING A RULE
 *   Write a class implementing Rule in section 4 and add one line to RULES in section 3.
 *   The engine needs no change. See docs/ARCHITECTURE.md for a worked example.
 *
 * Every rule cites its sources in its RuleInfo; SOURCES.md lists them with access dates.
 */

import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.math.BigInteger;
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
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import javax.lang.model.SourceVersion;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;

/** Entry point and namespace for the whole migration tool; see the file header for the layout. */
final class Migrate {

    private Migrate() {}

    // =============================================================================================
    // 1. TARGET - the one place that names the Maven release this script migrates to.
    // =============================================================================================

    /**
     * Facts about the target Maven release. Supporting a newer Maven release means updating these
     * constants (and re-checking the rules against its release notes), i.e. rebuilding the script.
     */
    static final class Target {
        /**
         * The Maven release this script targets. Maven 4 has no GA release yet (history page,
         * accessed 2026-11-13: "Maven 4.0+ (not yet GA)"); 4.0.0-rc-7 (2026-09-24) is the newest.
         */
        static final String MAVEN_VERSION = "4.0.0-rc-7";

        /** SHA-256 of apache-maven-4.0.0-rc-7-bin.zip (cross-checked against Central's SHA-512). */
        static final String MAVEN_DISTRIBUTION_SHA256 =
                "6ef648cbd5d06c4669fb43256b2fd03954019d97ab4f42fdfaa0a2d46ede9f2e";

        /** Java version required to run the target Maven (history page: "Java 17"). */
        static final int MAVEN_MIN_JAVA = 17;

        /** Maven Wrapper release whose only-script mvnw/mvnw.cmd are embedded in WrapperScripts. */
        static final String WRAPPER_VERSION = "3.3.4";

        /** POM namespace and schema of model version 4.1.0. */
        static final String POM_NAMESPACE_410 = "http://maven.apache.org/POM/4.1.0";

        static final String POM_SCHEMA_LOCATION_410 =
                "http://maven.apache.org/POM/4.1.0 https://maven.apache.org/xsd/maven-4.1.0.xsd";

        static final String POM_NAMESPACE_400 = "http://maven.apache.org/POM/4.0.0";

        static final String MODEL_VERSION_410 = "4.1.0";

        /** Version of this script (independent of the target Maven version). */
        static final String SCRIPT_VERSION = "1.0.0";

        private Target() {}
    }

    // =============================================================================================
    // 2. ENTRY POINT
    // =============================================================================================

    /** Exit codes of the program. */
    static final class ExitCode {
        static final int OK = 0;
        static final int FAILURE = 1;
        static final int USAGE = 2;
        static final int REFUSED = 3;

        private ExitCode() {}
    }

    /**
     * Program entry point. Parses arguments, runs the migration and exits with an {@link ExitCode}.
     *
     * @param args command-line arguments, see {@link Cli#usage()}
     */
    public static void main(String[] args) {
        int code = Application.run(args, System.out, System.err);
        System.exit(code);
    }

    /** Output format of the change log. */
    enum OutputFormat {
        TEXT,
        JSON
    }

    /**
     * Parsed command-line options.
     *
     * @param projectDir the project to migrate (absolute, normalised)
     * @param dryRun print a unified diff and write nothing
     * @param force run even when the Git working tree has uncommitted changes
     * @param verify run Maven before and after the migration and compare effective POMs
     * @param format text or JSON output
     * @param maven3Command command used for the "before" run, or empty for the default
     * @param maven4Command command used for the "after" run, or empty for the default (wrapper)
     * @param addWrapper whether a missing Maven Wrapper is added
     * @param localRepository directory used read-only to look up external parent POMs, or empty
     *     when the lookup is disabled
     */
    record Options(
            Path projectDir,
            boolean dryRun,
            boolean force,
            boolean verify,
            OutputFormat format,
            Optional<String> maven3Command,
            Optional<String> maven4Command,
            boolean addWrapper,
            Optional<Path> localRepository) {}

    /** Thrown for invalid command-line arguments; the message is shown with the usage text. */
    static final class UsageException extends Exception {
        private static final long serialVersionUID = 1L;

        UsageException(String message) {
            super(message);
        }
    }

    /** Command-line parsing. Pure apart from reading the user's home directory default. */
    static final class Cli {
        private Cli() {}

        /** Returns the usage text shown by --help and on usage errors. */
        static String usage() {
            return String.join(
                    "\n",
                    "Usage: java migrate.java [options] <project-dir>",
                    "",
                    "Migrates the Maven project in <project-dir> to Maven "
                            + Target.MAVEN_VERSION
                            + ".",
                    "",
                    "Options:",
                    "  --dry-run              show a unified diff of all planned changes, write"
                            + " nothing",
                    "  --force                run even if the Git working tree has uncommitted"
                            + " changes",
                    "  --format text|json     output format of the change log (default: text)",
                    "  --verify               run Maven before (Maven 3) and after (Maven 4) the"
                            + " migration",
                    "                         and compare the effective POMs (needs Maven"
                            + " installations)",
                    "  --maven3-cmd <cmd>     Maven 3 command for --verify (default: mvn on the"
                            + " PATH)",
                    "  --maven4-cmd <cmd>     Maven 4 command for --verify (default: the project's"
                            + " wrapper)",
                    "  --no-wrapper           do not add a Maven Wrapper when the project has none",
                    "  --local-repo <dir>     local repository used read-only to read external"
                            + " parent POMs",
                    "                         (default: ~/.m2/repository; 'none' disables the"
                            + " lookup)",
                    "  -h, --help             show this help",
                    "");
        }

        /**
         * Parses the arguments.
         *
         * @param args raw arguments
         * @param userHome the user's home directory, used for the default local repository
         * @return the options, or empty when help was requested
         * @throws UsageException for unknown options, missing values or a missing project directory
         */
        static Optional<Options> parse(List<String> args, Path userHome) throws UsageException {
            OptionsBuilder builder = new OptionsBuilder(userHome);
            Deque<String> remaining = new ArrayDeque<>(args);
            while (!remaining.isEmpty()) {
                String arg = remaining.removeFirst();
                if ("-h".equals(arg) || "--help".equals(arg)) {
                    return Optional.empty();
                }
                if (!builder.flag(arg) && !builder.valueOption(arg, remaining)) {
                    builder.positional(arg);
                }
            }
            return Optional.of(builder.build());
        }

        /** Collects option values while the arguments are read. */
        private static final class OptionsBuilder {
            private boolean dryRun;
            private boolean force;
            private boolean verify;
            private boolean addWrapper = true;
            private OutputFormat format = OutputFormat.TEXT;
            private Optional<String> maven3 = Optional.empty();
            private Optional<String> maven4 = Optional.empty();
            private Optional<Path> localRepo;
            private Optional<Path> project = Optional.empty();

            OptionsBuilder(Path userHome) {
                localRepo = Optional.of(userHome.resolve(".m2").resolve("repository"));
            }

            /** Applies a flag without value; returns false if {@code arg} is not one. */
            boolean flag(String arg) {
                switch (arg) {
                    case "--dry-run" -> dryRun = true;
                    case "--force" -> force = true;
                    case "--verify" -> verify = true;
                    case "--no-wrapper" -> addWrapper = false;
                    default -> {
                        return false;
                    }
                }
                return true;
            }

            /** Applies an option that takes a value; returns false if {@code arg} is not one. */
            boolean valueOption(String arg, Deque<String> remaining) throws UsageException {
                switch (arg) {
                    case "--format" -> format = parseFormat(valueOf(remaining, arg));
                    case "--maven3-cmd" -> maven3 = Optional.of(valueOf(remaining, arg));
                    case "--maven4-cmd" -> maven4 = Optional.of(valueOf(remaining, arg));
                    case "--local-repo" -> localRepo = parseLocalRepo(valueOf(remaining, arg));
                    default -> {
                        return false;
                    }
                }
                return true;
            }

            /** Accepts the project directory (exactly one, not starting with '-'). */
            void positional(String arg) throws UsageException {
                if (arg.startsWith("-")) {
                    throw new UsageException("Unknown option: " + arg);
                }
                if (project.isPresent()) {
                    throw new UsageException("Only one project directory may be given");
                }
                project = Optional.of(Path.of(arg).toAbsolutePath().normalize());
            }

            Options build() throws UsageException {
                if (project.isEmpty()) {
                    throw new UsageException("Missing <project-dir>");
                }
                if (dryRun && verify) {
                    throw new UsageException(
                            "--verify needs to write the migration; it cannot be combined with"
                                    + " --dry-run");
                }
                return new Options(
                        project.get(),
                        dryRun,
                        force,
                        verify,
                        format,
                        maven3,
                        maven4,
                        addWrapper,
                        localRepo);
            }
        }

        /** Takes the value that follows an option from the remaining arguments. */
        private static String valueOf(Deque<String> remaining, String option)
                throws UsageException {
            if (remaining.isEmpty()) {
                throw new UsageException("Option " + option + " needs a value");
            }
            return remaining.removeFirst();
        }

        private static OutputFormat parseFormat(String value) throws UsageException {
            return switch (value) {
                case "text" -> OutputFormat.TEXT;
                case "json" -> OutputFormat.JSON;
                default ->
                        throw new UsageException(
                                "--format must be 'text' or 'json', not '" + value + "'");
            };
        }

        private static Optional<Path> parseLocalRepo(String value) {
            if ("none".equals(value)) {
                return Optional.empty();
            }
            return Optional.of(Path.of(value).toAbsolutePath().normalize());
        }
    }

    /** Thrown when the migration cannot proceed; the message is shown to the user. */
    static final class MigrationException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        MigrationException(String message) {
            super(message);
        }

        MigrationException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** The overall flow: parse, check, load, plan, report, write, verify. */
    static final class Application {
        private Application() {}

        /**
         * Runs the program and returns its exit code. Never throws for expected failures.
         *
         * @param args command-line arguments
         * @param out standard output (change log, diff, JSON)
         * @param err standard error (errors and usage)
         * @return the exit code
         */
        static int run(String[] args, PrintStream out, PrintStream err) {
            Options options;
            try {
                Optional<Options> parsed =
                        Cli.parse(List.of(args), Path.of(System.getProperty("user.home")));
                if (parsed.isEmpty()) {
                    out.print(Cli.usage());
                    return ExitCode.OK;
                }
                options = parsed.get();
            } catch (UsageException e) {
                err.println("error: " + e.getMessage());
                err.print(Cli.usage());
                return ExitCode.USAGE;
            }
            try {
                return migrate(options, out, err);
            } catch (MigrationException | XmlParseException e) {
                err.println("error: " + e.getMessage());
                return ExitCode.FAILURE;
            }
        }

        private static int migrate(Options options, PrintStream out, PrintStream err) {
            Path root = options.projectDir();
            if (!Files.isRegularFile(root.resolve("pom.xml"))) {
                throw new MigrationException("No pom.xml found in " + root);
            }
            Console console = new Console(options.format(), out, err);
            console.banner(options);
            Optional<String> gitProblem = GitCheck.uncommittedChanges(root);
            if (gitProblem.isPresent() && !options.force()) {
                err.println(
                        "error: " + gitProblem.get() + " Commit or stash them, or pass --force.");
                return ExitCode.REFUSED;
            }
            gitProblem.ifPresent(problem -> console.note("--force given; ignoring: " + problem));

            ProjectState initial =
                    ProjectLoader.load(root, options.localRepository(), options.addWrapper());
            Optional<Verifier.Snapshot> before = Optional.empty();
            if (options.verify()) {
                before = Verifier.before(root, options, console);
            }
            MigrationResult result = Engine.run(initial, Registry.RULES);
            Report report = Report.of(options, result);
            if (options.dryRun()) {
                console.printReport(report, Optional.of(UnifiedDiff.forResult(initial, result)));
                return ExitCode.OK;
            }
            ProjectWriter.write(root, initial, result.finalState());
            Optional<Verifier.Outcome> verification = Optional.empty();
            if (options.verify()) {
                verification = Optional.of(Verifier.after(root, options, before, result, console));
            }
            console.printReport(report.withVerification(verification), Optional.empty());
            return ExitCode.OK;
        }
    }

    // =============================================================================================
    // 3. RULE REGISTRY - the single list of rules. To add a rule: implement Rule (section 4) and
    //    add it here. The order matters only for readability of the log: the engine repeats all
    //    rules until none changes anything, so a rule always sees the effects of earlier ones.
    // =============================================================================================

    /** The central rule registry. */
    static final class Registry {
        /** All rules in execution order. */
        static final List<Rule> RULES =
                List.of(
                        // Maven 4 rejects or warns about these constructs (fix first, on the
                        // original model)
                        new DuplicateElementsRule(),
                        new DuplicateDeclarationsRule(),
                        new CombineAttributesRule(),
                        new DeprecatedExpressionsRule(),
                        new DirectoryExpressionsRule(),
                        new ParentRelativePathRule(),
                        new HttpRepositoriesRule(),
                        new PrerequisitesRule(),
                        new LifecyclePhasesRule(),
                        // Model 4.1.0 and the features it enables
                        new ModelVersionRule(),
                        new SubprojectsRule(),
                        new RedundantCoordinatesRule(),
                        new ParentInferenceRule(),
                        new ManagedReactorDependenciesRule(),
                        new ReactorDependencyVersionsRule(),
                        new SubprojectDiscoveryRule(),
                        new ModelVersionElementRule(),
                        new IgnoredElementsRule(),
                        // Plugins
                        new ScalaPluginMigrationRule(),
                        new PluginVersionsRule(),
                        new PluginDependencyVersionsRule(),
                        new FlattenPluginRule(),
                        new AntrunNashornRule(),
                        new AutomaticModuleNameRule(),
                        new FilteredBinaryResourcesRule(),
                        new SuperPomPluginVersionsRule(),
                        new LifecyclePluginVersionsRule(),
                        new DefaultPropertiesRule(),
                        // Java and Maven version requirements
                        new CompilerLevelFloorRule(),
                        new EnforcerMavenVersionRule(),
                        new EnforcerJavaVersionRule(),
                        // .mvn, wrapper, root marker (after the wrapper, which may create .mvn)
                        new MavenConfigOptionsRule(),
                        new MavenWrapperRule(),
                        new RootDirectoryRule(),
                        // Files outside the POM/.mvn scope (only to prevent Maven 4 errors)
                        new CiJavaVersionRule(),
                        // Detection only
                        new ExtensionsReviewRule(),
                        new CiEnvironmentReviewRule(),
                        new RemovedJdkApisRule(),
                        new PomReviewRule(),
                        new SuperPomReviewRule());

        private Registry() {}
    }

    // =============================================================================================
    // 4a. RULE HELPERS - shared building blocks for rules (pure, no I/O)
    // =============================================================================================

    /**
     * Collects the edits a rule makes to one POM, so that each rule emits at most one change per
     * file. Elements are "claimed" when edited so two decisions never edit the same span twice.
     */
    static final class PomEditor {
        private final Pom pom;
        private final TextEdits edits;
        private final List<String> details = new ArrayList<>();
        private final Set<String> verifyKeys = new TreeSet<>();
        private final Set<Integer> claimed = new HashSet<>();

        PomEditor(Pom pom) {
            this.pom = pom;
            this.edits = new TextEdits(pom.content().text());
        }

        /** Returns the POM being edited. */
        Pom pom() {
            return pom;
        }

        /** Returns the raw edit set (for helpers in {@link XmlEdit}). */
        TextEdits edits() {
            return edits;
        }

        /** Marks an element as edited; returns false if it already was. */
        boolean claim(XmlElement element) {
            return claimed.add(element.start());
        }

        /** Sets the text of an element (once) and records a detail line. */
        void setText(XmlElement element, String value, String detail) {
            if (claim(element) && !element.text().equals(value)) {
                XmlEdit.setText(edits, element, value);
                note(detail);
            }
        }

        /** Removes an element (once) and records a detail line. */
        void remove(XmlElement element, String detail) {
            if (claim(element)) {
                XmlEdit.remove(edits, element);
                note(detail);
            }
        }

        /** Records a detail line with the line number context of the POM. */
        void note(String detail) {
            details.add(detail);
        }

        /** Records an effective-POM key this edit explains (for --verify). */
        void key(String key) {
            verifyKeys.add(key);
        }

        /** Builds the change, or empty when nothing was edited or the text is unchanged. */
        Optional<Change> toChange(String summary) {
            if (edits.isEmpty()) {
                return Optional.empty();
            }
            String newText = edits.apply();
            if (newText.equals(pom.content().text())) {
                return Optional.empty();
            }
            return Optional.of(
                    Change.of(pom.path(), pom.content().withText(newText), summary, details)
                            .withVerifyKeys(verifyKeys));
        }
    }

    /** One {@link PomEditor} per POM, turned into changes at the end of a rule. */
    static final class EditSet {
        private final Map<String, PomEditor> editors = new LinkedHashMap<>();

        /** Returns the editor of a POM, creating it on first use. */
        PomEditor of(Pom pom) {
            return editors.computeIfAbsent(pom.path(), p -> new PomEditor(pom));
        }

        /** Returns the changes of all edited POMs. */
        List<Change> changes(String summary) {
            List<Change> result = new ArrayList<>();
            for (PomEditor editor : editors.values()) {
                editor.toChange(summary).ifPresent(result::add);
            }
            return result;
        }
    }

    /**
     * Base class for rules that look at each POM independently. Subclasses implement {@link #edit};
     * this class turns the edits into one change per POM.
     */
    abstract static class PerPomRule implements Rule {
        @Override
        public final List<Change> apply(ProjectState state) {
            EditSet set = new EditSet();
            for (Pom pom : state.poms().all()) {
                edit(state, pom, set.of(pom));
            }
            return set.changes(info().title());
        }

        /** Records the edits for one POM. */
        abstract void edit(ProjectState state, Pom pom, PomEditor editor);
    }

    /**
     * Where a value used by a POM is defined: either literally in an element, or in a {@code
     * <properties>} entry of the POM or a local ancestor.
     *
     * @param pom the POM that holds the defining element
     * @param element the element whose text defines the value
     * @param property the property name when the value comes from a property
     */
    record ValueSite(Pom pom, XmlElement element, Optional<String> property) {

        /**
         * Finds where the value of {@code element} (in {@code pom}) is defined. A literal value is
         * defined by the element itself; {@code ${name}} by the nearest local POM (the POM itself,
         * then its local ancestors) that declares the property in its project-level properties.
         * Returns empty for complex expressions or properties defined outside the project.
         */
        static Optional<ValueSite> of(PomIndex index, Pom pom, XmlElement element) {
            return of(index, pom, element, 0);
        }

        /** Follows property indirections ({@code a=${b}}) at most ten levels deep (cycles stop). */
        private static Optional<ValueSite> of(
                PomIndex index, Pom pom, XmlElement element, int depth) {
            String raw = element.text();
            if (!raw.contains("${")) {
                return Optional.of(new ValueSite(pom, element, Optional.empty()));
            }
            Optional<String> property = PropertyResolver.singleExpression(raw);
            if (property.isEmpty() || depth >= 10) {
                return Optional.empty();
            }
            List<Pom> chain = new ArrayList<>();
            chain.add(pom);
            chain.addAll(index.localAncestors(pom));
            for (Pom candidate : chain) {
                Optional<XmlElement> definition =
                        candidate
                                .project()
                                .child("properties")
                                .flatMap(p -> p.child(property.get()));
                if (definition.isPresent()) {
                    if (definition.get().text().contains("${")) {
                        return of(index, candidate, definition.get(), depth + 1);
                    }
                    return Optional.of(new ValueSite(candidate, definition.get(), property));
                }
            }
            return Optional.empty();
        }

        /** Describes the site for logs, e.g. "property maven.compiler.source". */
        String describe() {
            return property.map(p -> "property " + p).orElse("<" + element.name() + ">");
        }
    }

    /** Helpers to find and create POM sections. */
    static final class PomSections {
        private static final List<String> AFTER_BUILD = List.of("reporting", "profiles");

        private PomSections() {}

        /**
         * Inserts children at the end of the container found by following {@code path} from {@code
         * base}; missing containers are created (a new {@code <build>} is placed before {@code
         * <reporting>}/{@code <profiles>}).
         */
        static void addChildren(
                PomEditor editor, XmlElement base, List<String> path, List<XmlSnippet> children) {
            Map<List<String>, List<XmlSnippet>> one = new LinkedHashMap<>();
            one.put(path, children);
            addChildren(editor, base, one);
        }

        /**
         * Inserts children into several container paths at once. Containers that are missing are
         * created exactly once, even when several paths share them (e.g. build/plugins and
         * build/pluginManagement/plugins both need a new {@code <build>}).
         */
        static void addChildren(
                PomEditor editor, XmlElement base, Map<List<String>, List<XmlSnippet>> byPath) {
            Map<XmlElement, Trie> missingByAnchor = new LinkedHashMap<>();
            for (Map.Entry<List<String>, List<XmlSnippet>> entry : byPath.entrySet()) {
                List<String> path = entry.getKey();
                int depth = existingDepth(base, path);
                XmlElement anchor = follow(base, path.subList(0, depth));
                if (depth == path.size()) {
                    for (XmlSnippet child : entry.getValue()) {
                        XmlEdit.insertChild(editor.edits(), anchor, child, Position.last());
                    }
                } else {
                    missingByAnchor
                            .computeIfAbsent(anchor, a -> new Trie(""))
                            .add(path.subList(depth, path.size()), entry.getValue());
                }
            }
            missingByAnchor.forEach((anchor, trie) -> insertMissing(editor, base, anchor, trie));
        }

        /** Returns how many leading elements of {@code path} exist below {@code base}. */
        private static int existingDepth(XmlElement base, List<String> path) {
            XmlElement current = base;
            int depth = 0;
            while (depth < path.size() && current.child(path.get(depth)).isPresent()) {
                current = current.child(path.get(depth)).get();
                depth++;
            }
            return depth;
        }

        private static XmlElement follow(XmlElement base, List<String> existingPath) {
            XmlElement current = base;
            for (String step : existingPath) {
                current = current.child(step).orElseThrow();
            }
            return current;
        }

        /** Inserts the missing containers below one anchor; a new build goes before profiles. */
        private static void insertMissing(
                PomEditor editor, XmlElement base, XmlElement anchor, Trie trie) {
            for (Trie node : trie.children.values()) {
                boolean newBuild = anchor.equals(base) && "build".equals(node.name);
                Position position =
                        newBuild
                                ? Position.beforeFirstOf(anchor, AFTER_BUILD.toArray(new String[0]))
                                : Position.last();
                XmlEdit.insertChild(editor.edits(), anchor, node.toSnippet(), position);
            }
        }

        /** A tree of element names to create, with the leaf snippets to put into them. */
        private static final class Trie {
            private final String name;
            private final Map<String, Trie> children = new LinkedHashMap<>();
            private final List<XmlSnippet> leaves = new ArrayList<>();

            Trie(String name) {
                this.name = name;
            }

            void add(List<String> path, List<XmlSnippet> snippets) {
                Trie node = this;
                for (String part : path) {
                    node = node.children.computeIfAbsent(part, Trie::new);
                }
                node.leaves.addAll(snippets);
            }

            XmlSnippet toSnippet() {
                List<XmlSnippet> content = new ArrayList<>(leaves);
                children.values().forEach(c -> content.add(c.toSnippet()));
                return XmlSnippet.of(name, content);
            }
        }

        /**
         * Removes an element; when it is the only child of its container (and the container holds
         * nothing else but whitespace) the container is removed instead, recursively, but never
         * {@code <project>} or {@code <profile>}.
         */
        static void removeWithEmptyContainers(PomEditor editor, XmlElement element, String detail) {
            XmlElement target = element;
            while (target.parent().isPresent()) {
                XmlElement parent = target.parent().get();
                if ("project".equals(parent.name())
                        || "profile".equals(parent.name())
                        || parent.children().size() != 1) {
                    break;
                }
                String text = parent.document().text();
                String rest =
                        text.substring(parent.startTagEnd(), target.start())
                                + text.substring(target.end(), parent.contentEnd());
                if (!rest.isBlank()) {
                    break;
                }
                target = parent;
            }
            editor.remove(target, detail);
        }

        /**
         * Returns whether an element is inside a plugin {@code <configuration>} (free-form XML).
         */
        static boolean insideConfiguration(XmlElement element) {
            Optional<XmlElement> current = element.parent();
            while (current.isPresent()) {
                if ("configuration".equals(current.get().name())) {
                    return true;
                }
                current = current.get().parent();
            }
            return false;
        }

        /** Returns all elements of a POM (depth-first) including the root. */
        static List<XmlElement> allElements(Pom pom) {
            List<XmlElement> all = new ArrayList<>();
            all.add(pom.project());
            all.addAll(pom.project().descendants());
            return all;
        }

        /** Returns the configuration elements of a plugin (plugin-level and per execution). */
        static List<XmlElement> configurations(XmlElement plugin) {
            List<XmlElement> result = new ArrayList<>();
            plugin.child("configuration").ifPresent(result::add);
            plugin.child("executions")
                    .ifPresent(ex ->
                            ex.children("execution")
                                    .forEach(e -> e.child("configuration").ifPresent(result::add)));
            return result;
        }

        /**
         * Returns the {@code <plugin>} with the given groupId:artifactId key in the container at
         * {@code path} below the project element (e.g. build/pluginManagement/plugins).
         */
        static Optional<XmlElement> pluginIn(Pom pom, List<String> path, String key) {
            Optional<XmlElement> container = Optional.of(pom.project());
            for (String step : path) {
                container = container.flatMap(c -> c.child(step));
            }
            return container.flatMap(c ->
                    c.children("plugin").stream()
                            .filter(p ->
                                    PluginRef.of(p).map(r -> r.key().equals(key)).orElse(false))
                            .findFirst());
        }

        /** Builds a {@code <plugin>} snippet with coordinates and a version. */
        static XmlSnippet pluginSnippet(String groupId, String artifactId, String version) {
            return XmlSnippet.of(
                    "plugin",
                    XmlSnippet.text("groupId", groupId),
                    XmlSnippet.text("artifactId", artifactId),
                    XmlSnippet.text("version", version));
        }
    }

    /**
     * Rewrites {@code ${...}} expressions in element text outside comments. Used by rules that
     * replace deprecated expressions.
     */
    static final class ExpressionRewriter {
        private ExpressionRewriter() {}

        /**
         * Applies {@code rewrite} to every leaf element's raw content (comments kept as is) and
         * records the edits; returns the number of rewritten elements.
         */
        static int rewriteLeaves(PomEditor editor, Function<String, String> rewrite, String what) {
            int count = 0;
            for (XmlElement element : PomSections.allElements(editor.pom())) {
                if (!element.children().isEmpty() || element.selfClosing()) {
                    continue;
                }
                String raw = element.rawContent();
                String rewritten = rewriteOutsideComments(raw, rewrite);
                if (!rewritten.equals(raw) && editor.claim(element)) {
                    editor.edits().replace(element.startTagEnd(), element.contentEnd(), rewritten);
                    editor.note(
                            what
                                    + " in <"
                                    + element.name()
                                    + "> (line "
                                    + element.document().lineOf(element.start())
                                    + "): "
                                    + raw.trim()
                                    + " -> "
                                    + rewritten.trim());
                    count++;
                }
            }
            return count;
        }

        private static String rewriteOutsideComments(String raw, Function<String, String> rewrite) {
            StringBuilder sb = new StringBuilder();
            int i = 0;
            while (i < raw.length()) {
                int comment = raw.indexOf("<!--", i);
                if (comment < 0) {
                    sb.append(rewrite.apply(raw.substring(i)));
                    break;
                }
                sb.append(rewrite.apply(raw.substring(i, comment)));
                int end = raw.indexOf("-->", comment);
                int stop = end < 0 ? raw.length() : end + 3;
                sb.append(raw, comment, stop);
                i = stop;
            }
            return sb.toString();
        }
    }

    // =============================================================================================
    // 4b. RULES - POM model and structure
    // =============================================================================================

    /** Source references shared by several rules (full entries in SOURCES.md). */
    static final class Src {
        static final String MVNUP =
                "mvnup source, tag maven-4.0.0-rc-7:"
                    + " impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/mvnup/goals/";
        static final String GUIDE =
                "https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html";
        static final String WHATS_NEW = "https://maven.apache.org/whatsnewinmaven4.html";
        static final String MVNUP_DOC = "https://maven.apache.org/tools/mvnup.html";
        static final String MODEL_BUILDER =
                "Maven 4.0.0-rc-7 source:"
                    + " impl/maven-impl/src/main/java/org/apache/maven/impl/model/DefaultModelBuilder.java";
        static final String VALIDATOR =
                "Maven 4.0.0-rc-7 source:"
                    + " impl/maven-impl/src/main/java/org/apache/maven/impl/model/DefaultModelValidator.java";
        static final String INTERPOLATOR =
                "Maven 4.0.0-rc-7 source:"
                    + " impl/maven-impl/src/main/java/org/apache/maven/impl/model/DefaultModelInterpolator.java";
        static final String MDO =
                "Maven 4.0.0-rc-7 source: api/maven-api-model/src/main/mdo/maven.mdo";
        static final String HISTORY = "https://maven.apache.org/docs/history.html";
        static final String RELEASE_NOTES =
                "https://maven.apache.org/docs/4.0.0-rc-7/release-notes.html";

        private Src() {}
    }

    /** Removes duplicated scalar elements that Maven 4's stricter parser rejects (last wins). */
    static final class DuplicateElementsRule extends PerPomRule {
        /** Containers whose children legitimately repeat (from the 4.1.0 POM schema). */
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
            return new RuleInfo(
                    "duplicate-pom-elements",
                    "Remove duplicated POM elements (the last occurrence wins, as in Maven 3)",
                    Category.REQUIRED,
                    "Maven 3 accepted a repeated scalar element (e.g. two <version> in one"
                        + " <dependency>) and used the last one; Maven 4's POM parser rejects it."
                        + " Keeping the last occurrence reproduces Maven 3's effective model."
                        + " Free-form plugin <configuration> and list containers are never"
                        + " touched.",
                    List.of(Src.MVNUP + "DuplicateElementStrategy.java"));
        }

        @Override
        void edit(ProjectState state, Pom pom, PomEditor editor) {
            dedupe(pom.project(), editor);
        }

        private void dedupe(XmlElement element, PomEditor editor) {
            if ("configuration".equals(element.name())) {
                return;
            }
            Set<XmlElement> removed = new HashSet<>();
            if (!LIST_CONTAINERS.contains(element.name())) {
                Map<String, XmlElement> last = new LinkedHashMap<>();
                for (XmlElement child : element.children()) {
                    XmlElement previous = last.put(child.name(), child);
                    if (previous != null) {
                        removed.add(previous);
                        editor.remove(
                                previous,
                                "removed duplicate <"
                                        + child.name()
                                        + "> in "
                                        + element.path()
                                        + " (line "
                                        + previous.document().lineOf(previous.start())
                                        + "); the later one is kept");
                    }
                }
            }
            for (XmlElement child : element.children()) {
                if (!removed.contains(child)) {
                    dedupe(child, editor);
                }
            }
        }
    }

    /** Removes duplicate dependency and plugin declarations (last wins). */
    static final class DuplicateDeclarationsRule extends PerPomRule {
        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "duplicate-declarations",
                    "Remove duplicate dependency and plugin declarations (the last declaration"
                            + " wins)",
                    Category.REQUIRED,
                    "Maven 3 only warned about a dependency (groupId:artifactId:type:classifier) or"
                        + " plugin (groupId:artifactId) declared twice in the same section; Maven 4"
                        + " fails ('must be unique but found duplicate declaration'). Maven 3's"
                        + " model merging kept the last declaration, so the earlier one is removed."
                        + " If the two declarations differ, the change log says so; --verify"
                        + " compares the effective POMs.",
                    List.of(
                            Src.MVNUP + "DeduplicateDependenciesStrategy.java",
                            Src.VALIDATOR,
                            Src.GUIDE + "#Duplicate_plugin_declaration"));
        }

        @Override
        void edit(ProjectState state, Pom pom, PomEditor editor) {
            for (XmlElement container : pom.dependencyContainers()) {
                dedupe(
                        container.children("dependency"),
                        DuplicateDeclarationsRule::dependencyKey,
                        container,
                        editor);
            }
            for (XmlElement container : pom.pluginContainers()) {
                dedupe(
                        container.children("plugin"),
                        p -> PluginRef.of(p).map(PluginRef::key),
                        container,
                        editor);
            }
        }

        private static Optional<String> dependencyKey(XmlElement dependency) {
            Optional<String> artifactId = dependency.childText("artifactId");
            return artifactId.map(a ->
                    dependency.childText("groupId").orElse("")
                            + ":"
                            + a
                            + ":"
                            + dependency.childText("type").orElse("jar")
                            + ":"
                            + dependency.childText("classifier").orElse(""));
        }

        private static void dedupe(
                List<XmlElement> items,
                Function<XmlElement, Optional<String>> keyOf,
                XmlElement container,
                PomEditor editor) {
            Map<String, XmlElement> last = new LinkedHashMap<>();
            for (XmlElement item : items) {
                Optional<String> key = keyOf.apply(item);
                if (key.isEmpty()) {
                    continue;
                }
                XmlElement previous = last.put(key.get(), item);
                if (previous != null) {
                    boolean identical =
                            normalize(previous.source()).equals(normalize(item.source()));
                    editor.remove(
                            previous,
                            "removed duplicate "
                                    + item.name()
                                    + " "
                                    + key.get()
                                    + " in "
                                    + container.path()
                                    + " (line "
                                    + previous.document().lineOf(previous.start())
                                    + ")"
                                    + (identical
                                            ? ""
                                            : "; it differed from the kept declaration - please"
                                                    + " review"));
                    editor.key(
                            ("plugin".equals(item.name()) ? "plugin:" : "dependency:") + key.get());
                }
            }
        }

        private static String normalize(String xml) {
            return xml.replaceAll("\\s+", " ").replaceAll("> <", "><").trim();
        }
    }

    /** Removes invalid combine.children / combine.self values that Maven 4 rejects. */
    static final class CombineAttributesRule extends PerPomRule {
        private static final Set<String> CHILDREN = Set.of("append", "merge");
        private static final Set<String> SELF = Set.of("override", "merge", "remove");

        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "invalid-combine-attributes",
                    "Remove invalid combine.children / combine.self attribute values",
                    Category.REQUIRED,
                    "Maven 4 validates plugin configuration merge attributes and fails on"
                            + " unsupported values (combine.children: append|merge; combine.self:"
                            + " override|merge|remove). Maven 3 ignored invalid values and used the"
                            + " default (merge), so removing the attribute keeps the behaviour.",
                    List.of(
                            Src.VALIDATOR + " (validateXmlNode)",
                            Src.MVNUP + "CompatibilityFixStrategy.java"));
        }

        @Override
        void edit(ProjectState state, Pom pom, PomEditor editor) {
            for (XmlElement element : PomSections.allElements(pom)) {
                check(element, "combine.children", CHILDREN, editor);
                check(element, "combine.self", SELF, editor);
            }
        }

        private static void check(
                XmlElement element, String name, Set<String> valid, PomEditor editor) {
            element.attribute(name)
                    .filter(a -> !valid.contains(a.value()))
                    .ifPresent(a -> {
                        XmlEdit.removeAttribute(editor.edits(), element, a);
                        editor.note(
                                "removed invalid "
                                        + name
                                        + "=\""
                                        + a.value()
                                        + "\" from <"
                                        + element.name()
                                        + "> (line "
                                        + element.document().lineOf(element.start())
                                        + ")");
                    });
        }
    }

    /** Rewrites ${pom.*} and unprefixed ${version}/${groupId}/${artifactId} to ${project.*}. */
    static final class DeprecatedExpressionsRule extends PerPomRule {
        private static final Pattern POM_PREFIX = Pattern.compile("\\$\\{pom\\.");
        private static final Pattern UNPREFIXED =
                Pattern.compile("\\$\\{(version|groupId|artifactId)}");

        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "deprecated-pom-expressions",
                    "Replace ${pom.*} and unprefixed ${version}/${groupId}/${artifactId} with"
                            + " ${project.*}",
                    Category.REQUIRED,
                    "Maven 4 only accepts the 'project.' prefix for model expressions"
                        + " (DefaultModelInterpolator uses PROJECT_PREFIXES_4_0 = [project.]);"
                        + " ${pom.*} is no longer resolved and the unprefixed forms are deprecated."
                        + " The values are identical, so the effective POM does not change. Skipped"
                        + " when a POM defines a property with the same name (it would shadow the"
                        + " model value).",
                    List.of(
                            Src.INTERPOLATOR,
                            Src.WHATS_NEW + "#Application_maintenance",
                            Src.MVNUP + "CompatibilityFixStrategy.java"));
        }

        @Override
        void edit(ProjectState state, Pom pom, PomEditor editor) {
            PropertyResolver props = state.poms().properties(pom);
            boolean shadowed =
                    props.raw("version").isPresent()
                            || props.raw("groupId").isPresent()
                            || props.raw("artifactId").isPresent();
            ExpressionRewriter.rewriteLeaves(
                    editor,
                    raw -> {
                        String result =
                                POM_PREFIX
                                        .matcher(raw)
                                        .replaceAll(Matcher.quoteReplacement("${project."));
                        return shadowed
                                ? result
                                : UNPREFIXED.matcher(result).replaceAll("\\${project.$1}");
                    },
                    "rewrote deprecated expression");
        }
    }

    /** Replaces removed directory properties by the Maven 4 session properties. */
    static final class DirectoryExpressionsRule extends PerPomRule {
        private static final Map<String, String> REPLACEMENTS =
                Map.of(
                        "${maven.multiModuleProjectDirectory}", "${session.rootDirectory}",
                        "${multiModuleProjectDirectory}", "${session.rootDirectory}",
                        "${session.executionRootDirectory}", "${session.topDirectory}",
                        "${executionRootDirectory}", "${session.topDirectory}");

        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "removed-directory-properties",
                    "Replace removed directory properties with ${session.rootDirectory} /"
                            + " ${session.topDirectory}",
                    Category.REQUIRED,
                    "The migration guide lists multiModuleProjectDirectory and"
                        + " executionRootDirectory as deprecated or removed in Maven 4 and names"
                        + " ${session.rootDirectory} (directory with .mvn or root=\"true\") and"
                        + " ${session.topDirectory} (directory Maven was started in) as"
                        + " replacements. The script also makes sure the root directory is marked"
                        + " (.mvn or root=\"true\"), so ${session.rootDirectory} is defined.",
                    List.of(
                            Src.GUIDE + "#Replace_removed_directory_properties",
                            Src.WHATS_NEW
                                    + "#Declaring_the_root_directory_and_directory_properties"));
        }

        @Override
        void edit(ProjectState state, Pom pom, PomEditor editor) {
            ExpressionRewriter.rewriteLeaves(
                    editor,
                    raw -> {
                        String result = raw;
                        for (Map.Entry<String, String> e : REPLACEMENTS.entrySet()) {
                            result = result.replace(e.getKey(), e.getValue());
                        }
                        return result;
                    },
                    "replaced removed directory property");
        }
    }

    /** Fixes a parent relativePath that points at a different POM (FATAL/WARNING in Maven 4). */
    static final class ParentRelativePathRule extends PerPomRule {
        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "parent-relative-path",
                    "Fix <relativePath> values that point at a POM other than the declared parent",
                    Category.REQUIRED,
                    "Maven 4 checks the POM found at the parent's relativePath: an explicit"
                        + " relativePath pointing at a POM with other coordinates is FATAL, the"
                        + " default '../pom.xml' pointing at another POM is a WARNING. Maven 3"
                        + " silently fell back to the repository. The relativePath is corrected"
                        + " when the declared parent exists elsewhere in the project, otherwise set"
                        + " to <relativePath/> (resolve from the repository), which is exactly what"
                        + " Maven 3 did.",
                    List.of(
                            Src.MODEL_BUILDER + " (mismatchRelativePathAndGA)",
                            Src.MVNUP + "CompatibilityFixStrategy.java",
                            Src.RELEASE_NOTES + " (#13202, MNG-5146)"));
        }

        @Override
        void edit(ProjectState state, Pom pom, PomEditor editor) {
            Optional<ParentRef> parent = pom.parent();
            if (parent.isEmpty() || parent.get().artifactId().isEmpty()) {
                return;
            }
            Optional<String> target = PomIndex.relativePathTarget(state, pom, parent.get());
            if (target.isEmpty() || state.file(target.get()).isEmpty()) {
                return;
            }
            Pom found = new Pom(target.get(), state.file(target.get()).get());
            if (PomIndex.coordinatesMatch(parent.get(), found)) {
                return;
            }
            String correct =
                    findDeclaredParent(state, parent.get())
                            .map(p -> ProjectPaths.relativize(pom.directory(), p))
                            .orElse("");
            XmlElement parentElement = pom.project().child("parent").orElseThrow();
            Optional<XmlElement> relativePath = parentElement.child("relativePath");
            String description =
                    correct.isEmpty()
                            ? "<relativePath/> (parent is resolved from the repository)"
                            : "<relativePath>" + correct + "</relativePath>";
            if (relativePath.isPresent() && editor.claim(relativePath.get())) {
                editor.edits()
                        .replace(
                                relativePath.get().start(),
                                relativePath.get().end(),
                                correct.isEmpty()
                                        ? "<relativePath/>"
                                        : "<relativePath>"
                                                + XmlText.escapeText(correct)
                                                + "</relativePath>");
            } else if (relativePath.isEmpty()) {
                XmlEdit.insertChild(
                        editor.edits(),
                        parentElement,
                        XmlSnippet.text("relativePath", correct),
                        Position.last());
            }
            editor.note(
                    "parent relativePath pointed at "
                            + target.get()
                            + " ("
                            + found.artifactId().orElse("?")
                            + "); set "
                            + description);
        }

        private static Optional<String> findDeclaredParent(ProjectState state, ParentRef parent) {
            for (String path : state.paths()) {
                if (!("pom.xml".equals(path) || path.endsWith("/pom.xml"))
                        || state.file(path).isEmpty()) {
                    continue;
                }
                try {
                    Pom candidate = new Pom(path, state.file(path).get());
                    if (PomIndex.coordinatesMatch(parent, candidate)
                            && candidate.artifactId().isPresent()) {
                        return Optional.of(path);
                    }
                } catch (XmlParseException e) {
                    // not a POM we can read (e.g. a test resource); ignore
                }
            }
            return Optional.empty();
        }
    }

    /** Upgrades http:// URLs of well-known public repositories to https://. */
    static final class HttpRepositoriesRule extends PerPomRule {
        private static final Map<String, String> WELL_KNOWN =
                Map.of(
                        "http://repo1.maven.org/maven2", "https://repo.maven.apache.org/maven2",
                        "http://repo.maven.apache.org/maven2",
                                "https://repo.maven.apache.org/maven2",
                        "http://central.maven.org/maven2", "https://repo.maven.apache.org/maven2",
                        "http://repository.apache.org/snapshots",
                                "https://repository.apache.org/snapshots",
                        "http://repository.apache.org/releases",
                                "https://repository.apache.org/releases");

        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "https-repositories",
                    "Use https:// for well-known public repositories",
                    Category.REQUIRED,
                    "Since Maven 3.8.1 (and in Maven 4) http:// repositories are blocked by the"
                        + " default http blocker mirror. URLs of Maven Central and the Apache"
                        + " repository are rewritten to their canonical https URL; other http://"
                        + " repositories are reported, because their https endpoint is unknown.",
                    List.of(
                            Src.MVNUP + "RepositoryHttpsUpgradeStrategy.java",
                            "https://maven.apache.org/docs/3.8.1/release-notes.html"));
        }

        @Override
        void edit(ProjectState state, Pom pom, PomEditor editor) {
            for (XmlElement url : repositoryUrls(pom)) {
                String value = url.text();
                for (Map.Entry<String, String> e : WELL_KNOWN.entrySet()) {
                    if (value.equals(e.getKey()) || value.startsWith(e.getKey() + "/")) {
                        String replaced = e.getValue() + value.substring(e.getKey().length());
                        editor.setText(
                                url, replaced, "repository URL " + value + " -> " + replaced);
                        editor.key(
                                "repository:"
                                        + url.parent().flatMap(r -> r.childText("id")).orElse("?"));
                    }
                }
            }
        }

        @Override
        public List<Finding> detect(ProjectState state) {
            List<Finding> findings = new ArrayList<>();
            for (Pom pom : state.poms().all()) {
                for (XmlElement url : repositoryUrls(pom)) {
                    if (url.text().startsWith("http://")) {
                        findings.add(
                                new Finding(
                                        info().id(),
                                        Severity.WARNING,
                                        pom.path(),
                                        "repository URL "
                                                + url.text()
                                                + " uses http://, which Maven blocks; switch it to"
                                                + " https:// (or use a mirror in settings.xml)"));
                    }
                }
            }
            return findings;
        }

        /** Returns the url elements of all repositories, plugin repositories and deploy targets. */
        static List<XmlElement> repositoryUrls(Pom pom) {
            List<XmlElement> urls = new ArrayList<>();
            for (XmlElement base : pom.modelBases()) {
                for (String container : List.of("repositories", "pluginRepositories")) {
                    base.child(container)
                            .ifPresent(c ->
                                    c.children().forEach(r -> r.child("url").ifPresent(urls::add)));
                }
                base.child("distributionManagement")
                        .ifPresent(dm -> {
                            dm.child("repository", "url").ifPresent(urls::add);
                            dm.child("snapshotRepository", "url").ifPresent(urls::add);
                        });
            }
            return urls;
        }
    }

    /** Upgrades the POM model to 4.1.0 (namespace, schema location, modelVersion). */
    static final class ModelVersionRule extends PerPomRule {
        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "model-version-4.1.0",
                    "Upgrade POMs to model version 4.1.0",
                    Category.MODERNIZATION,
                    "Model 4.1.0 is required for the Maven 4 features applied below (subprojects,"
                        + " parent and dependency inference, subproject discovery, the root"
                        + " attribute). Maven 4 still publishes a 4.0.0 consumer POM, so consumers"
                        + " of the artifacts are unaffected; only building from source needs Maven"
                        + " 4.",
                    List.of(
                            Src.WHATS_NEW + "#Model_version_4.1.0",
                            Src.GUIDE + "#Use_POM_model_version_4.1.0",
                            Src.MVNUP + "ModelUpgradeStrategy.java"));
        }

        @Override
        void edit(ProjectState state, Pom pom, PomEditor editor) {
            String current = pom.modelVersion();
            if (pom.isModel410()) {
                return;
            }
            if (!"4.0.0".equals(current)) {
                editor.note("unknown model version " + current + " left unchanged");
                return;
            }
            XmlElement project = pom.project();
            XmlEdit.setAttribute(editor.edits(), project, "xmlns", Target.POM_NAMESPACE_410);
            project.attribute("xsi:schemaLocation")
                    .ifPresent(a ->
                            XmlEdit.setAttribute(
                                    editor.edits(),
                                    project,
                                    "xsi:schemaLocation",
                                    Target.POM_SCHEMA_LOCATION_410));
            project.child("modelVersion")
                    .ifPresent(mv -> {
                        editor.claim(mv);
                        XmlEdit.setText(editor.edits(), mv, Target.MODEL_VERSION_410);
                    });
            editor.note(
                    "model version 4.0.0 -> 4.1.0 (namespace"
                            + (project.attribute("xsi:schemaLocation").isPresent()
                                    ? ", schema location"
                                    : "")
                            + ", modelVersion)");
        }
    }

    /** Renames modules/module to subprojects/subproject (model 4.1.0). */
    static final class SubprojectsRule extends PerPomRule {
        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "modules-to-subprojects",
                    "Rename <modules>/<module> to <subprojects>/<subproject>",
                    Category.MODERNIZATION,
                    "<modules> is deprecated in model 4.1.0 (Maven 4 warns 'deprecated modules"
                        + " element, use subprojects instead' for the project-level element);"
                        + " <subprojects> has the same meaning. <modules> inside profiles is"
                        + " deliberately kept: Maven 4.0.0-rc-7 removes only project-level"
                        + " subprojects from the consumer POM, so a profile-level <subprojects> (a"
                        + " 4.1.0-only element) makes the consumer POM of a pom-packaged parent"
                        + " un-downgradable and install/deploy fail (verified with 4.0.0-rc-7).",
                    List.of(
                            Src.GUIDE + "#Use_.3Csubprojects.3E_instead_of_.3Cmodules.3E",
                            Src.VALIDATOR,
                            Src.MVNUP + "ModelUpgradeStrategy.java",
                            "Maven 4.0.0-rc-7 source:"
                                + " impl/maven-core/src/main/java/org/apache/maven/internal/transformation/impl/DefaultConsumerPomBuilder.java"
                                + " (transformPom)"));
        }

        @Override
        void edit(ProjectState state, Pom pom, PomEditor editor) {
            XmlElement project = pom.project();
            Optional<XmlElement> modules = project.child("modules");
            if (!pom.isModel410() || modules.isEmpty()) {
                return;
            }
            if (project.child("subprojects").isPresent()) {
                editor.note(
                        "both <modules> and <subprojects> in the project; left for a manual merge");
                return;
            }
            XmlEdit.rename(editor.edits(), modules.get(), "subprojects");
            for (XmlElement module : modules.get().children("module")) {
                XmlEdit.rename(editor.edits(), module, "subproject");
            }
            editor.note(
                    "renamed <modules> to <subprojects> ("
                            + modules.get().children("module").size()
                            + " entries)");
        }
    }

    /** Replaces the deprecated pre-/post- phase names with before:/after: phases. */
    static final class LifecyclePhasesRule extends PerPomRule {
        private static final Map<String, String> PHASES =
                Map.of(
                        "pre-clean", "before:clean",
                        "post-clean", "after:clean",
                        "pre-integration-test", "before:integration-test",
                        "post-integration-test", "after:integration-test",
                        "pre-site", "before:site",
                        "post-site", "after:site");

        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "lifecycle-phase-aliases",
                    "Bind executions to before:/after: phases instead of pre-/post- phases",
                    Category.REQUIRED,
                    "Maven 4 replaces the pre-* and post-* phases by before:<phase> and"
                        + " after:<phase>; the old names are only deprecated aliases. Note the"
                        + " documented behaviour change that also applies to the aliases: Maven 4"
                        + " always runs after:clean when 'clean' is requested (Maven 3 ran"
                        + " post-clean only on request).",
                    List.of(
                            Src.GUIDE
                                    + "#Replace_plugin_bindings_to_pre-_and_post-_lifecycle_phase",
                            Src.WHATS_NEW + "#Before-_and_after-phases.2C_ordering_of_executions",
                            Src.MVNUP + "ModelUpgradeStrategy.java"));
        }

        @Override
        void edit(ProjectState state, Pom pom, PomEditor editor) {
            for (PluginRef plugin : pom.plugins()) {
                List<XmlElement> executions =
                        plugin.element()
                                .child("executions")
                                .map(e -> e.children("execution"))
                                .orElse(List.of());
                for (XmlElement execution : executions) {
                    Optional<XmlElement> phase = execution.child("phase");
                    String replacement = phase.map(p -> PHASES.get(p.text())).orElse(null);
                    if (replacement != null) {
                        String id = execution.childText("id").orElse("default");
                        editor.setText(
                                phase.get(),
                                replacement,
                                plugin.artifactId()
                                        + " execution "
                                        + id
                                        + ": phase "
                                        + phase.get().text()
                                        + " -> "
                                        + replacement);
                        editor.key("plugin:" + plugin.key());
                    }
                }
            }
        }
    }

    /** Removes a child's groupId/version that merely repeat the parent's. */
    static final class RedundantCoordinatesRule extends PerPomRule {
        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "redundant-child-coordinates",
                    "Remove a POM's own groupId/version when they equal the parent's",
                    Category.CLEANUP,
                    "groupId and version are inherited from <parent>; repeating identical values is"
                            + " redundant in every model version. Only exact textual matches are"
                            + " removed, so the effective coordinates stay the same.",
                    List.of(
                            Src.MVNUP + "InferenceStrategy.java (trimParentElementLimited)",
                            "https://maven.apache.org/pom.html#Inheritance"));
        }

        @Override
        void edit(ProjectState state, Pom pom, PomEditor editor) {
            Optional<ParentRef> parent = pom.parent();
            if (parent.isEmpty()) {
                return;
            }
            removeIfEqual(pom, "groupId", parent.get().groupId(), editor);
            removeIfEqual(pom, "version", parent.get().version(), editor);
        }

        private static void removeIfEqual(
                Pom pom, String name, Optional<String> parentValue, PomEditor editor) {
            pom.project()
                    .child(name)
                    .ifPresent(own -> {
                        if (parentValue.isPresent() && parentValue.get().equals(own.text())) {
                            editor.remove(
                                    own,
                                    "removed <"
                                            + name
                                            + ">"
                                            + own.text()
                                            + "</"
                                            + name
                                            + "> (inherited from the parent)");
                        }
                    });
        }
    }

    /** Uses Maven 4 parent inference: local parents are referenced without coordinates. */
    static final class ParentInferenceRule extends PerPomRule {
        private static final Set<String> DEFAULT_PATHS =
                Set.of("..", "../", "../pom.xml", "./../pom.xml");

        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "parent-inference",
                    "Reference local parents without coordinates (<parent/>)",
                    Category.MODERNIZATION,
                    "With model 4.1.0 Maven infers groupId, artifactId and version of a parent"
                        + " found via relativePath ('<parent/>' defaults to '..'). Applied only"
                        + " when the relativePath really resolves to that project POM and its"
                        + " version matches. For parents outside the project an explicit, non-empty"
                        + " relativePath together with coordinates triggers the 4.1.0 warning 'only"
                        + " specify relativePath or groupId/artifactId'; it is replaced by"
                        + " <relativePath/> when it does not point at a project POM.",
                    List.of(
                            Src.WHATS_NEW + "#Parent_inference",
                            Src.GUIDE + "#Automatic_versioning_in_multi_subprojects_setups",
                            Src.VALIDATOR,
                            Src.MVNUP + "InferenceStrategy.java"));
        }

        @Override
        void edit(ProjectState state, Pom pom, PomEditor editor) {
            if (!pom.isModel410() || pom.parent().isEmpty()) {
                return;
            }
            XmlElement parent = pom.project().child("parent").orElseThrow();
            Optional<Pom> local = state.poms().localParent(pom);
            if (local.isPresent()) {
                inferLocal(state, local.get(), parent, editor);
            } else {
                dropUselessRelativePath(state, pom, parent, editor);
            }
        }

        private void inferLocal(
                ProjectState state, Pom localParent, XmlElement parent, PomEditor editor) {
            Optional<String> declaredVersion = parent.childText("version");
            Optional<String> actualVersion = state.poms().version(localParent);
            if (declaredVersion.isPresent() && !declaredVersion.equals(actualVersion)) {
                return;
            }
            List<XmlElement> removable = new ArrayList<>();
            for (String name : List.of("groupId", "artifactId", "version")) {
                parent.child(name).ifPresent(removable::add);
            }
            parent.child("relativePath")
                    .filter(rp -> DEFAULT_PATHS.contains(rp.text()))
                    .ifPresent(removable::add);
            if (removable.isEmpty()) {
                return;
            }
            if (removable.size() == parent.children().size()
                    && XmlText.decodeContent(stripChildren(parent)).isBlank()
                    && !stripChildren(parent).contains("<!--")) {
                if (editor.claim(parent)) {
                    editor.edits().replace(parent.start(), parent.end(), "<parent/>");
                    editor.note(
                            "parent "
                                    + localParent.path()
                                    + " is inferred: replaced the parent declaration by <parent/>");
                }
                return;
            }
            for (XmlElement element : removable) {
                editor.remove(
                        element,
                        "removed parent <"
                                + element.name()
                                + "> (inferred from "
                                + localParent.path()
                                + ")");
            }
        }

        private static String stripChildren(XmlElement element) {
            String text = element.document().text();
            StringBuilder sb = new StringBuilder();
            int cursor = element.startTagEnd();
            for (XmlElement child : element.children()) {
                sb.append(text, cursor, child.start());
                cursor = child.end();
            }
            sb.append(text, cursor, element.contentEnd());
            return sb.toString();
        }

        private void dropUselessRelativePath(
                ProjectState state, Pom pom, XmlElement parent, PomEditor editor) {
            Optional<XmlElement> relativePath = parent.child("relativePath");
            if (relativePath.isEmpty()
                    || relativePath.get().text().isEmpty()
                    || parent.child("artifactId").isEmpty()) {
                return;
            }
            Optional<String> target =
                    PomIndex.relativePathTarget(state, pom, pom.parent().orElseThrow());
            if (target.isPresent() && state.exists(target.get())) {
                return;
            }
            if (editor.claim(relativePath.get())) {
                editor.edits()
                        .replace(
                                relativePath.get().start(),
                                relativePath.get().end(),
                                "<relativePath/>");
                editor.note(
                        "relativePath '"
                                + relativePath.get().text()
                                + "' points at no POM; replaced by <relativePath/> (external"
                                + " parent)");
            }
        }
    }

    /** Removes versions of dependencies on other projects of the same reactor (inferred). */
    static final class ReactorDependencyVersionsRule extends PerPomRule {
        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "reactor-dependency-versions",
                    "Omit the version of dependencies on projects of the same build",
                    Category.MODERNIZATION,
                    "With model 4.1.0 Maven infers the version of a dependency on another project"
                        + " of the reactor (DefaultModelBuilder.inferDependencies) and writes it"
                        + " into the consumer POM. Applied to the project's <dependencies> and"
                        + " <dependencyManagement> only, because Maven does not infer versions"
                        + " inside profiles or plugin dependencies; only when the declared version"
                        + " equals the target project's version. The groupId is kept, as in the"
                        + " official example.",
                    List.of(
                            Src.WHATS_NEW + "#Automatic_versioning_.28POM_inference.29",
                            Src.GUIDE + "#Automatic_versioning_in_multi_subprojects_setups",
                            Src.MODEL_BUILDER + " (transformFileToRaw, inferDependencies)"));
        }

        @Override
        void edit(ProjectState state, Pom pom, PomEditor editor) {
            if (!pom.isModel410()) {
                return;
            }
            PomIndex index = state.poms();
            PropertyResolver props = index.properties(pom);
            List<XmlElement> containers = new ArrayList<>();
            pom.project().child("dependencies").ifPresent(containers::add);
            pom.project().child("dependencyManagement", "dependencies").ifPresent(containers::add);
            for (XmlElement container : containers) {
                for (XmlElement dependency : container.children("dependency")) {
                    Optional<XmlElement> version = dependency.child("version");
                    Optional<Pom> target = ReactorDeps.target(index, props, dependency);
                    if (version.isEmpty() || target.isEmpty() || target.get().equals(pom)) {
                        continue;
                    }
                    String declared = props.resolve(version.get().text());
                    String actual =
                            index.properties(target.get())
                                    .resolve(index.version(target.get()).orElse(""));
                    if (declared.equals(actual) && !declared.contains("${")) {
                        editor.remove(
                                version.get(),
                                "dependency on "
                                        + target.get().artifactId().orElse("?")
                                        + ": version "
                                        + version.get().text()
                                        + " is inferred from the reactor");
                    }
                }
            }
        }
    }

    /** Helpers for dependencies that point at reactor projects. */
    static final class ReactorDeps {
        private ReactorDeps() {}

        /**
         * Returns the reactor project a dependency refers to (groupId resolved; jar-like types).
         */
        static Optional<Pom> target(PomIndex index, PropertyResolver props, XmlElement dependency) {
            Optional<String> artifactId = dependency.childText("artifactId");
            Optional<String> groupId = dependency.childText("groupId").map(props::resolve);
            if (artifactId.isEmpty()
                    || groupId.isEmpty()
                    || "import".equals(dependency.childText("scope").orElse(""))) {
                return Optional.empty();
            }
            return index.byKey(groupId.get(), props.resolve(artifactId.get()));
        }
    }

    /** Removes dependencyManagement entries that only pin the version of reactor projects. */
    static final class ManagedReactorDependenciesRule implements Rule {
        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "managed-reactor-dependencies",
                    "Remove dependencyManagement entries that only pin versions of the build's own"
                            + " projects",
                    Category.CLEANUP,
                    "With model 4.1.0 a dependency on a reactor project gets its version inferred,"
                        + " so a management entry that contains nothing but"
                        + " groupId/artifactId/version (equal to the project's version) is"
                        + " redundant. Kept for BOM-like POMs (packaging bom, imported POMs, or"
                        + " pom-packaged POMs that are neither parent nor aggregator) and when any"
                        + " project declares that dependency without version inside a profile or as"
                        + " a plugin dependency, where Maven does not infer versions.",
                    List.of(
                            Src.MVNUP + "InferenceStrategy.java (applyDependencyInference)",
                            Src.MODEL_BUILDER + " (inferDependencies)",
                            Src.WHATS_NEW + "#Automatic_versioning_.28POM_inference.29"));
        }

        @Override
        public List<Change> apply(ProjectState state) {
            PomIndex index = state.poms();
            EditSet set = new EditSet();
            for (Pom pom : index.all()) {
                Optional<XmlElement> container =
                        pom.project().child("dependencyManagement", "dependencies");
                if (container.isPresent() && pom.isModel410() && !isBomLike(index, pom)) {
                    removeRedundant(index, pom, container.get(), set.of(pom));
                }
            }
            return set.changes(info().title());
        }

        private static void removeRedundant(
                PomIndex index, Pom pom, XmlElement container, PomEditor editor) {
            PropertyResolver props = index.properties(pom);
            List<XmlElement> removable = new ArrayList<>();
            for (XmlElement dependency : container.children("dependency")) {
                if (isPlainReactorPin(index, props, dependency)
                        && !usedWithoutVersionWhereNotInferred(index, dependency, props)) {
                    removable.add(dependency);
                }
            }
            if (!removable.isEmpty() && removable.size() == container.children().size()) {
                PomSections.removeWithEmptyContainers(
                        editor,
                        container,
                        "removed dependencyManagement that only managed reactor projects");
            } else {
                for (XmlElement dependency : removable) {
                    editor.remove(
                            dependency,
                            "removed managed version of reactor project "
                                    + dependency.childText("artifactId").orElse("?"));
                }
            }
            for (XmlElement dependency : removable) {
                editor.key(
                        "managed:"
                                + props.resolve(dependency.childText("groupId").orElse(""))
                                + ":"
                                + dependency.childText("artifactId").orElse(""));
            }
        }

        private static boolean isPlainReactorPin(
                PomIndex index, PropertyResolver props, XmlElement dependency) {
            Set<String> names =
                    dependency.children().stream()
                            .map(XmlElement::name)
                            .collect(Collectors.toSet());
            if (!Set.of("groupId", "artifactId", "version").equals(names)
                    && !Set.of("groupId", "artifactId").equals(names)) {
                return false;
            }
            Optional<Pom> target = ReactorDeps.target(index, props, dependency);
            if (target.isEmpty()) {
                return false;
            }
            if (dependency.child("version").isEmpty()) {
                return true;
            }
            String declared = props.resolve(dependency.childText("version").orElse(""));
            String actual =
                    index.properties(target.get()).resolve(index.version(target.get()).orElse(""));
            return declared.equals(actual) && !declared.contains("${");
        }

        private static boolean usedWithoutVersionWhereNotInferred(
                PomIndex index, XmlElement managed, PropertyResolver props) {
            String key =
                    props.resolve(managed.childText("groupId").orElse(""))
                            + ":"
                            + managed.childText("artifactId").orElse("");
            for (Pom pom : index.all()) {
                PropertyResolver p = index.properties(pom);
                List<XmlElement> containers = new ArrayList<>();
                pom.project()
                        .child("profiles")
                        .ifPresent(profiles ->
                                profiles.children("profile")
                                        .forEach(profile -> {
                                            profile.child("dependencies")
                                                    .ifPresent(containers::add);
                                            profile.child("dependencyManagement", "dependencies")
                                                    .ifPresent(containers::add);
                                        }));
                pom.plugins()
                        .forEach(pl ->
                                pl.element().child("dependencies").ifPresent(containers::add));
                for (XmlElement container : containers) {
                    for (XmlElement dep : container.children("dependency")) {
                        String depKey =
                                p.resolve(dep.childText("groupId").orElse(""))
                                        + ":"
                                        + dep.childText("artifactId").orElse("");
                        if (depKey.equals(key) && dep.child("version").isEmpty()) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }

        /** Returns whether a POM serves as a BOM (its dependencyManagement is its purpose). */
        static boolean isBomLike(PomIndex index, Pom pom) {
            if ("bom".equals(pom.packaging())) {
                return true;
            }
            Optional<String> key = index.key(pom);
            boolean imported =
                    key.isPresent()
                            && index.all().stream()
                                    .anyMatch(other -> imports(index, other, key.get()));
            boolean parentOrAggregator =
                    !index.localChildren(pom).isEmpty() || !pom.moduleEntries().isEmpty();
            boolean plainPom = "pom".equals(pom.packaging()) && !parentOrAggregator;
            return imported || plainPom;
        }

        /** Returns whether {@code pom} imports {@code groupId:artifactId} with scope import. */
        private static boolean imports(PomIndex index, Pom pom, String key) {
            PropertyResolver props = index.properties(pom);
            for (XmlElement container : pom.dependencyContainers()) {
                for (XmlElement d : container.children("dependency")) {
                    String depKey =
                            props.resolve(d.childText("groupId").orElse(""))
                                    + ":"
                                    + d.childText("artifactId").orElse("");
                    if ("import".equals(d.childText("scope").orElse("")) && key.equals(depKey)) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    /** Removes a {@code <subprojects>} list that Maven 4 discovers automatically. */
    static final class SubprojectDiscoveryRule extends PerPomRule {
        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "subproject-discovery",
                    "Remove <subprojects> lists that equal the automatically discovered"
                            + " subprojects",
                    Category.MODERNIZATION,
                    "Maven 4 (model 4.1.0, packaging pom) discovers every direct subdirectory"
                        + " containing a pom.xml when no <subprojects>/<modules> are declared. The"
                        + " list is removed only when it names exactly those directories, no"
                        + " profile declares subprojects, and discovery is not disabled in"
                        + " .mvn/maven.config. The reactor order is still computed from the"
                        + " dependencies.",
                    List.of(
                            Src.WHATS_NEW + "#Subprojects_discovery",
                            Src.MODEL_BUILDER + " (subprojects discovery)",
                            Src.MVNUP + "InferenceStrategy.java (applySubprojectsInference)"));
        }

        @Override
        void edit(ProjectState state, Pom pom, PomEditor editor) {
            Optional<XmlElement> subprojects = pom.project().child("subprojects");
            if (subprojects.isEmpty() || !discoveryApplies(state, pom)) {
                return;
            }
            Set<String> declared = new TreeSet<>();
            for (XmlElement entry : subprojects.get().children("subproject")) {
                declared.add(normalize(entry.text()));
            }
            Set<String> discovered =
                    PomIndex.discoveredSubprojects(state, pom.directory()).keySet();
            boolean simpleNames =
                    declared.stream().noneMatch(n -> n.contains("/") || n.contains("$"));
            if (!declared.isEmpty() && declared.equals(discovered) && simpleNames) {
                editor.remove(
                        subprojects.get(),
                        "removed <subprojects> " + declared + " (discovered automatically)");
            }
        }

        /**
         * Returns whether Maven 4 would discover this POM's subprojects: model 4.1.0, packaging
         * pom, no {@code <modules>}, none in profiles, discovery not disabled in maven.config.
         */
        private static boolean discoveryApplies(ProjectState state, Pom pom) {
            boolean profileModules =
                    pom.modelBases().stream()
                            .skip(1)
                            .anyMatch(b ->
                                    b.child("modules").isPresent()
                                            || b.child("subprojects").isPresent());
            String switchValue =
                    MavenConfig.userProperties(state).get("maven.project.discoverSubprojects");
            return pom.isModel410()
                    && "pom".equals(pom.packaging())
                    && pom.project().child("modules").isEmpty()
                    && !profileModules
                    && !"false".equals(switchValue);
        }

        /** Normalises "./a/", "a/pom.xml" and "a\" to "a". */
        private static String normalize(String entry) {
            return entry.replace('\\', '/')
                    .replaceAll("^\\./", "")
                    .replaceAll("/pom\\.xml$", "")
                    .replaceAll("/$", "");
        }
    }

    /** Removes {@code <modelVersion>} where the 4.1.0 namespace already defines it. */
    static final class ModelVersionElementRule extends PerPomRule {
        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "model-version-element",
                    "Remove <modelVersion> when the 4.1.0 namespace defines it",
                    Category.CLEANUP,
                    "Maven 4 derives the model version from the POM namespace"
                            + " (http://maven.apache.org/POM/4.1.0), so the element is redundant.",
                    List.of(
                            Src.MVNUP + "InferenceStrategy.java (applyModelVersionInference)",
                            Src.MVNUP + "ModelVersionUtils.java"));
        }

        @Override
        void edit(ProjectState state, Pom pom, PomEditor editor) {
            boolean namespace410 =
                    pom.project()
                            .attribute("xmlns")
                            .map(a -> Target.POM_NAMESPACE_410.equals(a.value()))
                            .orElse(false);
            pom.project()
                    .child("modelVersion")
                    .filter(mv -> namespace410 && Target.MODEL_VERSION_410.equals(mv.text()))
                    .ifPresent(mv ->
                            editor.remove(
                                    mv,
                                    "removed <modelVersion>4.1.0</modelVersion> (implied by the"
                                            + " namespace)"));
        }
    }

    /**
     * Removes elements Maven ignores: model-level {@code <reports>}, plugin-level {@code <goals>}.
     */
    static final class IgnoredElementsRule extends PerPomRule {
        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "ignored-elements",
                    "Remove ignored elements: model-level <reports> and plugin-level <goals>",
                    Category.CLEANUP,
                    "The 4.1.0 model marks <reports> (directly under <project>/<profile>) as 'Now"
                        + " ignored by Maven' and <plugin><goals> as 'Unused by Maven'. Removing"
                        + " them changes nothing at build time.",
                    List.of(Src.MDO + " (reports, Plugin.goals)"));
        }

        @Override
        void edit(ProjectState state, Pom pom, PomEditor editor) {
            for (XmlElement base : pom.modelBases()) {
                base.child("reports")
                        .ifPresent(r ->
                                editor.remove(r, "removed ignored <reports> in " + base.path()));
            }
            for (PluginRef plugin : pom.plugins()) {
                plugin.element()
                        .child("goals")
                        .ifPresent(g ->
                                editor.remove(
                                        g,
                                        "removed unused plugin-level <goals> of "
                                                + plugin.artifactId()));
            }
        }
    }

    /** Removes {@code <prerequisites>} from projects that are not Maven plugins. */
    static final class PrerequisitesRule extends PerPomRule {
        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "prerequisites",
                    "Remove <prerequisites> from projects that are not Maven plugins",
                    Category.REQUIRED,
                    "Maven 4 warns 'The project ... uses prerequisites which is only intended for"
                        + " maven-plugin projects'; for other packagings the element has no effect."
                        + " The required Maven version is enforced by the Maven Wrapper / Enforcer"
                        + " instead.",
                    List.of(
                            "Maven 4.0.0-rc-7 source:"
                                + " impl/maven-core/src/main/java/org/apache/maven/DefaultMaven.java"
                                + " (validatePrerequisitesForNonMavenPluginProjects)"));
        }

        @Override
        void edit(ProjectState state, Pom pom, PomEditor editor) {
            if (!"maven-plugin".equals(pom.packaging())) {
                pom.project()
                        .child("prerequisites")
                        .ifPresent(p ->
                                editor.remove(
                                        p,
                                        "removed <prerequisites> (packaging "
                                                + pom.packaging()
                                                + ")"));
            }
        }
    }

    /** Marks the root POM with root="true" when there is no .mvn directory. */
    static final class RootDirectoryRule implements Rule {
        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "root-directory",
                    "Mark the project root (root=\"true\") when there is no .mvn directory",
                    Category.REQUIRED,
                    "Without a .mvn directory or root=\"true\" Maven 4 warns 'Unable to find the"
                        + " root directory' and ${project.rootDirectory}/${session.rootDirectory}"
                        + " are undefined. The Maven Wrapper (added unless --no-wrapper) creates"
                        + " .mvn; otherwise the 4.1.0 root attribute is set on the root POM.",
                    List.of(
                            Src.GUIDE + "#Define_project.27s_root_directory",
                            Src.WHATS_NEW
                                    + "#Declaring_the_root_directory_and_directory_properties"));
        }

        @Override
        public List<Change> apply(ProjectState state) {
            Pom root = state.poms().root();
            if (state.directoryExists(".mvn")
                    || !root.isModel410()
                    || root.project().attribute("root").isPresent()) {
                return List.of();
            }
            PomEditor editor = new PomEditor(root);
            XmlEdit.setAttribute(editor.edits(), root.project(), "root", "true");
            editor.note("added root=\"true\" to the root <project>");
            return editor.toChange(info().title()).map(List::of).orElse(List.of());
        }
    }

    // =============================================================================================
    // 4c. RULES - plugins, compiler level, enforcer
    // =============================================================================================

    /**
     * Raises plugin versions that fail with Maven 4 to the lowest working version, wherever the
     * version is defined: a literal, a property in the project, or (for versions inherited from an
     * external parent read from the local repository) an override in the topmost project POM.
     */
    static final class PluginVersionsRule implements Rule {
        private static final String SHADE_RESOURCE_PACKAGE =
                "org.apache.maven.plugins.shade.resource.";

        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "plugin-minimum-versions",
                    "Upgrade plugins whose version fails with Maven 4 to the lowest working"
                            + " version",
                    Category.REQUIRED,
                    "Only plugins known to fail, warn or depend on removed Maven 3 APIs under Maven"
                            + " 4 are changed, and only to the lowest version that works (mvnup's"
                            + " curated minimum for 4.0.0-rc-7; see PluginCatalog.UPGRADES)."
                            + " Property-based versions are updated where the property is defined."
                            + " Versions inherited from an external parent are overridden in the"
                            + " topmost project POM. maven-shade-plugin with custom resource"
                            + " transformers and quarkus-maven-plugin with a Quarkus 2 platform are"
                            + " reported instead.",
                    List.of(
                            Src.MVNUP + "PluginUpgradeStrategy.java",
                            Src.GUIDE + "#Update_few_necessary_plugins_to_Maven_4_version"));
        }

        /** A planned version change at one definition site. */
        private record Planned(ValueSite site, String version, String pluginKey, String reason) {}

        /**
         * An override for a plugin version inherited from an external parent.
         *
         * @param groupId plugin groupId
         * @param artifactId plugin artifactId
         * @param version version to pin
         * @param buildPlugins true if the parent declares it in build/plugins (pluginManagement
         *     cannot override an inherited build/plugins version), else pluginManagement
         * @param origin the external parent that declares the old version
         * @param reason why the old version fails
         */
        private record PluginOverride(
                String groupId,
                String artifactId,
                String version,
                boolean buildPlugins,
                String origin,
                String reason) {

            String key() {
                return groupId + ":" + artifactId;
            }
        }

        /**
         * Everything the rule decided for one state: version edits at definition sites (keyed by
         * POM and element offset) and overrides per topmost POM. If two decisions hit the same
         * site, the higher version wins.
         */
        private static final class Plan {
            private final Map<String, Planned> edits = new LinkedHashMap<>();
            private final Map<String, Map<String, PluginOverride>> overrides =
                    new LinkedHashMap<>();

            void edit(Planned p) {
                String id = p.site().pom().path() + "@" + p.site().element().start();
                edits.merge(id, p, (a, b) -> higher(a.version(), b.version()) ? a : b);
            }

            void override(Pom top, PluginOverride o) {
                overrides
                        .computeIfAbsent(top.path(), k -> new LinkedHashMap<>())
                        .merge(o.key(), o, (a, b) -> higher(a.version(), b.version()) ? a : b);
            }

            private static boolean higher(String a, String b) {
                return MavenVersion.parse(a).compareTo(MavenVersion.parse(b)) >= 0;
            }
        }

        @Override
        public List<Change> apply(ProjectState state) {
            PomIndex index = state.poms();
            Plan plan = new Plan();
            for (Pom pom : index.all()) {
                planDeclared(index, pom, plan);
                planInherited(index, pom, plan);
            }
            EditSet set = new EditSet();
            for (Planned p : plan.edits.values()) {
                PomEditor editor = set.of(p.site().pom());
                String detail =
                        p.pluginKey()
                                + ": "
                                + p.site().describe()
                                + " "
                                + p.site().element().text()
                                + " -> "
                                + p.version()
                                + " ("
                                + p.reason()
                                + ")";
                editor.setText(p.site().element(), p.version(), detail);
                editor.key("plugin:" + p.pluginKey());
                editor.key("pluginManagement:" + p.pluginKey());
                p.site().property().ifPresent(prop -> editor.key("property:" + prop));
            }
            for (Map.Entry<String, Map<String, PluginOverride>> e : plan.overrides.entrySet()) {
                addOverrides(index.get(e.getKey()).orElseThrow(), e.getValue().values(), set);
            }
            return set.changes(info().title());
        }

        /** Plans upgrades of versions declared in the POM itself (literal or property). */
        private void planDeclared(PomIndex index, Pom pom, Plan plan) {
            PropertyResolver props = index.properties(pom);
            for (PluginRef plugin : pom.plugins()) {
                Optional<PluginUpgrade> upgrade = PluginCatalog.upgradeFor(plugin.key());
                if (upgrade.isEmpty()
                        || plugin.versionElement().isEmpty()
                        || isExempt(index, pom, plugin)) {
                    continue;
                }
                String current = props.resolve(plugin.version().orElse(""));
                Optional<String> target = upgrade.get().upgradeFor(current);
                Optional<ValueSite> site =
                        definitionSite(index, pom, plugin.versionElement().get());
                if (target.isPresent() && site.isPresent()) {
                    plan.edit(
                            new Planned(
                                    site.get(),
                                    target.get(),
                                    plugin.key(),
                                    upgrade.get().reason()));
                }
            }
        }

        /**
         * Returns where a plugin version is changed: its property definition, unless that property
         * also versions a dependency (e.g. a Quarkus platform BOM). Then the plugin gets a literal
         * version, so the dependencies keep their versions.
         */
        private static Optional<ValueSite> definitionSite(
                PomIndex index, Pom pom, XmlElement versionElement) {
            Optional<ValueSite> site = ValueSite.of(index, pom, versionElement);
            boolean shared =
                    site.flatMap(ValueSite::property)
                            .map(p -> versionsDependencies(index, "${" + p + "}"))
                            .orElse(false);
            return shared
                    ? Optional.of(new ValueSite(pom, versionElement, Optional.empty()))
                    : site;
        }

        /** Returns whether any dependency version in the project uses the expression. */
        private static boolean versionsDependencies(PomIndex index, String expression) {
            for (Pom pom : index.all()) {
                for (XmlElement container : pom.dependencyContainers()) {
                    for (XmlElement dep : container.children("dependency")) {
                        if (dep.childText("version")
                                .map(v -> v.contains(expression))
                                .orElse(false)) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }

        /**
         * Plans upgrades of versions the POM inherits from external parents for plugins it uses
         * (declared without version, bound by its packaging, or declared by the parent).
         */
        private void planInherited(PomIndex index, Pom pom, Plan plan) {
            List<ExternalPom> external = index.externalChain(pom);
            PropertyResolver props = index.properties(pom);
            for (String key : usedPlugins(pom, external)) {
                Optional<PluginUpgrade> upgrade = PluginCatalog.upgradeFor(key);
                if (upgrade.isEmpty() || hasLocalVersion(index, pom, key)) {
                    continue;
                }
                Optional<ExternalDeclaration> declared = nearestExternalDeclaration(external, key);
                if (declared.isEmpty()) {
                    continue;
                }
                String raw = declared.get().plugin().version().orElseThrow();
                Optional<String> target = upgrade.get().upgradeFor(props.resolve(raw));
                if (target.isPresent()) {
                    planOverride(index, pom, declared.get(), target.get(), upgrade.get(), plan);
                }
            }
        }

        /** A versioned plugin declaration found in an external parent. */
        private record ExternalDeclaration(PluginRef plugin, ExternalPom origin) {}

        private static Set<String> usedPlugins(Pom pom, List<ExternalPom> external) {
            Set<String> used = new TreeSet<>(PluginCatalog.lifecyclePlugins(pom.packaging()));
            pom.plugins().stream().filter(p -> !p.managed()).map(PluginRef::key).forEach(used::add);
            external.forEach(ext -> externalBuildPlugins(ext).forEach(p -> used.add(p.key())));
            return used;
        }

        private static Optional<ExternalDeclaration> nearestExternalDeclaration(
                List<ExternalPom> external, String key) {
            for (ExternalPom ext : external) {
                for (PluginRef p : externalDeclarations(ext)) {
                    if (p.key().equals(key) && p.version().isPresent()) {
                        return Optional.of(new ExternalDeclaration(p, ext));
                    }
                }
            }
            return Optional.empty();
        }

        /**
         * Fixes an inherited version: through the property in a project POM when the external
         * declaration uses one that the project overrides, else by pinning the plugin in the
         * topmost project POM.
         */
        private void planOverride(
                PomIndex index,
                Pom pom,
                ExternalDeclaration declared,
                String target,
                PluginUpgrade upgrade,
                Plan plan) {
            PluginRef plugin = declared.plugin();
            Optional<String> property =
                    PropertyResolver.singleExpression(plugin.version().orElseThrow());
            Optional<ValueSite> localDefinition =
                    property.flatMap(p -> localPropertyDefinition(index, pom, p));
            if (localDefinition.isPresent()) {
                plan.edit(
                        new Planned(localDefinition.get(), target, plugin.key(), upgrade.reason()));
                return;
            }
            plan.override(
                    index.localTop(pom),
                    new PluginOverride(
                            plugin.groupId(),
                            plugin.artifactId(),
                            target,
                            !plugin.managed(),
                            declared.origin().coordinates(),
                            upgrade.reason()));
        }

        private static Optional<ValueSite> localPropertyDefinition(
                PomIndex index, Pom pom, String property) {
            List<Pom> chain = new ArrayList<>(List.of(pom));
            chain.addAll(index.localAncestors(pom));
            for (Pom candidate : chain) {
                Optional<XmlElement> def =
                        candidate.project().child("properties").flatMap(p -> p.child(property));
                if (def.isPresent()) {
                    return Optional.of(new ValueSite(candidate, def.get(), Optional.of(property)));
                }
            }
            return Optional.empty();
        }

        /** Writes the overrides of one topmost POM (pluginManagement or build/plugins). */
        private void addOverrides(Pom top, Collection<PluginOverride> list, EditSet set) {
            PomEditor editor = set.of(top);
            Map<List<String>, List<XmlSnippet>> additions = new LinkedHashMap<>();
            for (PluginOverride o : list) {
                List<String> path =
                        o.buildPlugins()
                                ? List.of("build", "plugins")
                                : List.of("build", "pluginManagement", "plugins");
                Optional<XmlElement> existing = PomSections.pluginIn(top, path, o.key());
                if (existing.isPresent() && existing.get().child("version").isPresent()) {
                    continue;
                }
                if (existing.isPresent()) {
                    Position afterArtifact =
                            existing.get()
                                    .child("artifactId")
                                    .map(Position::after)
                                    .orElse(Position.last());
                    XmlEdit.insertChild(
                            editor.edits(),
                            existing.get(),
                            XmlSnippet.text("version", o.version()),
                            afterArtifact);
                } else {
                    additions
                            .computeIfAbsent(path, k -> new ArrayList<>())
                            .add(
                                    PomSections.pluginSnippet(
                                            o.groupId(), o.artifactId(), o.version()));
                }
                editor.note(
                        o.key()
                                + ": version inherited from "
                                + o.origin()
                                + " is too old for Maven 4; pinned "
                                + o.version()
                                + " in "
                                + String.join("/", path)
                                + " ("
                                + o.reason()
                                + ")");
                editor.key("plugin:" + o.key());
                editor.key("pluginManagement:" + o.key());
            }
            if (!additions.isEmpty()) {
                PomSections.addChildren(editor, top.project(), additions);
            }
        }

        private static boolean hasLocalVersion(PomIndex index, Pom pom, String key) {
            List<Pom> chain = new ArrayList<>(List.of(pom));
            chain.addAll(index.localAncestors(pom));
            return chain.stream()
                    .anyMatch(p ->
                            p.plugins().stream()
                                    .anyMatch(pl ->
                                            pl.key().equals(key)
                                                    && pl.versionElement().isPresent()));
        }

        /**
         * Returns plugins of an external POM's project-level build (plugins and optionally
         * management).
         */
        static List<PluginRef> externalBuildPlugins(ExternalPom ext) {
            return externalPlugins(ext, /* includeManagement= */ false);
        }

        /** Returns plugins of an external POM's build/plugins and build/pluginManagement. */
        static List<PluginRef> externalDeclarations(ExternalPom ext) {
            return externalPlugins(ext, /* includeManagement= */ true);
        }

        private static List<PluginRef> externalPlugins(ExternalPom ext, boolean includeManagement) {
            List<PluginRef> result = new ArrayList<>();
            XmlElement project = ext.doc().root();
            project.child("build", "plugins")
                    .ifPresent(c ->
                            c.children("plugin")
                                    .forEach(p -> PluginRef.of(p).ifPresent(result::add)));
            if (includeManagement) {
                project.child("build", "pluginManagement", "plugins")
                        .ifPresent(c ->
                                c.children("plugin")
                                        .forEach(p -> PluginRef.of(p).ifPresent(result::add)));
            }
            return result;
        }

        private boolean isExempt(PomIndex index, Pom pom, PluginRef plugin) {
            if ("maven-shade-plugin".equals(plugin.artifactId())) {
                return !customTransformers(plugin.element()).isEmpty();
            }
            if ("quarkus-maven-plugin".equals(plugin.artifactId())) {
                return quarkusPlatformMajor(index, pom).map(m -> m < 3).orElse(true);
            }
            return false;
        }

        /** Returns non-standard shade ResourceTransformer classes configured on the plugin. */
        static List<String> customTransformers(XmlElement plugin) {
            List<String> result = new ArrayList<>();
            for (XmlElement config : PomSections.configurations(plugin)) {
                config.child("transformers")
                        .ifPresent(t ->
                                t.children("transformer")
                                        .forEach(tr ->
                                                tr.attribute("implementation")
                                                        .map(XmlAttribute::value)
                                                        .filter(v ->
                                                                !v.startsWith(
                                                                        SHADE_RESOURCE_PACKAGE))
                                                        .ifPresent(result::add)));
            }
            return result;
        }

        /**
         * Returns the major version of an imported Quarkus platform BOM, if the POM imports one.
         */
        static Optional<Integer> quarkusPlatformMajor(PomIndex index, Pom pom) {
            List<Pom> chain = new ArrayList<>(List.of(pom));
            chain.addAll(index.localAncestors(pom));
            for (Pom p : chain) {
                PropertyResolver props = index.properties(p);
                for (XmlElement dep : quarkusBomImports(p)) {
                    int major =
                            MavenVersion.parse(props.resolve(dep.childText("version").orElse("")))
                                    .major();
                    if (major >= 0) {
                        return Optional.of(major);
                    }
                }
            }
            return Optional.empty();
        }

        private static List<XmlElement> quarkusBomImports(Pom pom) {
            List<XmlElement> result = new ArrayList<>();
            for (XmlElement container : pom.dependencyContainers()) {
                for (XmlElement dep : container.children("dependency")) {
                    String group = dep.childText("groupId").orElse("");
                    boolean quarkus =
                            "io.quarkus".equals(group) || "io.quarkus.platform".equals(group);
                    if (quarkus && "import".equals(dep.childText("scope").orElse(""))) {
                        result.add(dep);
                    }
                }
            }
            return result;
        }

        @Override
        public List<Finding> detect(ProjectState state) {
            List<Finding> findings = new ArrayList<>();
            PomIndex index = state.poms();
            for (Pom pom : index.all()) {
                PropertyResolver props = index.properties(pom);
                for (PluginRef plugin : pom.plugins()) {
                    notUpgraded(index, pom, props, plugin).ifPresent(findings::add);
                }
                index.missingExternalParent(pom)
                        .ifPresent(missing ->
                                findings.add(
                                        warning(
                                                pom.path(),
                                                "external parent "
                                                        + missing
                                                        + " is not in the local repository; plugin"
                                                        + " versions inherited from it were not"
                                                        + " checked. Build once with Maven 3 (to"
                                                        + " download it) and run the script again,"
                                                        + " or use --verify.")));
            }
            return new ArrayList<>(new LinkedHashSet<>(findings));
        }

        /** Reports a plugin that needs an upgrade the rule could not make. */
        private Optional<Finding> notUpgraded(
                PomIndex index, Pom pom, PropertyResolver props, PluginRef plugin) {
            Optional<PluginUpgrade> upgrade = PluginCatalog.upgradeFor(plugin.key());
            if (upgrade.isEmpty() || plugin.version().isEmpty()) {
                return Optional.empty();
            }
            String current = props.resolve(plugin.version().get());
            if (upgrade.get().upgradeFor(current).isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(
                    warning(
                            pom.path(),
                            plugin.key()
                                    + ":"
                                    + current
                                    + " needs at least "
                                    + upgrade.get().minVersion()
                                    + " for Maven 4 ("
                                    + upgrade.get().reason()
                                    + "), but was not upgraded because "
                                    + whyNotUpgraded(index, pom, plugin)));
        }

        private String whyNotUpgraded(PomIndex index, Pom pom, PluginRef plugin) {
            if (!isExempt(index, pom, plugin)) {
                return "its version '"
                        + plugin.version().orElse("")
                        + "' is not defined in the project"
                        + " (property outside the project or complex expression)";
            }
            if ("maven-shade-plugin".equals(plugin.artifactId())) {
                return "it uses custom resource transformers "
                        + customTransformers(plugin.element())
                        + " that may break with newer versions";
            }
            return "the Quarkus platform version is unknown or older than 3; upgrade the platform"
                    + " first";
        }
    }

    /** Replaces the abandoned org.scala-tools:maven-scala-plugin by scala-maven-plugin. */
    static final class ScalaPluginMigrationRule extends PerPomRule {
        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "scala-plugin-migration",
                    "Replace org.scala-tools:maven-scala-plugin by"
                            + " net.alchim31.maven:scala-maven-plugin 4.9.5",
                    Category.REQUIRED,
                    "The old plugin (unmaintained since 2011) calls add() on immutable lists"
                        + " returned by the Maven 4 API. scala-maven-plugin is its maintained"
                        + " successor with the same goals; 4.9.5 is the first version that works"
                        + " with Maven 4.",
                    List.of(Src.MVNUP + "PluginUpgradeStrategy.java (PLUGIN_MIGRATIONS)"));
        }

        @Override
        void edit(ProjectState state, Pom pom, PomEditor editor) {
            for (PluginRef plugin : pom.plugins()) {
                if (!"org.scala-tools:maven-scala-plugin".equals(plugin.key())) {
                    continue;
                }
                XmlElement el = plugin.element();
                el.child("groupId")
                        .ifPresent(g ->
                                editor.setText(
                                        g,
                                        "net.alchim31.maven",
                                        "groupId org.scala-tools -> net.alchim31.maven"));
                el.child("artifactId")
                        .ifPresent(a ->
                                editor.setText(
                                        a,
                                        "scala-maven-plugin",
                                        "artifactId maven-scala-plugin -> scala-maven-plugin"));
                Optional<XmlElement> version = el.child("version");
                if (version.isPresent()) {
                    editor.setText(
                            version.get(),
                            "4.9.5",
                            "version " + version.get().text() + " -> 4.9.5");
                } else {
                    XmlEdit.insertChild(
                            editor.edits(),
                            el,
                            XmlSnippet.text("version", "4.9.5"),
                            el.child("artifactId").map(Position::after).orElse(Position.last()));
                }
                editor.key("plugin:org.scala-tools:maven-scala-plugin");
                editor.key("plugin:net.alchim31.maven:scala-maven-plugin");
            }
        }
    }

    /** Raises plugin dependencies that break under Maven 4 (extra-enforcer-rules). */
    static final class PluginDependencyVersionsRule implements Rule {
        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "plugin-dependency-versions",
                    "Upgrade plugin dependencies that fail with Maven 4 (extra-enforcer-rules >="
                            + " 1.4)",
                    Category.REQUIRED,
                    "extra-enforcer-rules before 1.4 use a DependencyGraphBuilder API that Maven 4"
                            + " no longer provides.",
                    List.of(Src.MVNUP + "PluginUpgradeStrategy.java (PLUGIN_DEPENDENCY_UPGRADES)"));
        }

        @Override
        public List<Change> apply(ProjectState state) {
            PomIndex index = state.poms();
            EditSet set = new EditSet();
            for (Pom pom : index.all()) {
                PropertyResolver props = index.properties(pom);
                for (PluginRef plugin : pom.plugins()) {
                    for (XmlElement dependency : pluginDependencies(plugin)) {
                        upgrade(index, pom, props, plugin, dependency, set);
                    }
                }
            }
            return set.changes(info().title());
        }

        private static List<XmlElement> pluginDependencies(PluginRef plugin) {
            return plugin.element()
                    .child("dependencies")
                    .map(d -> d.children("dependency"))
                    .orElse(List.of());
        }

        /** Raises one plugin dependency's version where it is defined, if the catalog says so. */
        private static void upgrade(
                PomIndex index,
                Pom pom,
                PropertyResolver props,
                PluginRef plugin,
                XmlElement dependency,
                EditSet set) {
            String key =
                    dependency.childText("groupId").orElse("")
                            + ":"
                            + dependency.childText("artifactId").orElse("");
            Optional<PluginUpgrade> upgrade =
                    PluginCatalog.DEPENDENCY_UPGRADES.stream()
                            .filter(u -> u.key().equals(key))
                            .findFirst();
            Optional<XmlElement> version = dependency.child("version");
            if (upgrade.isEmpty() || version.isEmpty()) {
                return;
            }
            Optional<String> target = upgrade.get().upgradeFor(props.resolve(version.get().text()));
            Optional<ValueSite> site = ValueSite.of(index, pom, version.get());
            if (target.isEmpty() || site.isEmpty()) {
                return;
            }
            PomEditor editor = set.of(site.get().pom());
            String detail =
                    key
                            + " (dependency of "
                            + plugin.artifactId()
                            + "): "
                            + site.get().describe()
                            + " -> "
                            + target.get()
                            + " ("
                            + upgrade.get().reason()
                            + ")";
            editor.setText(site.get().element(), target.get(), detail);
            editor.key("plugin:" + plugin.key());
        }
    }

    /** Adds the standalone Nashorn engine to maven-antrun-plugin when it runs JavaScript. */
    static final class AntrunNashornRule extends PerPomRule {
        private static final Pattern JS =
                Pattern.compile(
                        "(?i)<(script|scriptdef)\\b[^>]*\\blanguage\\s*=\\s*"
                                + "[\"'](javascript|js|ecmascript|nashorn)[\"']");

        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "antrun-nashorn",
                    "Add org.openjdk.nashorn:nashorn-core 15.7 to maven-antrun-plugin executions"
                            + " that run JavaScript",
                    Category.REQUIRED,
                    "Maven 4 needs Java 17, which no longer ships the Nashorn JavaScript engine"
                        + " (removed in JDK 15), so Ant <script language=\"javascript\"> fails with"
                        + " 'Unable to create javax script engine for javascript'. The standalone"
                        + " OpenJDK Nashorn registers itself through ServiceLoader; adding it as a"
                        + " plugin dependency restores the scripts without changing them.",
                    List.of(
                            Src.MVNUP + "NashornCompatibilityStrategy.java",
                            "https://github.com/apache/maven/issues/12988",
                            "https://openjdk.org/jeps/372"));
        }

        @Override
        void edit(ProjectState state, Pom pom, PomEditor editor) {
            for (PluginRef plugin : pom.plugins()) {
                if (!"maven-antrun-plugin".equals(plugin.artifactId())) {
                    continue;
                }
                boolean usesJs =
                        PomSections.configurations(plugin.element()).stream()
                                .anyMatch(c -> JS.matcher(c.source()).find());
                boolean hasNashorn =
                        plugin.element()
                                .child("dependencies")
                                .map(d ->
                                        d.children("dependency").stream()
                                                .anyMatch(dep ->
                                                        "nashorn-core"
                                                                .equals(
                                                                        dep.childText("artifactId")
                                                                                .orElse(""))))
                                .orElse(false);
                if (!usesJs || hasNashorn) {
                    continue;
                }
                XmlSnippet dependency =
                        XmlSnippet.of(
                                "dependency",
                                XmlSnippet.text("groupId", "org.openjdk.nashorn"),
                                XmlSnippet.text("artifactId", "nashorn-core"),
                                XmlSnippet.text("version", "15.7"));
                Optional<XmlElement> deps = plugin.element().child("dependencies");
                if (deps.isPresent()) {
                    XmlEdit.insertChild(editor.edits(), deps.get(), dependency, Position.last());
                } else {
                    XmlEdit.insertChild(
                            editor.edits(),
                            plugin.element(),
                            XmlSnippet.of("dependencies", dependency),
                            Position.last());
                }
                editor.note(
                        "maven-antrun-plugin runs JavaScript: added nashorn-core 15.7 as plugin"
                                + " dependency");
                editor.key("plugin:" + plugin.key());
            }
        }
    }

    /** Fixes Automatic-Module-Name values that newer maven-archiver versions reject. */
    static final class AutomaticModuleNameRule extends PerPomRule {
        private static final Set<String> PACKAGING_PLUGINS =
                Set.of(
                        "maven-jar-plugin",
                        "maven-war-plugin",
                        "maven-ejb-plugin",
                        "maven-ear-plugin",
                        "maven-rar-plugin",
                        "maven-shade-plugin");

        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "automatic-module-name",
                    "Make invalid Automatic-Module-Name manifest entries valid (dashes become"
                            + " dots)",
                    Category.REQUIRED,
                    "maven-archiver 3.3.0+ (used by the plugin versions that work with Maven 4,"
                        + " including Maven 4's default maven-jar-plugin) fails the build on an"
                        + " Automatic-Module-Name that is not a valid Java module name. An invalid"
                        + " name could never be used on the module path, so replacing dashes by"
                        + " dots (the JDK's own convention for automatic module names) does not"
                        + " break any working consumer. Note: the manifest value of the built JAR"
                        + " changes.",
                    List.of(
                            Src.MVNUP + "ModuleNameFixStrategy.java",
                            "https://issues.apache.org/jira/browse/MSHARED-773"));
        }

        @Override
        void edit(ProjectState state, Pom pom, PomEditor editor) {
            for (PluginRef plugin : pom.plugins()) {
                if (!PACKAGING_PLUGINS.contains(plugin.artifactId())
                        || !PluginRef.DEFAULT_GROUP.equals(plugin.groupId())) {
                    continue;
                }
                for (XmlElement config : PomSections.configurations(plugin.element())) {
                    Optional<XmlElement> name =
                            config.child("archive", "manifestEntries", "Automatic-Module-Name");
                    if (name.isPresent() && isFixable(name.get().text())) {
                        String value = name.get().text();
                        String fixed = sanitize(value);
                        editor.setText(
                                name.get(),
                                fixed,
                                plugin.artifactId()
                                        + ": Automatic-Module-Name '"
                                        + value
                                        + "' -> '"
                                        + fixed
                                        + "'");
                        editor.key("plugin:" + plugin.key());
                    }
                }
            }
        }

        /** Returns whether a literal module name is invalid but becomes valid when sanitized. */
        private static boolean isFixable(String value) {
            return !value.isEmpty()
                    && !value.contains("${")
                    && !SourceVersion.isName(value)
                    && SourceVersion.isName(sanitize(value));
        }

        /** Replaces dashes by dots and removes empty segments ("a--b-" becomes "a.b"). */
        static String sanitize(String name) {
            return name.replace('-', '.').replaceAll("\\.{2,}", ".").replaceAll("^\\.|\\.$", "");
        }
    }

    /** Excludes binary files found in filtered resource directories from filtering. */
    static final class FilteredBinaryResourcesRule extends PerPomRule {
        private static final List<String> BINARY =
                List.of(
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
                        "ico",
                        "tif",
                        "tiff",
                        "webp",
                        "woff",
                        "woff2",
                        "ttf",
                        "otf",
                        "eot",
                        "jks",
                        "p12",
                        "keystore",
                        "der",
                        "bin");
        private static final Set<String> FILTERING_DEFAULTS =
                Set.of("jpg", "jpeg", "gif", "bmp", "png");

        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "filtered-binary-resources",
                    "Exclude binary files in filtered resource directories from filtering",
                    Category.REQUIRED,
                    "Maven 4 decodes filtered resources strictly as text, so binary files (e.g."
                        + " .xlsx, fonts, keystores) in a directory with"
                        + " <filtering>true</filtering> fail with MalformedInputException; Maven 3"
                        + " copied them with silent corruption. Only extensions actually present in"
                        + " such directories are added to maven-resources-plugin's"
                        + " <nonFilteredFileExtensions> (merged with any existing list).",
                    List.of(
                            Src.MVNUP + "ResourceFilteringStrategy.java",
                            "https://github.com/apache/maven/issues/12455",
                            "https://maven.apache.org/plugins/maven-resources-plugin/examples/binaries-filtering.html"));
        }

        @Override
        void edit(ProjectState state, Pom pom, PomEditor editor) {
            Set<String> found = binaryExtensionsInFilteredResources(state, pom);
            found.removeAll(configuredExtensions(state.poms(), pom));
            found.removeAll(FILTERING_DEFAULTS);
            if (found.isEmpty()) {
                return;
            }
            List<XmlSnippet> entries =
                    found.stream()
                            .map(e -> XmlSnippet.text("nonFilteredFileExtension", e))
                            .toList();
            addExtensions(pom, editor, entries);
            editor.note(
                    "filtered resources contain binary files; excluded extensions "
                            + found
                            + " from filtering");
            editor.key("plugin:" + PluginRef.DEFAULT_GROUP + ":maven-resources-plugin");
            editor.key("pluginManagement:" + PluginRef.DEFAULT_GROUP + ":maven-resources-plugin");
        }

        /** Returns the binary file extensions found in filtered (test) resource directories. */
        private static Set<String> binaryExtensionsInFilteredResources(
                ProjectState state, Pom pom) {
            Set<String> found = new TreeSet<>();
            for (XmlElement base : pom.modelBases()) {
                for (XmlElement resource : filteredResources(base, "resources", "resource")) {
                    String dir = resource.childText("directory").orElse("src/main/resources");
                    found.addAll(binaryExtensionsIn(state, pom, dir));
                }
                for (XmlElement resource :
                        filteredResources(base, "testResources", "testResource")) {
                    String dir = resource.childText("directory").orElse("src/test/resources");
                    found.addAll(binaryExtensionsIn(state, pom, dir));
                }
            }
            return found;
        }

        private static List<XmlElement> filteredResources(
                XmlElement base, String container, String element) {
            return base
                    .child("build", container)
                    .map(c -> c.children(element))
                    .orElse(List.of())
                    .stream()
                    .filter(r -> "true".equals(r.childText("filtering").orElse("")))
                    .toList();
        }

        /**
         * Adds extension entries: into an existing nonFilteredFileExtensions list, else into the
         * configuration of a declared maven-resources-plugin, else into a new pluginManagement
         * entry without version (the version stays whatever Maven or a parent chooses).
         */
        private static void addExtensions(Pom pom, PomEditor editor, List<XmlSnippet> entries) {
            List<PluginRef> plugins = resourcesPlugins(pom);
            Optional<XmlElement> existingList =
                    plugins.stream()
                            .flatMap(p ->
                                    p
                                            .element()
                                            .child("configuration", "nonFilteredFileExtensions")
                                            .stream())
                            .findFirst();
            if (existingList.isPresent()) {
                entries.forEach(e ->
                        XmlEdit.insertChild(
                                editor.edits(), existingList.get(), e, Position.last()));
                return;
            }
            XmlSnippet list = XmlSnippet.of("nonFilteredFileExtensions", entries);
            Optional<XmlElement> plugin = plugins.stream().map(PluginRef::element).findFirst();
            Optional<XmlElement> configuration = plugin.flatMap(p -> p.child("configuration"));
            if (configuration.isPresent()) {
                XmlEdit.insertChild(editor.edits(), configuration.get(), list, Position.last());
            } else if (plugin.isPresent()) {
                XmlEdit.insertChild(
                        editor.edits(),
                        plugin.get(),
                        XmlSnippet.of("configuration", list),
                        Position.last());
            } else {
                XmlSnippet snippet =
                        XmlSnippet.of(
                                "plugin",
                                XmlSnippet.text("groupId", PluginRef.DEFAULT_GROUP),
                                XmlSnippet.text("artifactId", "maven-resources-plugin"),
                                XmlSnippet.of("configuration", list));
                PomSections.addChildren(
                        editor,
                        pom.project(),
                        List.of("build", "pluginManagement", "plugins"),
                        List.of(snippet));
            }
        }

        private static List<PluginRef> resourcesPlugins(Pom pom) {
            return pom.plugins().stream()
                    .filter(p ->
                            "maven-resources-plugin".equals(p.artifactId())
                                    && PluginRef.DEFAULT_GROUP.equals(p.groupId()))
                    .toList();
        }

        private static Set<String> binaryExtensionsIn(
                ProjectState state, Pom pom, String directory) {
            String dir = directory.replace("${project.basedir}/", "").replace("${basedir}/", "");
            Set<String> result = new TreeSet<>();
            if (dir.contains("${")) {
                return result;
            }
            Optional<String> resolved = ProjectPaths.resolve(pom.directory(), dir);
            if (resolved.isEmpty()) {
                return result;
            }
            String prefix = resolved.get().isEmpty() ? "" : resolved.get() + "/";
            for (String path : state.paths()) {
                if (path.startsWith(prefix) && path.contains(".")) {
                    String ext = path.substring(path.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
                    if (BINARY.contains(ext)) {
                        result.add(ext);
                    }
                }
            }
            return result;
        }

        private static Set<String> configuredExtensions(PomIndex index, Pom pom) {
            Set<String> result = new TreeSet<>();
            List<Pom> chain = new ArrayList<>(List.of(pom));
            chain.addAll(index.localAncestors(pom));
            for (Pom p : chain) {
                for (PluginRef plugin : resourcesPlugins(p)) {
                    for (XmlElement config : PomSections.configurations(plugin.element())) {
                        config.child("nonFilteredFileExtensions")
                                .ifPresent(l ->
                                        l.children()
                                                .forEach(e ->
                                                        result.add(
                                                                e.text()
                                                                        .toLowerCase(
                                                                                Locale.ROOT))));
                    }
                }
            }
            return result;
        }
    }

    /** Removes flatten-maven-plugin when it only resolves CI-friendly versions. */
    static final class FlattenPluginRule implements Rule {
        private static final Set<String> CI_ONLY_MODES = Set.of("resolveCiFriendliesOnly");
        private static final Set<String> FLATTEN_GOALS = Set.of("flatten", "clean");
        private static final Set<String> PLUGIN_CHILDREN =
                Set.of(
                        "groupId",
                        "artifactId",
                        "version",
                        "configuration",
                        "executions",
                        "inherited");

        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "flatten-ci-friendly",
                    "Remove flatten-maven-plugin when it only resolves CI-friendly versions",
                    Category.CLEANUP,
                    "Maven 4 fully supports CI-friendly versions (${revision}, ${sha1},"
                        + " ${changelist}): the consumer POM it installs and deploys has them"
                        + " resolved, so a flatten-maven-plugin configured with"
                        + " flattenMode=resolveCiFriendliesOnly (and optionally updatePomFile) is"
                        + " unnecessary. Any other flatten configuration changes the published POM"
                        + " in other ways and is kept. A property used only for the plugin's"
                        + " version is removed with it.",
                    List.of(
                            Src.GUIDE + "#CI-friendly_variables_without_flatten-maven-plugin",
                            Src.WHATS_NEW + "#Full_support_of_CI-friendly_variables",
                            "https://www.mojohaus.org/flatten-maven-plugin/flatten-mojo.html#flattenMode"));
        }

        @Override
        public List<Change> apply(ProjectState state) {
            PomIndex index = state.poms();
            EditSet set = new EditSet();
            for (Pom pom : index.all()) {
                for (PluginRef plugin : pom.plugins()) {
                    if (!"org.codehaus.mojo:flatten-maven-plugin".equals(plugin.key())
                            || !isCiOnly(plugin.element())) {
                        continue;
                    }
                    PomEditor editor = set.of(pom);
                    PomSections.removeWithEmptyContainers(
                            editor,
                            plugin.element(),
                            "removed flatten-maven-plugin ("
                                    + (plugin.managed() ? "pluginManagement" : "plugins")
                                    + "): it only resolved CI-friendly versions, which Maven 4 does"
                                    + " itself");
                    editor.key("plugin:" + plugin.key());
                    editor.key("pluginManagement:" + plugin.key());
                    plugin.version()
                            .flatMap(PropertyResolver::singleExpression)
                            .ifPresent(property ->
                                    removeUnusedProperty(state, index, pom, plugin, property, set));
                }
            }
            return set.changes(info().title());
        }

        /**
         * Returns whether a flatten-maven-plugin declaration only resolves CI-friendly versions:
         * flattenMode resolveCiFriendliesOnly, optionally updatePomFile=true, flatten/clean goals
         * and no other plugin elements.
         */
        private static boolean isCiOnly(XmlElement plugin) {
            List<XmlElement> configs = PomSections.configurations(plugin);
            boolean modeOk = false;
            for (XmlElement config : configs) {
                modeOk |=
                        config.childText("flattenMode").map(CI_ONLY_MODES::contains).orElse(false);
                for (XmlElement option : config.children()) {
                    if (!isCiOnlyOption(option)) {
                        return false;
                    }
                }
            }
            for (XmlElement goal : goals(plugin)) {
                if (!FLATTEN_GOALS.contains(goal.text())) {
                    return false;
                }
            }
            boolean onlyKnownChildren =
                    plugin.children().stream().allMatch(c -> PLUGIN_CHILDREN.contains(c.name()));
            return modeOk && onlyKnownChildren;
        }

        private static boolean isCiOnlyOption(XmlElement option) {
            boolean ciMode =
                    "flattenMode".equals(option.name()) && CI_ONLY_MODES.contains(option.text());
            boolean updatePom =
                    "updatePomFile".equals(option.name()) && "true".equals(option.text());
            return ciMode || updatePom;
        }

        private static List<XmlElement> goals(XmlElement plugin) {
            List<XmlElement> goals = new ArrayList<>();
            for (XmlElement execution :
                    plugin.child("executions")
                            .map(e -> e.children("execution"))
                            .orElse(List.of())) {
                execution.child("goals").ifPresent(g -> goals.addAll(g.children("goal")));
            }
            return goals;
        }

        private static void removeUnusedProperty(
                ProjectState state,
                PomIndex index,
                Pom pom,
                PluginRef plugin,
                String property,
                EditSet set) {
            String expression = "${" + property + "}";
            long uses =
                    state.files().entrySet().stream()
                            .filter(e ->
                                    index.contains(e.getKey()) || e.getKey().startsWith(".mvn/"))
                            .mapToLong(e -> occurrences(e.getValue().text(), expression))
                            .sum();
            if (uses > 1) {
                return;
            }
            Optional<ValueSite> site =
                    ValueSite.of(index, pom, plugin.versionElement().orElseThrow());
            site.filter(s -> s.property().isPresent())
                    .ifPresent(s -> {
                        PomEditor editor = set.of(s.pom());
                        editor.remove(
                                s.element(),
                                "removed property "
                                        + property
                                        + " (only used for flatten-maven-plugin)");
                        editor.key("property:" + property);
                    });
        }

        private static long occurrences(String text, String needle) {
            long count = 0;
            for (int i = text.indexOf(needle);
                    i >= 0;
                    i = text.indexOf(needle, i + needle.length())) {
                count++;
            }
            return count;
        }
    }

    /** Raises a compilation target the required build JDK can no longer compile for. */
    static final class CompilerLevelFloorRule implements Rule {
        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "compiler-level-floor",
                    "Raise --source/--target/--release values the required build JDK no longer"
                            + " supports",
                    Category.REQUIRED,
                    "Maven 4 runs on Java 17+, whose javac rejects source/target levels below 7"
                        + " (JEP 182 retirement; JDK 21+ rejects below 8). Maven 4.0.0-rc-7 itself"
                        + " reports a clear error for such levels. The level is raised to the"
                        + " lowest value the required build JDK accepts, nothing else is changed."
                        + " Skipped when maven-toolchains-plugin selects a separate compiler JDK.",
                    List.of(
                            "https://openjdk.org/jeps/182",
                            "Maven 4.0.0-rc-7 source:"
                                + " impl/maven-impl/src/main/java/org/apache/maven/impl/JdkSourceLevelSupport.java",
                            Src.RELEASE_NOTES + " (#12922)"));
        }

        @Override
        public List<Change> apply(ProjectState state) {
            JavaRequirement java = state.java();
            if (java.toolchains()) {
                return List.of();
            }
            PomIndex index = state.poms();
            EditSet set = new EditSet();
            for (Pom pom : index.all()) {
                PropertyResolver props = index.properties(pom);
                for (CompileLevel level : CompileLevel.find(pom)) {
                    Optional<Integer> feature = JavaVersions.feature(props.resolve(level.value()));
                    Optional<ValueSite> site = ValueSite.of(index, pom, level.element());
                    if (feature.isEmpty()
                            || feature.get() >= java.minimumSourceLevel()
                            || site.isEmpty()) {
                        continue;
                    }
                    String newValue =
                            JavaVersions.formatLike(
                                    site.get().element().text(), java.minimumSourceLevel());
                    PomEditor editor = set.of(site.get().pom());
                    editor.setText(
                            site.get().element(),
                            newValue,
                            level.description()
                                    + " "
                                    + site.get().element().text()
                                    + " -> "
                                    + newValue
                                    + " (lowest level JDK "
                                    + java.buildJdk()
                                    + " supports)");
                    editor.key("plugin:" + PluginRef.DEFAULT_GROUP + ":maven-compiler-plugin");
                    site.get().property().ifPresent(p -> editor.key("property:" + p));
                    if (site.get()
                            .element()
                            .parent()
                            .map(p -> "properties".equals(p.name()))
                            .orElse(false)) {
                        editor.key("property:" + site.get().element().name());
                    }
                }
            }
            return set.changes(info().title());
        }
    }

    /** Lets the Enforcer's requireMavenVersion rule accept the target Maven version. */
    static final class EnforcerMavenVersionRule extends PerPomRule {
        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "enforcer-require-maven-version",
                    "Update Enforcer requireMavenVersion ranges that exclude Maven "
                            + Target.MAVEN_VERSION,
                    Category.REQUIRED,
                    "A range such as [3.8.8,4) makes the Enforcer fail the build on Maven 4. Ranges"
                        + " that exclude the target version are replaced by the target version"
                        + " itself (Enforcer semantics: 'at least'), which also documents that the"
                        + " migrated build needs Maven 4. Note that 4.0.0-rc-7 is lower than 4.0.0,"
                        + " so a range starting at 4.0.0 also excludes it.",
                    List.of(
                            Src.MVNUP + "EnforcerVersionRangeStrategy.java",
                            Src.GUIDE + "#Install_and_use_Maven_4",
                            "https://maven.apache.org/enforcer/enforcer-rules/requireMavenVersion.html"));
        }

        @Override
        void edit(ProjectState state, Pom pom, PomEditor editor) {
            PropertyResolver props = state.poms().properties(pom);
            for (XmlElement version : EnforcerRules.versions(pom, "requireMavenVersion")) {
                Optional<VersionRange> range = VersionRange.parse(props.resolve(version.text()));
                Optional<ValueSite> site = ValueSite.of(state.poms(), pom, version);
                if (range.isPresent()
                        && site.isPresent()
                        && site.get().pom().equals(pom)
                        && excludesTarget(range.get())) {
                    editor.setText(
                            site.get().element(),
                            Target.MAVEN_VERSION,
                            "requireMavenVersion "
                                    + site.get().element().text()
                                    + " -> "
                                    + Target.MAVEN_VERSION);
                    editor.key("plugin:" + PluginRef.DEFAULT_GROUP + ":maven-enforcer-plugin");
                }
            }
        }

        /**
         * Returns whether a requireMavenVersion range rejects the target: either the target itself
         * or its release form (4.0.0-rc-7 sorts below 4.0.0, so "[3.6.3,4)" admits the RC only
         * through a qualifier-ordering quirk and would reject the GA release).
         */
        static boolean excludesTarget(VersionRange range) {
            String release = Target.MAVEN_VERSION.replaceAll("-.*$", "");
            return !range.contains(MavenVersion.parse(Target.MAVEN_VERSION))
                    || !range.contains(MavenVersion.parse(release));
        }
    }

    /** Writes the required build JDK into an existing Enforcer requireJavaVersion rule. */
    static final class EnforcerJavaVersionRule extends PerPomRule {
        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "enforcer-require-java-version",
                    "Raise existing Enforcer requireJavaVersion rules to the required build JDK",
                    Category.MODERNIZATION,
                    "The minimum JDK that can run the migrated build (Maven 4 needs 17; plugins and"
                        + " the compile release may need more, see the Java section of the report)"
                        + " is recorded where the project already declares a minimum. Values that"
                        + " are already high enough are kept; ranges with an upper bound below the"
                        + " requirement are reported instead.",
                    List.of(
                            Src.HISTORY,
                            "https://maven.apache.org/enforcer/enforcer-rules/requireJavaVersion.html"));
        }

        @Override
        void edit(ProjectState state, Pom pom, PomEditor editor) {
            int required = state.java().buildJdk();
            PropertyResolver props = state.poms().properties(pom);
            for (XmlElement version : EnforcerRules.versions(pom, "requireJavaVersion")) {
                Optional<ValueSite> site =
                        ValueSite.of(state.poms(), pom, version).filter(s -> s.pom().equals(pom));
                Optional<VersionRange> range = VersionRange.parse(props.resolve(version.text()));
                if (site.isPresent() && range.isPresent() && needsRaise(range.get(), required)) {
                    String old = site.get().element().text();
                    String newValue =
                            isRange(old) ? "[" + required + ",)" : Integer.toString(required);
                    editor.setText(
                            site.get().element(),
                            newValue,
                            "requireJavaVersion "
                                    + old
                                    + " -> "
                                    + newValue
                                    + " (minimum JDK to run the build)");
                    editor.key("plugin:" + PluginRef.DEFAULT_GROUP + ":maven-enforcer-plugin");
                }
            }
        }

        /**
         * Returns whether a requireJavaVersion range is open-ended upwards but starts below the
         * requirement. Ranges with an upper bound are left alone (and reported by detect when they
         * exclude the requirement).
         */
        private static boolean needsRaise(VersionRange range, int required) {
            boolean openEnded = range.contains(MavenVersion.parse("999"));
            int lower =
                    range.lowestLowerBound()
                            .flatMap(l -> JavaVersions.feature(l.toString()))
                            .orElse(0);
            return openEnded && lower < required;
        }

        private static boolean isRange(String value) {
            String v = value.trim();
            return v.startsWith("[") || v.startsWith("(");
        }

        @Override
        public List<Finding> detect(ProjectState state) {
            List<Finding> findings = new ArrayList<>();
            int required = state.java().buildJdk();
            for (Pom pom : state.poms().all()) {
                PropertyResolver props = state.poms().properties(pom);
                for (XmlElement version : EnforcerRules.versions(pom, "requireJavaVersion")) {
                    Optional<VersionRange> range =
                            VersionRange.parse(props.resolve(version.text()));
                    if (range.isPresent()
                            && !range.get()
                                    .contains(MavenVersion.parse(Integer.toString(required)))) {
                        findings.add(
                                new Finding(
                                        info().id(),
                                        Severity.WARNING,
                                        pom.path(),
                                        "requireJavaVersion '"
                                                + version.text()
                                                + "' excludes Java "
                                                + required
                                                + ", the minimum JDK to run the migrated build;"
                                                + " adjust it manually"));
                    }
                }
            }
            return findings;
        }
    }

    /** Finds Enforcer rule versions in a POM. */
    static final class EnforcerRules {
        private EnforcerRules() {}

        /**
         * Returns the {@code <version>} elements of the named Enforcer rule in all configurations.
         */
        static List<XmlElement> versions(Pom pom, String ruleName) {
            List<XmlElement> result = new ArrayList<>();
            for (PluginRef plugin : pom.plugins()) {
                if (!"maven-enforcer-plugin".equals(plugin.artifactId())) {
                    continue;
                }
                for (XmlElement config : PomSections.configurations(plugin.element())) {
                    config.child("rules")
                            .ifPresent(rules ->
                                    rules.children(ruleName)
                                            .forEach(r ->
                                                    r.child("version").ifPresent(result::add)));
                }
            }
            return result;
        }
    }

    // =============================================================================================
    // 4d. RULES - .mvn configuration, wrapper, CI files, detections
    // =============================================================================================

    /** Removes or renames command-line options in .mvn/maven.config that Maven 4 dropped. */
    static final class MavenConfigOptionsRule implements Rule {
        private static final Set<String> REMOVED =
                Set.of(
                        "-npr",
                        "--no-plugin-registry",
                        "-cpu",
                        "--check-plugin-updates",
                        "-up",
                        "--update-plugins",
                        "-npu",
                        "--no-plugin-updates",
                        "-llr",
                        "--legacy-local-repository");
        private static final Map<String, String> RENAMED =
                Map.of(
                        "-gs",
                        "-is",
                        "--global-settings",
                        "--install-settings",
                        "-gt",
                        "-it",
                        "--global-toolchains",
                        "--install-toolchains");
        private static final Set<String> MOVED_TO_MVNENC =
                Set.of("-emp", "--encrypt-master-password", "-ep", "--encrypt-password");

        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "maven-config-options",
                    "Remove or rename .mvn/maven.config options that Maven 4 dropped",
                    Category.REQUIRED,
                    "Maven 4's command line no longer knows the no-op options -npr, -cpu, -up, -npu"
                        + " and -llr (deprecated no-ops in Maven 3; '-up' now even starts mvnup),"
                        + " so they fail with 'Unrecognized option'; removing them keeps the"
                        + " behaviour. -gs/-gt are deprecated in favour of -is/-it (same meaning)."
                        + " Password encryption options moved to the separate mvnenc tool and are"
                        + " reported. Each line of maven.config is one argument, so the file is"
                        + " edited line by line.",
                    List.of(
                            "Maven 4.0.0-rc-7 source:"
                                + " impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/CommonsCliOptions.java"
                                + " and mvn/CommonsCliMavenOptions.java",
                            "Maven 4.0.0-rc-7 source:"
                                + " impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/mvn/MavenParser.java"
                                + " (parseMavenConfigOptions)",
                            "https://maven.apache.org/guides/mini/guide-encryption-4.html"));
        }

        @Override
        public List<Change> apply(ProjectState state) {
            Optional<FileContent> file = state.file(MavenConfig.PATH);
            if (file.isEmpty()) {
                return List.of();
            }
            List<String> details = new ArrayList<>();
            StringBuilder out = new StringBuilder();
            for (String line : file.get().text().split("(?<=\n)", -1)) {
                String body = line.replaceAll("\r?\n$", "");
                String argument = body.strip();
                if (REMOVED.contains(argument)) {
                    details.add("removed option " + argument);
                } else {
                    out.append(rename(body, argument, details))
                            .append(line.substring(body.length()));
                }
            }
            String newText = out.toString();
            if (newText.equals(file.get().text())) {
                return List.of();
            }
            return List.of(
                    Change.of(
                            MavenConfig.PATH,
                            file.get().withText(newText),
                            info().title(),
                            details));
        }

        /** Renames a deprecated option, also in the "--long-option=value" form. */
        private static String rename(String body, String argument, List<String> details) {
            for (Map.Entry<String, String> e : RENAMED.entrySet()) {
                boolean exact = argument.equals(e.getKey());
                boolean withValue =
                        e.getKey().startsWith("--") && argument.startsWith(e.getKey() + "=");
                if (exact || withValue) {
                    details.add("renamed option " + e.getKey() + " -> " + e.getValue());
                    int at = body.indexOf(e.getKey());
                    return body.substring(0, at)
                            + e.getValue()
                            + body.substring(at + e.getKey().length());
                }
            }
            return body;
        }

        @Override
        public List<Finding> detect(ProjectState state) {
            return MavenConfig.arguments(state.text(MavenConfig.PATH).orElse("")).stream()
                    .filter(MOVED_TO_MVNENC::contains)
                    .map(t ->
                            new Finding(
                                    info().id(),
                                    Severity.WARNING,
                                    MavenConfig.PATH,
                                    "option "
                                            + t
                                            + " was removed in Maven 4; encrypt passwords with the"
                                            + " separate 'mvnenc' tool instead"))
                    .toList();
        }
    }

    /** Points the Maven Wrapper at the target Maven and uses the only-script launcher. */
    static final class MavenWrapperRule implements Rule {
        static final String PROPERTIES = ".mvn/wrapper/maven-wrapper.properties";
        private static final Pattern DIST_URL =
                Pattern.compile(
                        "^(.*/org/apache/maven/apache-maven/)([^/]+)(/apache-maven-)([^/]+?)(-bin\\.(?:zip|tar\\.gz))$");
        private static final List<String> OBSOLETE_FILES =
                List.of(
                        ".mvn/wrapper/maven-wrapper.jar",
                        ".mvn/wrapper/MavenWrapperDownloader.java");

        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "maven-wrapper",
                    "Make the Maven Wrapper run Maven "
                            + Target.MAVEN_VERSION
                            + " (only-script launcher "
                            + Target.WRAPPER_VERSION
                            + ")",
                    Category.REQUIRED,
                    "The migrated POMs (model 4.1.0) can only be built by Maven 4, so the wrapper's"
                        + " distributionUrl (and distributionSha256Sum, if present) must point at "
                            + Target.MAVEN_VERSION
                            + ". Jar-based wrapper launchers start Maven through its class-world"
                            + " configuration instead of bin/mvn and broke with Maven 4 betas and"
                            + " RCs (apache/maven#2520); they are replaced by the official "
                            + Target.WRAPPER_VERSION
                            + " only-script launchers, which run the distribution's own bin/mvn. A"
                            + " project without a wrapper gets one (unless --no-wrapper), so every"
                            + " build uses Maven 4 and .mvn marks the root directory.",
                    List.of(
                            Src.GUIDE + "#Install_and_use_Maven_4",
                            "https://maven.apache.org/tools/wrapper/",
                            "https://github.com/apache/maven/issues/2520",
                            "https://repo.maven.apache.org/maven2/org/apache/maven/wrapper/maven-wrapper-distribution/"
                                    + Target.WRAPPER_VERSION
                                    + "/"));
        }

        @Override
        public List<Change> apply(ProjectState state) {
            Optional<FileContent> props = state.file(PROPERTIES);
            boolean hasScripts = state.exists("mvnw") || state.exists("mvnw.cmd");
            if (props.isEmpty() && !hasScripts) {
                return state.addWrapper() ? createWrapper() : List.of();
            }
            if (props.isEmpty()) {
                return List.of();
            }
            List<Change> changes = new ArrayList<>();
            boolean replaceScripts = needsNewLaunchers(state, props.get().text());
            updateProperties(props.get(), replaceScripts).ifPresent(changes::add);
            if (replaceScripts) {
                changes.addAll(scriptChanges(state));
                for (String obsolete : OBSOLETE_FILES) {
                    if (state.exists(obsolete)) {
                        changes.add(
                                Change.delete(
                                        obsolete,
                                        "removed "
                                                + obsolete
                                                + " (not used by the only-script launcher)"));
                    }
                }
            }
            return changes;
        }

        private static boolean needsNewLaunchers(ProjectState state, String properties) {
            boolean onlyScript =
                    properties
                            .lines()
                            .anyMatch(l -> "distributionType=only-script".equals(l.trim()));
            boolean jarPresent = OBSOLETE_FILES.stream().anyMatch(state::exists);
            String version =
                    properties
                            .lines()
                            .map(String::trim)
                            .filter(l -> l.startsWith("wrapperVersion="))
                            .map(l -> l.substring(15).trim())
                            .findFirst()
                            .orElse("0");
            return !onlyScript
                    || jarPresent
                    || MavenVersion.parse(version).isBefore("3.3.0")
                    || !state.exists("mvnw")
                    || !state.exists("mvnw.cmd");
        }

        private Optional<Change> updateProperties(FileContent file, boolean onlyScript) {
            String nl = LineEndings.detect(file.text());
            List<String> lines = new ArrayList<>(List.of(file.text().split("\r?\n", -1)));
            Optional<String> url =
                    PropertyLines.value(lines, "distributionUrl")
                            .flatMap(MavenWrapperRule::targetUrl);
            if (url.isEmpty()) {
                return Optional.empty();
            }
            List<String> details = new ArrayList<>();
            PropertyLines.set(lines, "distributionUrl", url.get(), details);
            if (PropertyLines.value(lines, "distributionSha256Sum").isPresent()) {
                PropertyLines.set(
                        lines, "distributionSha256Sum", Target.MAVEN_DISTRIBUTION_SHA256, details);
            }
            if (onlyScript) {
                PropertyLines.setOrInsert(
                        lines, "wrapperVersion", Target.WRAPPER_VERSION, 0, details);
                int afterVersion = PropertyLines.indexOf(lines, "wrapperVersion") + 1;
                PropertyLines.setOrInsert(
                        lines, "distributionType", "only-script", afterVersion, details);
                PropertyLines.remove(lines, "wrapperUrl", details);
                PropertyLines.remove(lines, "wrapperSha256Sum", details);
            }
            String newText = String.join(nl, lines);
            if (newText.equals(file.text())) {
                return Optional.empty();
            }
            return Optional.of(
                    Change.of(PROPERTIES, file.withText(newText), info().title(), details));
        }

        /** Returns the distribution URL pointing at the target version, if the URL is standard. */
        static Optional<String> targetUrl(String url) {
            Matcher m = DIST_URL.matcher(url);
            if (!m.matches()) {
                return Optional.empty();
            }
            return Optional.of(
                    m.group(1)
                            + Target.MAVEN_VERSION
                            + m.group(3)
                            + Target.MAVEN_VERSION
                            + m.group(5));
        }

        private List<Change> scriptChanges(ProjectState state) {
            List<Change> changes = new ArrayList<>();
            FileContent mvnw = WrapperScripts.mvnw();
            FileContent mvnwCmd = WrapperScripts.mvnwCmd();
            if (!state.text("mvnw").equals(Optional.of(mvnw.text()))) {
                changes.add(
                        Change.of(
                                "mvnw",
                                mvnw,
                                "mvnw replaced by the Maven Wrapper "
                                        + Target.WRAPPER_VERSION
                                        + " only-script launcher",
                                List.of()));
            }
            if (!state.text("mvnw.cmd").equals(Optional.of(mvnwCmd.text()))) {
                changes.add(
                        Change.of(
                                "mvnw.cmd",
                                mvnwCmd,
                                "mvnw.cmd replaced by the Maven Wrapper "
                                        + Target.WRAPPER_VERSION
                                        + " only-script launcher",
                                List.of()));
            }
            return changes;
        }

        private List<Change> createWrapper() {
            String props =
                    "wrapperVersion="
                            + Target.WRAPPER_VERSION
                            + "\n"
                            + "distributionType=only-script\n"
                            + "distributionUrl=https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/"
                            + Target.MAVEN_VERSION
                            + "/apache-maven-"
                            + Target.MAVEN_VERSION
                            + "-bin.zip\n"
                            + "distributionSha256Sum="
                            + Target.MAVEN_DISTRIBUTION_SHA256
                            + "\n";
            List<Change> changes = new ArrayList<>();
            changes.add(
                    Change.of(
                            PROPERTIES,
                            new FileContent(props, TextFormat.UTF8, /* executable= */ false),
                            "added Maven Wrapper configuration for Maven " + Target.MAVEN_VERSION,
                            List.of()));
            changes.add(
                    Change.of(
                            "mvnw",
                            WrapperScripts.mvnw(),
                            "added Maven Wrapper launcher mvnw",
                            List.of()));
            changes.add(
                    Change.of(
                            "mvnw.cmd",
                            WrapperScripts.mvnwCmd(),
                            "added Maven Wrapper launcher mvnw.cmd",
                            List.of()));
            return changes;
        }

        @Override
        public List<Finding> detect(ProjectState state) {
            List<Finding> findings = new ArrayList<>();
            Optional<String> props = state.text(PROPERTIES);
            if (props.isEmpty() && (state.exists("mvnw") || state.exists("mvnw.cmd"))) {
                findings.add(
                        new Finding(
                                info().id(),
                                Severity.WARNING,
                                "mvnw",
                                "mvnw exists but "
                                        + PROPERTIES
                                        + " does not; the wrapper was not updated"));
            }
            props.flatMap(text -> PropertyLines.value(text.lines().toList(), "distributionUrl"))
                    .filter(url -> targetUrl(url).isEmpty())
                    .ifPresent(url ->
                            findings.add(
                                    new Finding(
                                            info().id(),
                                            Severity.WARNING,
                                            PROPERTIES,
                                            "distributionUrl has a non-standard form and was not"
                                                    + " changed; point it at apache-maven-"
                                                    + Target.MAVEN_VERSION
                                                    + "-bin.zip manually")));
            if (props.isEmpty() && !state.addWrapper()) {
                findings.add(
                        new Finding(
                                info().id(),
                                Severity.INFO,
                                "",
                                "no Maven Wrapper (--no-wrapper): make sure every build uses Maven "
                                        + Target.MAVEN_VERSION));
            }
            return findings;
        }
    }

    /**
     * Edits "key=value" lines of a .properties file in place, keeping comments, order and every
     * line it does not touch. Each edit appends a human-readable detail line.
     */
    static final class PropertyLines {
        private PropertyLines() {}

        /** Returns the index of the line defining {@code key}, or -1. */
        static int indexOf(List<String> lines, String key) {
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                int eq = line.indexOf('=');
                if (eq > 0
                        && !line.stripLeading().startsWith("#")
                        && line.substring(0, eq).trim().equals(key)) {
                    return i;
                }
            }
            return -1;
        }

        /** Returns the trimmed value of {@code key}. */
        static Optional<String> value(List<String> lines, String key) {
            int i = indexOf(lines, key);
            return i < 0
                    ? Optional.empty()
                    : Optional.of(lines.get(i).substring(lines.get(i).indexOf('=') + 1).trim());
        }

        /** Sets the value of an existing key (no-op when absent or equal). */
        static void set(List<String> lines, String key, String value, List<String> details) {
            int i = indexOf(lines, key);
            if (i >= 0 && !value(lines, key).orElse("").equals(value)) {
                details.add(key + " " + value(lines, key).orElse("") + " -> " + value);
                lines.set(i, key + "=" + value);
            }
        }

        /** Sets the value of a key, inserting "key=value" at {@code insertAt} when absent. */
        static void setOrInsert(
                List<String> lines, String key, String value, int insertAt, List<String> details) {
            if (indexOf(lines, key) < 0) {
                lines.add(insertAt, key + "=" + value);
                details.add("added " + key + "=" + value);
            } else {
                set(lines, key, value, details);
            }
        }

        /** Removes the line defining {@code key}. */
        static void remove(List<String> lines, String key, List<String> details) {
            int i = indexOf(lines, key);
            if (i >= 0) {
                lines.remove(i);
                details.add("removed " + key + " (no wrapper jar any more)");
            }
        }
    }

    /** Reports core extensions whose Maven 4 compatibility must be checked by hand. */
    static final class ExtensionsReviewRule implements Rule {
        static final String PATH = ".mvn/extensions.xml";

        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "core-extensions-review",
                    "Report core extensions (.mvn/extensions.xml) for a manual Maven 4"
                            + " compatibility check",
                    Category.DETECTION,
                    "Core extensions hook into Maven internals that changed in Maven 4; the release"
                        + " notes ask users to check extension compatibility with the extension"
                        + " developers. There is no authoritative compatibility list, so they are"
                        + " reported rather than changed.",
                    List.of(Src.RELEASE_NOTES + " (Upgrading from Maven 3)"));
        }

        @Override
        public List<Finding> detect(ProjectState state) {
            Optional<String> text = state.text(PATH);
            if (text.isEmpty()) {
                return List.of();
            }
            XmlDocument doc = XmlDocument.parse(text.get(), PATH);
            List<Finding> findings = new ArrayList<>();
            for (XmlElement ext : doc.root().children("extension")) {
                findings.add(
                        new Finding(
                                info().id(),
                                Severity.WARNING,
                                PATH,
                                "core extension "
                                        + ext.childText("groupId").orElse("?")
                                        + ":"
                                        + ext.childText("artifactId").orElse("?")
                                        + ":"
                                        + ext.childText("version").orElse("?")
                                        + " - check that this version supports Maven "
                                        + Target.MAVEN_VERSION));
            }
            return findings;
        }
    }

    /** Raises the Java version of GitHub Actions setup steps that run the Maven build. */
    static final class CiJavaVersionRule implements Rule {
        private static final Pattern JAVA_VERSION =
                Pattern.compile(
                        "^(\\s*(?:-\\s+)?java-version:\\s*)(['\"]?)"
                                + "(\\d+(?:\\.\\d+)?)(['\"]?)(\\s*(?:#.*)?)$");
        private static final Pattern JAVA_MATRIX =
                Pattern.compile("(?m)^\\s*(java|jdk|java-version)\\s*:\\s*\\[");
        private static final Pattern RUNS_MAVEN =
                Pattern.compile("(?m)(^|[\\s;&|(])(\\./)?(mvnw|mvn)(\\.cmd)?(\\s|$)");

        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "ci-java-version",
                    "Raise java-version in GitHub Actions workflows that run Maven to the required"
                            + " build JDK",
                    Category.ERROR_FIX,
                    "Maven 4 refuses to start on Java < 17 ('Error: Apache Maven 4.x requires Java"
                        + " 17 or newer to run.'), and plugins or the compile release may need"
                        + " more. A literal java-version below the requirement in a workflow that"
                        + " invokes mvn/mvnw is raised to the required build JDK; the compile"
                        + " target of the project is unaffected. Matrix definitions are reported,"
                        + " not changed.",
                    List.of(
                            "Maven 4.0.0-rc-7 source: apache-maven/src/assembly/maven/bin/mvn (Java"
                                    + " check)",
                            Src.GUIDE + "#Upgrade_build_environment_to_support_Java_17",
                            "https://github.com/actions/setup-java#usage"));
        }

        @Override
        public List<Change> apply(ProjectState state) {
            int required = state.java().buildJdk();
            List<Change> changes = new ArrayList<>();
            for (String path : CiFiles.workflows(state)) {
                FileContent file = state.file(path).orElseThrow();
                List<String> details = new ArrayList<>();
                String text = raiseJavaVersions(file.text(), required, details);
                if (RUNS_MAVEN.matcher(file.text()).find() && !details.isEmpty()) {
                    changes.add(
                            Change.of(path, file.withText(text), info().title(), details)
                                    .preventing(
                                            "'Error: Apache Maven 4.x requires Java 17 or newer to"
                                                    + " run.' (or a plugin/compile-release JDK"
                                                    + " mismatch): the migrated build needs Java "
                                                    + required));
                }
            }
            return changes;
        }

        /** Raises every literal java-version below {@code required}; line endings are kept. */
        private static String raiseJavaVersions(String text, int required, List<String> details) {
            StringBuilder out = new StringBuilder();
            for (String line : text.split("(?<=\n)", -1)) {
                String body = line.replaceAll("\r?\n$", "");
                Matcher m = JAVA_VERSION.matcher(body);
                Optional<Integer> feature =
                        m.matches() ? JavaVersions.feature(m.group(3)) : Optional.empty();
                if (feature.isPresent() && feature.get() < required) {
                    out.append(m.group(1)).append(m.group(2)).append(required).append(m.group(4));
                    out.append(m.group(5)).append(line.substring(body.length()));
                    details.add("java-version " + m.group(3) + " -> " + required);
                } else {
                    out.append(line);
                }
            }
            return out.toString();
        }

        @Override
        public List<Finding> detect(ProjectState state) {
            List<Finding> findings = new ArrayList<>();
            for (String path : CiFiles.workflows(state)) {
                String text = state.text(path).orElse("");
                if (RUNS_MAVEN.matcher(text).find() && JAVA_MATRIX.matcher(text).find()) {
                    findings.add(
                            new Finding(
                                    info().id(),
                                    Severity.WARNING,
                                    path,
                                    "Java version matrix found; make sure every entry that runs the"
                                            + " build is >= "
                                            + state.java().buildJdk()
                                            + " (the compile target can stay lower)"));
                }
            }
            return findings;
        }
    }

    /** Locates CI and environment files. */
    static final class CiFiles {
        /** File names (any directory) of build-environment files that may pin versions. */
        private static final Set<String> ENVIRONMENT_FILE_NAMES =
                Set.of(
                        "Jenkinsfile",
                        ".gitlab-ci.yml",
                        ".travis.yml",
                        "azure-pipelines.yml",
                        "bitbucket-pipelines.yml",
                        ".sdkmanrc",
                        ".java-version",
                        ".tool-versions");

        private CiFiles() {}

        /** Returns GitHub Actions workflow files. */
        static List<String> workflows(ProjectState state) {
            return state.files().keySet().stream()
                    .filter(p ->
                            p.startsWith(".github/workflows/")
                                    && (p.endsWith(".yml") || p.endsWith(".yaml")))
                    .toList();
        }

        /** Returns other build-environment files that may pin Maven or Java versions. */
        static List<String> others(ProjectState state) {
            return state.files().keySet().stream().filter(CiFiles::isEnvironmentFile).toList();
        }

        private static boolean isEnvironmentFile(String path) {
            String name = path.substring(path.lastIndexOf('/') + 1);
            return name.startsWith("Dockerfile")
                    || ENVIRONMENT_FILE_NAMES.contains(name)
                    || ".circleci/config.yml".equals(path);
        }
    }

    /** Reports CI/environment files that build with a system Maven 3 or an old JDK. */
    static final class CiEnvironmentReviewRule implements Rule {
        private static final Pattern SYSTEM_MVN =
                Pattern.compile("(?m)(^|[\\s;&|(\"'])mvn(\\.cmd)?\\s");
        private static final Pattern MAVEN3_IMAGE = Pattern.compile("(?im)\\bmaven:3[.\\w-]*");
        private static final Pattern OLD_JDK =
                Pattern.compile(
                        "(?i)(jdk|java|temurin|openjdk|corretto|zulu)[-:="
                                + " ]?(?:1\\.)?(6|7|8|9|10|11|12|13|14|15|16)\\b");

        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "ci-environment-review",
                    "Report CI and environment files that run a system Maven 3 or an old JDK",
                    Category.DETECTION,
                    "Builds started with a plain 'mvn' use whatever Maven the machine has (Maven 3"
                        + " cannot read model 4.1.0), and container images or SDK pins may provide"
                        + " Java < 17. There is no safe automatic mapping for these files (image"
                        + " tags, tool names), so they are reported. Using ./mvnw makes the Maven"
                        + " version follow the project.",
                    List.of(
                            Src.GUIDE + "#Install_and_use_Maven_4",
                            Src.GUIDE + "#Upgrade_build_environment_to_support_Java_17"));
        }

        @Override
        public List<Finding> detect(ProjectState state) {
            List<Finding> findings = new ArrayList<>();
            List<String> files = new ArrayList<>(CiFiles.workflows(state));
            files.addAll(CiFiles.others(state));
            for (String path : files) {
                String text = state.text(path).orElse("");
                if (SYSTEM_MVN.matcher(text).find()) {
                    findings.add(
                            new Finding(
                                    info().id(),
                                    Severity.WARNING,
                                    path,
                                    "runs 'mvn' (system Maven): use ./mvnw or install Maven "
                                            + Target.MAVEN_VERSION));
                }
                if (MAVEN3_IMAGE.matcher(text).find()) {
                    findings.add(
                            new Finding(
                                    info().id(),
                                    Severity.WARNING,
                                    path,
                                    "uses a Maven 3 container image; switch to a Maven "
                                            + Target.MAVEN_VERSION
                                            + " image or ./mvnw"));
                }
                Matcher jdk = OLD_JDK.matcher(text);
                if (!path.startsWith(".github/workflows/") && jdk.find()) {
                    findings.add(
                            new Finding(
                                    info().id(),
                                    Severity.WARNING,
                                    path,
                                    "seems to select an old JDK ('"
                                            + jdk.group()
                                            + "'); the build needs Java "
                                            + state.java().buildJdk()));
                }
            }
            return findings;
        }
    }

    /** Reports Java sources that use APIs removed from the JDK the build now needs. */
    static final class RemovedJdkApisRule implements Rule {
        private static final Pattern REMOVED_IMPORT =
                Pattern.compile(
                        "(?m)^\\s*import\\s+(static\\s+)?(javax\\.xml\\.bind|javax\\.xml\\.ws|javax\\.jws|javax\\.activation|javax\\.xml\\.soap"
                            + "|javax\\.annotation\\.(PostConstruct|PreDestroy|Generated|Resource|Resources)\\b|org\\.omg\\.|javax\\.rmi\\.CORBA|sun\\.misc\\.BASE64)[\\w.*]*");
        private static final List<String> PROVIDERS =
                List.of(
                        "jaxb",
                        "jaxws",
                        "jax-ws",
                        "activation",
                        "annotation-api",
                        "saaj",
                        "jws",
                        "corba",
                        "javaee-api",
                        "jakarta");

        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "removed-jdk-apis",
                    "Report sources that use Java EE/CORBA APIs removed from the JDK the build now"
                            + " runs on",
                    Category.DETECTION,
                    "Projects that targeted Java <= 10 were often built on JDK 8, where"
                        + " javax.xml.bind, javax.annotation, CORBA etc. were part of the JDK."
                        + " Maven 4 forces a JDK >= 17 (JEP 320 removed these modules in JDK 11)."
                        + " Fixing it means adding dependencies, which changes the artifact, so it"
                        + " is reported.",
                    List.of("https://openjdk.org/jeps/320", Src.HISTORY));
        }

        @Override
        public List<Finding> detect(ProjectState state) {
            PomIndex index = state.poms();
            boolean oldTarget =
                    index.all().stream()
                            .anyMatch(p ->
                                    CompileLevel.find(p).stream()
                                            .anyMatch(l ->
                                                    JavaVersions.feature(
                                                                    index.properties(p)
                                                                            .resolve(l.value()))
                                                            .map(f -> f <= 10)
                                                            .orElse(false)));
            if (!oldTarget) {
                return List.of();
            }
            boolean provided =
                    index.all().stream()
                            .flatMap(p -> p.dependencyContainers().stream())
                            .flatMap(c -> c.children("dependency").stream())
                            .map(d -> d.childText("artifactId").orElse(""))
                            .anyMatch(a -> PROVIDERS.stream().anyMatch(a::contains));
            List<String> hits = new ArrayList<>();
            for (String path : state.paths()) {
                if (path.endsWith(".java") && path.contains("src/") && hits.size() < 5) {
                    state.readOther(path)
                            .filter(t -> REMOVED_IMPORT.matcher(t).find())
                            .ifPresent(t -> hits.add(path));
                }
            }
            if (hits.isEmpty() || provided) {
                return List.of();
            }
            return List.of(
                    new Finding(
                            info().id(),
                            Severity.WARNING,
                            hits.get(0),
                            "sources import APIs removed in JDK 11 (e.g. "
                                    + hits
                                    + "); on JDK "
                                    + state.java().buildJdk()
                                    + " add the corresponding dependencies (e.g."
                                    + " jakarta.xml.bind-api) or migrate"));
        }
    }

    /** Reports POM constructs Maven 4 warns about and that need a human decision. */
    static final class PomReviewRule implements Rule {
        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "pom-review",
                    "Report POM constructs Maven 4 warns about that need a manual decision",
                    Category.DETECTION,
                    "System-scoped dependencies are deprecated (warning); importing a BOM built in"
                        + " the same reactor triggers a warning; subproject paths with ${...} are"
                        + " validated before interpolation. Each needs a decision that changes the"
                        + " build (new coordinates, a published BOM, fixed paths).",
                    List.of(
                            Src.VALIDATOR + " (system scope)",
                            Src.WHATS_NEW + "#New_packaging_type.3A_bom",
                            Src.MVNUP
                                    + "CompatibilityFixStrategy.java"
                                    + " (warnAboutPropertyInterpolatedModulePaths)",
                            Src.RELEASE_NOTES + " (MNG-8450)"));
        }

        @Override
        public List<Finding> detect(ProjectState state) {
            List<Finding> findings = new ArrayList<>();
            PomIndex index = state.poms();
            for (Pom pom : index.all()) {
                PropertyResolver props = index.properties(pom);
                for (XmlElement container : pom.dependencyContainers()) {
                    for (XmlElement dep : container.children("dependency")) {
                        dependencyFinding(index, pom, props, dep).ifPresent(findings::add);
                    }
                }
                for (XmlElement module : pom.moduleEntries()) {
                    if (module.text().contains("${")) {
                        findings.add(
                                warning(
                                        pom.path(),
                                        "subproject path '"
                                                + module.text()
                                                + "' contains an expression; Maven 4 resolves paths"
                                                + " before profiles can set it"));
                    }
                }
                findings.addAll(suggestions(index, pom));
            }
            return findings;
        }

        /** Reports a system-scoped dependency or a BOM imported from the same build. */
        private Optional<Finding> dependencyFinding(
                PomIndex index, Pom pom, PropertyResolver props, XmlElement dep) {
            String scope = dep.childText("scope").orElse("");
            String ga =
                    dep.childText("groupId").orElse("?")
                            + ":"
                            + dep.childText("artifactId").orElse("?");
            if ("system".equals(scope)) {
                return Optional.of(
                        warning(
                                pom.path(),
                                "dependency "
                                        + ga
                                        + " uses the deprecated 'system' scope; install it into a"
                                        + " repository instead"));
            }
            if ("import".equals(scope)
                    && ReactorDeps.target(index, props, withoutScope(dep)).isPresent()) {
                return Optional.of(
                        warning(
                                pom.path(),
                                "imports BOM "
                                        + ga
                                        + " from the same build; Maven 4 warns and may fail in the"
                                        + " future - publish and import it separately"));
            }
            return Optional.empty();
        }

        /** Optional Maven 4 features that need a human decision, reported as information. */
        private List<Finding> suggestions(PomIndex index, Pom pom) {
            List<Finding> findings = new ArrayList<>();
            boolean onlyManagement =
                    pom.project().child("dependencyManagement").isPresent()
                            && pom.project().child("dependencies").isEmpty()
                            && pom.project().child("build").isEmpty()
                            && pom.moduleEntries().isEmpty();
            if ("pom".equals(pom.packaging())
                    && onlyManagement
                    && ManagedReactorDependenciesRule.isBomLike(index, pom)) {
                findings.add(
                        new Finding(
                                info().id(),
                                Severity.INFO,
                                pom.path(),
                                "looks like a BOM: Maven 4 offers <packaging>bom</packaging>, which"
                                    + " publishes a flattened consumer POM without parent and"
                                    + " properties; not applied automatically because it changes"
                                    + " the published POM"));
            }
            boolean directoryHack =
                    pom.plugins().stream()
                            .anyMatch(p -> "directory-maven-plugin".equals(p.artifactId()));
            if (directoryHack) {
                findings.add(
                        new Finding(
                                info().id(),
                                Severity.INFO,
                                pom.path(),
                                "directory-maven-plugin is typically used to find the project root;"
                                        + " Maven 4 provides ${project.rootDirectory} /"
                                        + " ${session.rootDirectory} instead"));
            }
            return findings;
        }

        private static XmlElement withoutScope(XmlElement dependency) {
            return XmlDocument.parse(
                            dependency.source().replaceAll("<scope>\\s*import\\s*</scope>", ""),
                            "dependency")
                    .root();
        }
    }

    // =============================================================================================
    // 4e. RULES - consequences of Maven 4's new super POM
    // =============================================================================================

    /** Facts about the Maven 3.9 and Maven 4 super POMs. */
    static final class SuperPom {
        /**
         * Plugin versions managed by the Maven 3.9.x super POM (identical in 3.9.11 and 3.9.16,
         * maven-model-builder pom-4.0.0.xml) that Maven 4.0.0-rc-7's super POM no longer manages.
         */
        static final Map<String, String> MAVEN3_MANAGED_PLUGINS =
                Map.of(
                        PluginRef.DEFAULT_GROUP + ":maven-antrun-plugin", "3.1.0",
                        PluginRef.DEFAULT_GROUP + ":maven-assembly-plugin", "3.7.1",
                        PluginRef.DEFAULT_GROUP + ":maven-dependency-plugin", "3.7.0",
                        PluginRef.DEFAULT_GROUP + ":maven-release-plugin", "3.0.1");

        /** Properties defined by Maven 4.0.0-rc-7's super POM (pom-4.0.0.xml and pom-4.1.0.xml). */
        static final Map<String, String> MAVEN4_PROPERTIES =
                Map.of(
                        "project.build.sourceEncoding", "UTF-8",
                        "project.reporting.outputEncoding", "UTF-8",
                        "project.build.outputTimestamp", "1980-02-01T00:00:00Z");

        static final String SOURCE_M4 =
                "Maven 4.0.0-rc-7 source:"
                        + " impl/maven-impl/src/main/resources/org/apache/maven/model/pom-4.1.0.xml"
                        + " (super POM)";
        static final String SOURCE_M3 =
                "Maven 3.9.11 and 3.9.16:"
                        + " maven-model-builder-<version>.jar!/org/apache/maven/model/pom-4.0.0.xml"
                        + " (super POM)";

        private SuperPom() {}
    }

    /** Pins plugin versions that only the Maven 3 super POM provided. */
    static final class SuperPomPluginVersionsRule implements Rule {
        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "super-pom-plugin-versions",
                    "Pin plugin versions the Maven 3 super POM used to provide (antrun, assembly,"
                            + " dependency, release)",
                    Category.REQUIRED,
                    "Maven 3.9's super POM managed maven-antrun/assembly/dependency/release-plugin"
                        + " versions; Maven 4's super POM manages none, so a declaration without"
                        + " version now triggers the warning \"'build.plugins.plugin.version' ..."
                        + " is missing\" and resolves whatever version is newest. The version Maven"
                        + " 3.9 used is pinned in pluginManagement of the topmost project POM,"
                        + " which keeps the build exactly as it was. Skipped when a parent (local"
                        + " or external) manages the version.",
                    List.of(
                            SuperPom.SOURCE_M3,
                            SuperPom.SOURCE_M4,
                            Src.VALIDATOR + " (validate20PluginVersion)"));
        }

        @Override
        public List<Change> apply(ProjectState state) {
            PomIndex index = state.poms();
            Map<String, Map<String, String>> pinsByTop = new LinkedHashMap<>();
            for (Pom pom : index.all()) {
                for (PluginRef plugin : pom.plugins()) {
                    String version = SuperPom.MAVEN3_MANAGED_PLUGINS.get(plugin.key());
                    if (version == null
                            || plugin.managed()
                            || plugin.versionElement().isPresent()
                            || managedSomewhere(index, pom, plugin.key())
                            || index.missingExternalParent(pom).isPresent()) {
                        continue;
                    }
                    pinsByTop
                            .computeIfAbsent(index.localTop(pom).path(), k -> new TreeMap<>())
                            .put(plugin.key(), version);
                }
            }
            EditSet set = new EditSet();
            for (Map.Entry<String, Map<String, String>> e : pinsByTop.entrySet()) {
                PluginPins.pin(
                        index.get(e.getKey()).orElseThrow(),
                        e.getValue(),
                        set,
                        "the version Maven 3.9's super POM provided");
            }
            return set.changes(info().title());
        }

        private static boolean managedSomewhere(PomIndex index, Pom pom, String key) {
            return PluginPins.versionedInHierarchy(index, pom, key);
        }
    }

    /** Pins plugin versions in pluginManagement of a project's topmost POM. */
    static final class PluginPins {
        private PluginPins() {}

        /**
         * Adds {@code <plugin>} entries with versions to {@code build/pluginManagement/plugins} of
         * {@code top} (or a version to an existing, unversioned entry). Records one detail line per
         * plugin with the given reason.
         */
        static void pin(Pom top, Map<String, String> pins, EditSet set, String reason) {
            PomEditor editor = set.of(top);
            List<XmlSnippet> snippets = new ArrayList<>();
            for (Map.Entry<String, String> pin : pins.entrySet()) {
                String groupId = pin.getKey().substring(0, pin.getKey().indexOf(':'));
                String artifactId = pin.getKey().substring(pin.getKey().indexOf(':') + 1);
                Optional<XmlElement> unversioned =
                        PomSections.pluginIn(
                                top, List.of("build", "pluginManagement", "plugins"), pin.getKey());
                if (unversioned.isPresent()) {
                    XmlEdit.insertChild(
                            editor.edits(),
                            unversioned.get(),
                            XmlSnippet.text("version", pin.getValue()),
                            unversioned
                                    .get()
                                    .child("artifactId")
                                    .map(Position::after)
                                    .orElse(Position.last()));
                } else {
                    snippets.add(PomSections.pluginSnippet(groupId, artifactId, pin.getValue()));
                }
                editor.note(artifactId + ": pinned " + pin.getValue() + " (" + reason + ")");
                editor.key("plugin:" + pin.getKey());
                editor.key("pluginManagement:" + pin.getKey());
            }
            if (!snippets.isEmpty()) {
                PomSections.addChildren(
                        editor,
                        top.project(),
                        List.of("build", "pluginManagement", "plugins"),
                        snippets);
            }
        }

        /**
         * Returns whether the plugin's version is set by the POM, a local ancestor or an external
         * ancestor.
         */
        static boolean versionedInHierarchy(PomIndex index, Pom pom, String key) {
            List<Pom> chain = new ArrayList<>(List.of(pom));
            chain.addAll(index.localAncestors(pom));
            boolean local =
                    chain.stream()
                            .anyMatch(p ->
                                    p.plugins().stream()
                                            .anyMatch(pl ->
                                                    pl.key().equals(key)
                                                            && pl.versionElement().isPresent()));
            boolean external =
                    index.externalChain(pom).stream()
                            .anyMatch(ext ->
                                    PluginVersionsRule.externalDeclarations(ext).stream()
                                            .anyMatch(pl ->
                                                    pl.key().equals(key)
                                                            && pl.version().isPresent()));
            return local || external;
        }
    }

    /** Locks the versions of lifecycle plugins the project leaves to Maven's defaults. */
    static final class LifecyclePluginVersionsRule implements Rule {
        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "lifecycle-plugin-versions",
                    "Lock versions of default lifecycle plugins (Maven 4 warns about unlocked"
                            + " ones)",
                    Category.REQUIRED,
                    "Maven 4 warns 'Version not locked for default bindings plugins [...], you"
                        + " should define versions in pluginManagement' (MNG-6562) for every"
                        + " lifecycle plugin whose version comes from its built-in defaults; Maven"
                        + " 3 did not. The versions pinned are exactly the defaults Maven "
                            + Target.MAVEN_VERSION
                            + " uses for an unpinned plugin, so the build behaves exactly as an"
                            + " unpinned Maven 4 build; the pin only locks them. They go into"
                            + " pluginManagement of the topmost project POM. Skipped for plugins"
                            + " whose version a POM or parent already sets, and when an external"
                            + " parent cannot be read.",
                    List.of(
                            "Maven 4.0.0-rc-7 source:"
                                + " impl/maven-core/src/main/java/org/apache/maven/lifecycle/internal/builder/BuilderCommon.java"
                                + " (MNG-6562)",
                            "Maven 4.0.0-rc-7 source: impl/maven-core/pom.xml (lifecycle.* default"
                                    + " plugin versions)",
                            "Maven 4.0.0-rc-7 source:"
                                + " impl/maven-core/src/main/java/org/apache/maven/lifecycle/providers/packaging/"));
        }

        @Override
        public List<Change> apply(ProjectState state) {
            PomIndex index = state.poms();
            Map<String, Map<String, String>> pinsByTop = new LinkedHashMap<>();
            for (Pom pom : index.all()) {
                if (index.missingExternalParent(pom).isPresent()) {
                    continue;
                }
                for (String key : PluginCatalog.lifecyclePlugins(pom.packaging())) {
                    String version = PluginCatalog.MAVEN4_DEFAULT_VERSIONS.get(key);
                    if (version != null && !PluginPins.versionedInHierarchy(index, pom, key)) {
                        pinsByTop
                                .computeIfAbsent(index.localTop(pom).path(), k -> new TreeMap<>())
                                .put(key, version);
                    }
                }
            }
            EditSet set = new EditSet();
            for (Map.Entry<String, Map<String, String>> e : pinsByTop.entrySet()) {
                PluginPins.pin(
                        index.get(e.getKey()).orElseThrow(),
                        e.getValue(),
                        set,
                        "Maven " + Target.MAVEN_VERSION + " default, now locked");
            }
            return set.changes(info().title());
        }
    }

    /** Removes encoding properties that only repeat Maven 4's super POM defaults. */
    static final class DefaultPropertiesRule implements Rule {
        private static final List<String> NAMES =
                List.of("project.build.sourceEncoding", "project.reporting.outputEncoding");

        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "redundant-default-properties",
                    "Remove project.build.sourceEncoding / project.reporting.outputEncoding = UTF-8"
                            + " (Maven 4 default)",
                    Category.CLEANUP,
                    "Maven 4's super POM defines both properties as UTF-8. A project-level"
                        + " definition with the same value is redundant, provided no parent (local"
                        + " or external) defines another value that the property would otherwise"
                        + " override. Expressions such as ${project.build.sourceEncoding} keep"
                        + " resolving to UTF-8.",
                    List.of(SuperPom.SOURCE_M4));
        }

        @Override
        public List<Change> apply(ProjectState state) {
            PomIndex index = state.poms();
            EditSet set = new EditSet();
            for (Pom pom : index.all()) {
                Optional<XmlElement> props = pom.project().child("properties");
                if (props.isEmpty() || index.missingExternalParent(pom).isPresent()) {
                    continue;
                }
                for (String name : NAMES) {
                    Optional<XmlElement> element =
                            props.get().child(name).filter(e -> "UTF-8".equalsIgnoreCase(e.text()));
                    if (element.isPresent()
                            && inheritedValue(index, pom, name)
                                    .map("UTF-8"::equalsIgnoreCase)
                                    .orElse(true)) {
                        set.of(pom)
                                .remove(
                                        element.get(),
                                        "removed " + name + "=UTF-8 (Maven 4 super POM default)");
                    }
                }
            }
            return set.changes(info().title());
        }

        /** Returns the value a POM would inherit for a property without its own definition. */
        private static Optional<String> inheritedValue(PomIndex index, Pom pom, String name) {
            for (Pom ancestor : index.localAncestors(pom)) {
                Optional<String> v = Optional.ofNullable(ancestor.properties().get(name));
                if (v.isPresent()) {
                    return v;
                }
            }
            for (ExternalPom ext : index.externalChain(pom)) {
                Optional<String> v =
                        ext.doc().root().child("properties", name).map(XmlElement::text);
                if (v.isPresent()) {
                    return v;
                }
            }
            return Optional.empty();
        }
    }

    /** Reports reliance on super-POM features Maven 4 removed or added. */
    static final class SuperPomReviewRule implements Rule {
        @Override
        public RuleInfo info() {
            return new RuleInfo(
                    "super-pom-review",
                    "Report reliance on the removed 'release-profile' and on the new"
                            + " resources-filtered directories",
                    Category.DETECTION,
                    "Maven 3.9's super POM had a 'release-profile' (activated by"
                        + " -DperformRelease=true) that attached source and javadoc JARs; Maven 4's"
                        + " super POM has none. The 4.1.0 super POM adds"
                        + " src/main/resources-filtered and src/test/resources-filtered (filtered)"
                        + " as default resource directories. Both change what a build produces, so"
                        + " they are reported.",
                    List.of(SuperPom.SOURCE_M3, SuperPom.SOURCE_M4));
        }

        @Override
        public List<Finding> detect(ProjectState state) {
            List<Finding> findings = new ArrayList<>();
            for (Map.Entry<String, FileContent> file : state.files().entrySet()) {
                if (file.getValue().text().contains("performRelease")) {
                    findings.add(
                            warning(
                                    file.getKey(),
                                    "uses performRelease: Maven 4 has no super-POM"
                                        + " 'release-profile'; attach sources/javadoc with explicit"
                                        + " maven-source-plugin/maven-javadoc-plugin executions"));
                }
            }
            for (Pom pom : state.poms().all()) {
                if (pom.plugins().stream().anyMatch(SuperPomReviewRule::usesReleaseProfile)) {
                    findings.add(
                            warning(
                                    pom.path(),
                                    "maven-release-plugin useReleaseProfile=true relies on the"
                                        + " super-POM 'release-profile', which Maven 4 removed"));
                }
                findings.addAll(filteredResourceDirectories(state, pom));
            }
            return findings;
        }

        private static boolean usesReleaseProfile(PluginRef plugin) {
            return "maven-release-plugin".equals(plugin.artifactId())
                    && PomSections.configurations(plugin.element()).stream()
                            .anyMatch(c ->
                                    c.childText("useReleaseProfile")
                                            .map("true"::equals)
                                            .orElse(false));
        }

        /**
         * Reports src/(main|test)/resources-filtered directories the 4.1.0 super POM now filters.
         */
        private List<Finding> filteredResourceDirectories(ProjectState state, Pom pom) {
            List<Finding> findings = new ArrayList<>();
            for (String dir :
                    List.of("src/main/resources-filtered", "src/test/resources-filtered")) {
                String path = pom.directory().isEmpty() ? dir : pom.directory() + "/" + dir;
                String declaration = dir.contains("test") ? "testResources" : "resources";
                boolean declaresResources = pom.project().child("build", declaration).isPresent();
                if (state.directoryExists(path) && !declaresResources) {
                    findings.add(
                            warning(
                                    pom.path(),
                                    path
                                            + " exists: Maven 4 (model 4.1.0) now processes"
                                            + " it as a filtered resource directory by default"));
                }
            }
            return findings;
        }
    }

    // =============================================================================================
    // 4f. RULE DATA - plugin catalog used by the plugin rules and the Java requirement analysis
    // =============================================================================================

    /**
     * A plugin version that is required for Maven 4.
     *
     * @param groupId plugin groupId
     * @param artifactId plugin artifactId
     * @param minVersion lowest version that works with Maven 4 (mvnup's curated minimum)
     * @param latestPreRelease for plugins with a 4.x pre-release line: the pre-release that works
     *     with Maven 4.0.0-rc-7 (older 4.0.0-* pre-releases are compiled against an outdated API)
     * @param reason why older versions fail with Maven 4
     */
    record PluginUpgrade(
            String groupId,
            String artifactId,
            String minVersion,
            Optional<String> latestPreRelease,
            String reason) {

        /** Returns {@code groupId:artifactId}. */
        String key() {
            return groupId + ":" + artifactId;
        }

        /**
         * Returns the version to upgrade to, or empty if {@code current} is fine. A 4.0.0-*
         * pre-release is moved to {@code latestPreRelease} if the plugin has one, else to the
         * stable {@code minVersion} (mvnup PluginUpgradeStrategy.isMaven4PreRelease, 4.0.0-rc-7).
         */
        Optional<String> upgradeFor(String current) {
            MavenVersion version = MavenVersion.parse(current);
            if (current.startsWith("4.0.0-")) {
                if (latestPreRelease.isPresent()) {
                    return version.isBefore(latestPreRelease.get())
                            ? latestPreRelease
                            : Optional.empty();
                }
                return Optional.of(minVersion);
            }
            return version.isBefore(minVersion) ? Optional.of(minVersion) : Optional.empty();
        }
    }

    /**
     * The Java version a plugin needs from a given version on.
     *
     * @param key {@code groupId:artifactId}
     * @param fromVersion first version with this requirement
     * @param java required Java feature version
     * @param evidence where the requirement comes from
     */
    record PluginJava(String key, String fromVersion, int java, String evidence) {}

    /** Curated plugin data. Each entry cites its evidence; see SOURCES.md. */
    static final class PluginCatalog {
        private static final String APACHE = PluginRef.DEFAULT_GROUP;
        private static final String GENERIC =
                "fails with Maven 4 (listed in mvnup PluginUpgradeStrategy, Maven 4.0.0-rc-7)";

        /**
         * Minimum plugin versions for Maven 4. Source: the PLUGIN_UPGRADES list of mvnup's
         * PluginUpgradeStrategy at tag maven-4.0.0-rc-7 (impl/maven-cli/.../mvnup/goals/
         * PluginUpgradeStrategy.java). maven-toolchains-plugin is omitted on purpose: mvnup only
         * needs it for its select-jdk-toolchain strategy, which this script does not use.
         */
        static final List<PluginUpgrade> UPGRADES =
                List.of(
                        upgrade(
                                APACHE,
                                "maven-compiler-plugin",
                                "3.11.0",
                                "4.0.0-beta-4",
                                "versions before 3.11 cannot find the Error Prone plug-in under"
                                        + " Maven 4 class loading"),
                        upgrade("org.codehaus.mojo", "exec-maven-plugin", "3.5.0", null, GENERIC),
                        upgrade(APACHE, "maven-enforcer-plugin", "3.5.0", null, GENERIC),
                        upgrade(
                                "org.codehaus.mojo",
                                "flatten-maven-plugin",
                                "1.2.7",
                                null,
                                GENERIC),
                        upgrade(APACHE, "maven-shade-plugin", "3.5.0", null, GENERIC),
                        upgrade(APACHE, "maven-remote-resources-plugin", "3.0.0", null, GENERIC),
                        upgrade(APACHE, "maven-surefire-plugin", "3.5.2", null, GENERIC),
                        upgrade(APACHE, "maven-failsafe-plugin", "3.5.2", null, GENERIC),
                        upgrade(APACHE, "maven-surefire-report-plugin", "3.5.2", null, GENERIC),
                        upgrade(
                                "net.alchim31.maven",
                                "scala-maven-plugin",
                                "4.9.5",
                                null,
                                "versions before 4.9.5 call add() on immutable lists returned by"
                                        + " the Maven 4 API"),
                        upgrade(
                                APACHE,
                                "maven-resources-plugin",
                                "3.3.1",
                                null,
                                "4.0.0-beta-1 fails at runtime (NoSuchMethodError:"
                                    + " ProjectManager.getResources); 3.3.1 is the stable minimum"),
                        upgrade(
                                APACHE,
                                "maven-jar-plugin",
                                "3.4.1",
                                "4.0.0-beta-1",
                                "older versions fail with Maven 4 and 4.0.0 pre-releases use"
                                    + " outdated Maven 4 API signatures; 3.4.2+ has"
                                    + " SOURCE_DATE_EPOCH and module-name regressions, so 3.4.1 is"
                                    + " chosen"),
                        upgrade(
                                APACHE,
                                "maven-install-plugin",
                                "3.1.4",
                                "4.0.0-beta-2",
                                "older versions fail with Maven 4 and 4.0.0 pre-releases use"
                                        + " outdated Maven 4 API signatures"),
                        upgrade(
                                APACHE,
                                "maven-deploy-plugin",
                                "3.1.4",
                                "4.0.0-beta-2",
                                "older versions fail with Maven 4 and 4.0.0 pre-releases use"
                                        + " outdated Maven 4 API signatures"),
                        upgrade(
                                APACHE,
                                "maven-clean-plugin",
                                "3.5.0",
                                "4.0.0-beta-2",
                                "older versions fail with Maven 4 and 4.0.0 pre-releases use"
                                        + " outdated Maven 4 API signatures"),
                        upgrade(
                                "org.codehaus.mojo",
                                "jaxb2-maven-plugin",
                                "3.2.0",
                                null,
                                "versions before 3.2.0 depend on jaxb-parent:3.0.0, whose invalid"
                                        + " XML Maven 4 rejects"),
                        upgrade(
                                "io.quarkus",
                                "quarkus-maven-plugin",
                                "3.26.0",
                                null,
                                "Maven 4 compatibility (Aether API changes)"),
                        upgrade(
                                "io.quarkus.platform",
                                "quarkus-maven-plugin",
                                "3.26.0",
                                null,
                                "Maven 4 compatibility (Aether API changes)"),
                        upgrade(
                                "org.codehaus.gmavenplus",
                                "gmavenplus-plugin",
                                "4.2.0",
                                null,
                                "versions before 4.2.0 mutate immutable lists returned by the Maven"
                                        + " 4 API"),
                        upgrade(
                                APACHE,
                                "maven-war-plugin",
                                "3.4.0",
                                null,
                                "older versions use XStream reflection on Properties.defaults,"
                                        + " blocked on JDK 17+"),
                        upgrade(
                                APACHE,
                                "maven-ear-plugin",
                                "3.4.0",
                                null,
                                "older versions use plexus-archiver reflection blocked on JDK 17+"),
                        upgrade(
                                "org.apache.felix",
                                "maven-bundle-plugin",
                                "5.1.1",
                                null,
                                "versions before 5.1.1 use bndlib < 5.1.0 (FELIX-6259),"
                                        + " ConcurrentModificationException on JDK 17+"),
                        upgrade(
                                "biz.aQute.bnd",
                                "bnd-maven-plugin",
                                "5.1.0",
                                null,
                                "versions before 5.1.0 have the FELIX-6259 collection mutation bug"
                                        + " on JDK 17+"),
                        upgrade(APACHE, "maven-checkstyle-plugin", "3.6.0", null, GENERIC));

        /** Plugin dependency minimums (mvnup PLUGIN_DEPENDENCY_UPGRADES, 4.0.0-rc-7). */
        static final List<PluginUpgrade> DEPENDENCY_UPGRADES =
                List.of(
                        upgrade(
                                "org.codehaus.mojo",
                                "extra-enforcer-rules",
                                "1.4",
                                null,
                                "versions before 1.4 use a DependencyGraphBuilder API removed in"
                                        + " Maven 4"));

        /**
         * Java requirements of plugin versions, read from each plugin's descriptor
         * (META-INF/maven/plugin.xml requiredJavaVersion) or class-file version. Plugins not listed
         * need Java 8 or less, below Maven 4's own Java 17 floor.
         */
        static final List<PluginJava> JAVA_REQUIREMENTS =
                List.of(
                        new PluginJava(
                                "org.codehaus.mojo:jaxb2-maven-plugin",
                                "3.2.0",
                                11,
                                "plugin.xml requiredJavaVersion 11"),
                        new PluginJava(
                                "io.quarkus:quarkus-maven-plugin",
                                "3.0.0",
                                17,
                                "plugin.xml of 3.26.0: requiredJavaVersion 17; Quarkus 3 requires"
                                        + " Java 17"),
                        new PluginJava(
                                "io.quarkus.platform:quarkus-maven-plugin",
                                "3.0.0",
                                17,
                                "plugin.xml of 3.26.0: requiredJavaVersion 17; Quarkus 3 requires"
                                        + " Java 17"),
                        new PluginJava(
                                "org.springframework.boot:spring-boot-maven-plugin",
                                "3.0.0",
                                17,
                                "class files of 3.0.0 are Java 17 (major 61)"),
                        new PluginJava(
                                "org.apache.maven.plugins:maven-compiler-plugin",
                                "4.0.0-beta-1",
                                17,
                                "plugin.xml of 4.0.0-beta-4: requiredJavaVersion 17"));

        /**
         * Default plugin versions of Maven 4.0.0-rc-7's lifecycle (impl/maven-core/pom.xml
         * lifecycle.* properties). Used by --verify to recognise version changes Maven 4 makes by
         * itself for plugins the project does not pin.
         */
        static final Map<String, String> MAVEN4_DEFAULT_VERSIONS =
                Map.ofEntries(
                        Map.entry(APACHE + ":maven-clean-plugin", "3.5.0"),
                        Map.entry(APACHE + ":maven-compiler-plugin", "3.16.0"),
                        Map.entry(APACHE + ":maven-deploy-plugin", "3.2.0"),
                        Map.entry(APACHE + ":maven-ear-plugin", "3.4.0"),
                        Map.entry(APACHE + ":maven-ejb-plugin", "3.3.0"),
                        Map.entry(APACHE + ":maven-install-plugin", "3.2.0"),
                        Map.entry(APACHE + ":maven-jar-plugin", "3.5.1"),
                        Map.entry(APACHE + ":maven-plugin-plugin", "3.16.0"),
                        Map.entry(APACHE + ":maven-rar-plugin", "3.1.0"),
                        Map.entry(APACHE + ":maven-resources-plugin", "3.5.0"),
                        Map.entry(APACHE + ":maven-site-plugin", "3.22.0"),
                        Map.entry(APACHE + ":maven-surefire-plugin", "3.6.0"),
                        Map.entry(APACHE + ":maven-war-plugin", "3.5.1"));

        private PluginCatalog() {}

        private static PluginUpgrade upgrade(
                String groupId, String artifactId, String min, String preRelease, String reason) {
            return new PluginUpgrade(
                    groupId, artifactId, min, Optional.ofNullable(preRelease), reason);
        }

        /** Returns the upgrade entry for a plugin key. */
        static Optional<PluginUpgrade> upgradeFor(String key) {
            return UPGRADES.stream().filter(u -> u.key().equals(key)).findFirst();
        }

        /** Returns the Java version a plugin version needs (0 when not listed). */
        static int requiredJava(String key, String version) {
            int result = 0;
            MavenVersion v = MavenVersion.parse(version);
            for (PluginJava entry : JAVA_REQUIREMENTS) {
                if (entry.key().equals(key)
                        && v.compareTo(MavenVersion.parse(entry.fromVersion())) >= 0) {
                    result = Math.max(result, entry.java());
                }
            }
            return result;
        }

        /**
         * Plugins Maven 4.0.0-rc-7 binds for a packaging: the default-lifecycle bindings of
         * impl/maven-core/.../lifecycle/providers/packaging/*LifecycleMappingProvider.java plus the
         * clean and site lifecycles (DefaultLifecycleRegistry). Empty for packagings defined by
         * extensions (e.g. bundle), whose bindings come from the extension.
         */
        static Set<String> lifecyclePlugins(String packaging) {
            List<String> names =
                    switch (packaging) {
                        case "jar" ->
                                List.of(
                                        "resources",
                                        "compiler",
                                        "surefire",
                                        "jar",
                                        "install",
                                        "deploy");
                        case "maven-plugin" ->
                                List.of(
                                        "resources",
                                        "compiler",
                                        "surefire",
                                        "jar",
                                        "plugin",
                                        "install",
                                        "deploy");
                        case "ejb" ->
                                List.of(
                                        "resources",
                                        "compiler",
                                        "surefire",
                                        "ejb",
                                        "install",
                                        "deploy");
                        case "rar" ->
                                List.of(
                                        "resources",
                                        "compiler",
                                        "surefire",
                                        "rar",
                                        "install",
                                        "deploy");
                        case "war" ->
                                List.of(
                                        "resources",
                                        "compiler",
                                        "surefire",
                                        "war",
                                        "install",
                                        "deploy");
                        case "ear" -> List.of("resources", "ear", "install", "deploy");
                        case "pom", "bom" -> List.of("install", "deploy");
                        default -> List.of();
                    };
            Set<String> result = new TreeSet<>();
            names.forEach(n -> result.add(APACHE + ":maven-" + n + "-plugin"));
            if (!names.isEmpty()) {
                result.add(APACHE + ":maven-clean-plugin");
                result.add(APACHE + ":maven-site-plugin");
            }
            return result;
        }
    }

    // =============================================================================================
    // 5. ENGINE - runs the rules to a fixpoint and enforces the write scope
    // =============================================================================================

    /**
     * One applied change in the log.
     *
     * @param rule the rule that made it
     * @param pass the engine pass (1-based)
     * @param change the change
     */
    record LoggedChange(RuleInfo rule, int pass, Change change) {}

    /**
     * Result of a migration run.
     *
     * @param initialState the state before any rule ran
     * @param finalState the state after all rules reached a fixpoint
     * @param log every applied change in order
     * @param findings problems reported by the rules on the final state
     * @param passes number of engine passes (the last one changed nothing)
     */
    record MigrationResult(
            ProjectState initialState,
            ProjectState finalState,
            List<LoggedChange> log,
            List<Finding> findings,
            int passes) {

        /** Returns the paths whose content or existence differs between initial and final state. */
        List<String> changedPaths() {
            Set<String> candidates = new TreeSet<>();
            log.forEach(l -> candidates.add(l.change().path()));
            return candidates.stream()
                    .filter(p ->
                            !Objects.equals(initialState.file(p), finalState.file(p))
                                    || initialState.exists(p) != finalState.exists(p))
                    .toList();
        }

        /** Returns all effective-POM keys explained by applied changes. */
        Set<String> verifyKeys() {
            Set<String> keys = new TreeSet<>();
            log.forEach(l -> keys.addAll(l.change().verifyKeys()));
            return keys;
        }
    }

    /** The generic engine; knows nothing about individual rules. */
    static final class Engine {
        /**
         * Upper bound of passes; real projects converge in 2-3. Exceeding it indicates a rule bug.
         */
        static final int MAX_PASSES = 10;

        private Engine() {}

        /**
         * Applies the rules repeatedly until a full pass changes nothing, then collects findings.
         *
         * @throws MigrationException if the rules do not converge
         * @throws IllegalStateException if a rule violates the write scope (a bug in the rule)
         */
        static MigrationResult run(ProjectState initial, List<Rule> rules) {
            ProjectState state = initial;
            List<LoggedChange> log = new ArrayList<>();
            for (int pass = 1; pass <= MAX_PASSES; pass++) {
                int logged = log.size();
                for (Rule rule : rules) {
                    state = applyRule(rule, state, pass, log);
                }
                if (log.size() == logged) {
                    return new MigrationResult(
                            initial, state, List.copyOf(log), findings(rules, state), pass);
                }
            }
            List<String> last =
                    log.subList(Math.max(0, log.size() - 3), log.size()).stream()
                            .map(l -> l.rule().id() + " " + l.change().path())
                            .toList();
            throw new MigrationException(
                    "The rules did not reach a stable result after "
                            + MAX_PASSES
                            + " passes; please report this. Last changes: "
                            + last);
        }

        /** Applies one rule's changes to the state, checking the write scope; logs real changes. */
        private static ProjectState applyRule(
                Rule rule, ProjectState state, int pass, List<LoggedChange> log) {
            ProjectState current = state;
            Set<String> seen = new HashSet<>();
            for (Change change : rule.apply(state)) {
                WriteScope.check(rule.info(), change, state);
                if (!seen.add(change.path())) {
                    throw new IllegalStateException(
                            "rule "
                                    + rule.info().id()
                                    + " changed "
                                    + change.path()
                                    + " twice in one step");
                }
                if (!isNoOp(current, change)) {
                    current = current.with(change);
                    log.add(new LoggedChange(rule.info(), pass, change));
                }
            }
            return current;
        }

        private static boolean isNoOp(ProjectState state, Change change) {
            return change.content().isPresent()
                    ? state.file(change.path()).equals(change.content())
                    : !state.exists(change.path());
        }

        private static List<Finding> findings(List<Rule> rules, ProjectState state) {
            List<Finding> findings = new ArrayList<>();
            for (Rule rule : rules) {
                findings.addAll(rule.detect(state));
            }
            return List.copyOf(new LinkedHashSet<>(findings));
        }
    }

    /**
     * The write scope: POMs of the project, .mvn/**, mvnw and mvnw.cmd always; any other file only
     * through an ERROR_FIX rule that names the Maven 4 error it prevents. Nothing outside the
     * project directory, ever.
     */
    static final class WriteScope {
        private WriteScope() {}

        /** Throws if the change is outside the scope allowed for its rule. */
        static void check(RuleInfo rule, Change change, ProjectState state) {
            String path = change.path();
            if (!isNormalRelativePath(path)) {
                throw new IllegalStateException(
                        "rule " + rule.id() + " produced an invalid path: " + path);
            }
            if (rule.category() == Category.DETECTION) {
                throw new IllegalStateException(
                        "detection rule " + rule.id() + " tried to change " + path);
            }
            if (state.poms().contains(path) && change.content().isEmpty()) {
                throw new IllegalStateException(
                        "rule " + rule.id() + " tried to delete POM " + path);
            }
            boolean errorFix =
                    rule.category() == Category.ERROR_FIX && change.preventedError().isPresent();
            if (!alwaysInScope(path, state) && !errorFix) {
                throw new IllegalStateException(
                        "rule "
                                + rule.id()
                                + " may not change "
                                + path
                                + " (outside the POM/.mvn scope)");
            }
        }

        /** Returns whether a path is relative, uses '/', and has no "." or ".." segments. */
        private static boolean isNormalRelativePath(String path) {
            boolean plain =
                    !path.isEmpty()
                            && !path.startsWith("/")
                            && !path.contains("\\")
                            && !path.contains(":");
            return plain && ProjectPaths.resolve("", path).map(path::equals).orElse(false);
        }

        /** Returns whether a path is always writable (project POMs, .mvn/**, mvnw, mvnw.cmd). */
        static boolean alwaysInScope(String path, ProjectState state) {
            return state.poms().contains(path)
                    || path.startsWith(".mvn/")
                    || "mvnw".equals(path)
                    || "mvnw.cmd".equals(path);
        }
    }

    // =============================================================================================
    // 6. DOMAIN - rule contract, project state, POM views, reactor index, Java requirement
    // =============================================================================================

    /** What kind of change a rule makes; drives the report and the write-scope check. */
    enum Category {
        /** Maven 4 fails or warns without this change. */
        REQUIRED("required migration"),
        /** Uses an optional Maven 4 feature. */
        MODERNIZATION("Maven 4 modernization"),
        /** Removes something Maven 4 no longer needs. */
        CLEANUP("removal of unnecessary content"),
        /** Edits a file outside the always-in-scope set to prevent a Maven 4 error. */
        ERROR_FIX("fix for a Maven 4 error outside the POM/.mvn scope"),
        /** Reports only; never changes files. */
        DETECTION("detection only");

        private final String label;

        Category(String label) {
            this.label = label;
        }

        /** Returns the human-readable label. */
        String label() {
            return label;
        }
    }

    /**
     * Static description of a rule.
     *
     * @param id stable kebab-case identifier used in logs, JSON and the report
     * @param title one-line description of what the rule does
     * @param category kind of change
     * @param rationale why the change is needed and why it is safe
     * @param sources references (URLs, source files); details in SOURCES.md
     */
    record RuleInfo(
            String id, String title, Category category, String rationale, List<String> sources) {}

    /**
     * A migration rule. Rules are pure: they read a {@link ProjectState} and return planned changes
     * or findings; they never touch the file system. The engine applies the returned changes and
     * runs every rule again until nothing changes, so a rule only has to handle the state it sees.
     */
    @SuppressWarnings("PMD.ImplicitFunctionalInterface") // a rule is a class, not a lambda
    interface Rule {
        /** Returns the rule's static description. */
        RuleInfo info();

        /**
         * Reports problems this rule recognises but does not fix automatically. Called once on the
         * final state. The default reports nothing.
         */
        default List<Finding> detect(ProjectState state) {
            return List.of();
        }

        /**
         * Returns the changes this rule makes to the given state; empty when nothing applies. Must
         * return no changes when applied to its own output (idempotence). The default changes
         * nothing.
         */
        default List<Change> apply(ProjectState state) {
            return List.of();
        }

        /** Creates a WARNING finding of this rule (manual action needed). */
        default Finding warning(String path, String message) {
            return new Finding(info().id(), Severity.WARNING, path, message);
        }

        /** Creates an INFO finding of this rule (a suggestion). */
        default Finding note(String path, String message) {
            return new Finding(info().id(), Severity.INFO, path, message);
        }
    }

    /** Severity of a finding. */
    enum Severity {
        WARNING,
        INFO
    }

    /**
     * A detected problem that needs manual attention (or is informational).
     *
     * @param ruleId the reporting rule
     * @param severity warning (manual action needed) or info
     * @param path project-relative file, or empty when not file specific
     * @param message what was found and what to do
     */
    record Finding(String ruleId, Severity severity, String path, String message) {}

    /**
     * A planned change of one file.
     *
     * @param path project-relative path using '/'
     * @param content new content, or empty to delete the file
     * @param summary one-line description of what changed
     * @param details additional lines (e.g. each edited element)
     * @param verifyKeys effective-POM keys this change is expected to alter (for --verify), e.g.
     *     {@code plugin:org.apache.maven.plugins:maven-surefire-plugin}
     * @param preventedError for ERROR_FIX changes: the Maven 4 error or warning this prevents
     */
    record Change(
            String path,
            Optional<FileContent> content,
            String summary,
            List<String> details,
            Set<String> verifyKeys,
            Optional<String> preventedError) {

        /** Creates a content change. */
        static Change of(String path, FileContent content, String summary, List<String> details) {
            return new Change(
                    path,
                    Optional.of(content),
                    summary,
                    List.copyOf(details),
                    Set.of(),
                    Optional.empty());
        }

        /** Creates a deletion. */
        static Change delete(String path, String summary) {
            return new Change(
                    path, Optional.empty(), summary, List.of(), Set.of(), Optional.empty());
        }

        /** Returns a copy carrying effective-POM keys this change explains. */
        Change withVerifyKeys(Set<String> keys) {
            return new Change(path, content, summary, details, Set.copyOf(keys), preventedError);
        }

        /** Returns a copy that names the Maven 4 error this change prevents. */
        Change preventing(String error) {
            return new Change(path, content, summary, details, verifyKeys, Optional.of(error));
        }
    }

    /** Reads external parent POMs (read-only), e.g. from the local Maven repository. */
    @FunctionalInterface
    interface ExternalPoms {
        /** Returns the POM text of {@code groupId:artifactId:version} if available. */
        Optional<String> read(String groupId, String artifactId, String version);

        /** Returns a lookup that never finds anything. */
        static ExternalPoms none() {
            return (g, a, v) -> Optional.empty();
        }
    }

    /** Reads project files that were not preloaded (e.g. Java sources), read-only. */
    @FunctionalInterface
    interface FileReader {
        /** Returns the UTF-8 (best effort) text of a project-relative file. */
        Optional<String> read(String path);
    }

    /**
     * Immutable snapshot of the project as the rules see it: the text of every relevant file, the
     * list of all files, and read-only access to external information. Derived views (the POM index
     * and the Java requirement) are computed on first use and cached per snapshot.
     */
    static final class ProjectState {
        private final Path root;
        private final Map<String, FileContent> files;
        private final NavigableSet<String> paths;
        private final FileReader otherFiles;
        private final ExternalPoms externalPoms;
        private final boolean addWrapper;
        private PomIndex pomIndex;
        private JavaRequirement javaRequirement;

        /**
         * Creates a snapshot.
         *
         * @param root the project directory (informational)
         * @param files loaded text files by project-relative path
         * @param paths every existing file path (directory markers end with '/')
         * @param otherFiles read-only access to files that were not preloaded
         * @param externalPoms read-only lookup of external parent POMs
         * @param addWrapper whether a missing Maven Wrapper should be added
         */
        ProjectState(
                Path root,
                Map<String, FileContent> files,
                Set<String> paths,
                FileReader otherFiles,
                ExternalPoms externalPoms,
                boolean addWrapper) {
            this.root = root;
            this.files = Collections.unmodifiableMap(new TreeMap<>(files));
            NavigableSet<String> all = new TreeSet<>(paths);
            all.addAll(files.keySet());
            this.paths = Collections.unmodifiableNavigableSet(all);
            this.otherFiles = otherFiles;
            this.externalPoms = externalPoms;
            this.addWrapper = addWrapper;
        }

        /** Returns the project directory (informational; rules must not access it). */
        Path root() {
            return root;
        }

        /** Returns the loaded text file at a path. */
        Optional<FileContent> file(String path) {
            return Optional.ofNullable(files.get(path));
        }

        /** Returns the text of a loaded file. */
        Optional<String> text(String path) {
            return file(path).map(FileContent::text);
        }

        /** Returns all loaded text files. */
        Map<String, FileContent> files() {
            return files;
        }

        /** Returns whether any file (text or binary) exists at the path. */
        boolean exists(String path) {
            return paths.contains(path);
        }

        /** Returns whether any file exists below the directory (e.g. ".mvn"). */
        boolean directoryExists(String directory) {
            String prefix = directory.endsWith("/") ? directory : directory + "/";
            String next = paths.ceiling(prefix);
            return next != null && next.startsWith(prefix);
        }

        /** Returns every file path in the project (sorted). */
        Set<String> paths() {
            return paths;
        }

        /** Reads a file that was not preloaded (read-only, best effort). */
        Optional<String> readOther(String path) {
            return text(path).or(() -> otherFiles.read(path));
        }

        /** Returns the external POM lookup. */
        ExternalPoms externalPoms() {
            return externalPoms;
        }

        /** Returns whether a missing Maven Wrapper should be added. */
        boolean addWrapper() {
            return addWrapper;
        }

        /** Returns the POM index of this snapshot. */
        PomIndex poms() {
            if (pomIndex == null) {
                pomIndex = PomIndex.build(this);
            }
            return pomIndex;
        }

        /** Returns the Java requirement analysis of this snapshot. */
        JavaRequirement java() {
            if (javaRequirement == null) {
                javaRequirement = JavaRequirement.analyze(this);
            }
            return javaRequirement;
        }

        /** Returns a new snapshot with the change applied. */
        ProjectState with(Change change) {
            Map<String, FileContent> newFiles = new TreeMap<>(files);
            Set<String> newPaths = new TreeSet<>(paths);
            if (change.content().isPresent()) {
                newFiles.put(change.path(), change.content().get());
                newPaths.add(change.path());
            } else {
                newFiles.remove(change.path());
                newPaths.remove(change.path());
            }
            return new ProjectState(root, newFiles, newPaths, otherFiles, externalPoms, addWrapper);
        }
    }

    /** Path helpers for project-relative paths with '/' separators. */
    static final class ProjectPaths {
        private ProjectPaths() {}

        /** Returns the directory part ("" for top-level files). */
        static String directory(String path) {
            int slash = path.lastIndexOf('/');
            return slash < 0 ? "" : path.substring(0, slash);
        }

        /**
         * Joins a directory and a relative path and normalises "." and "..". Empty if it escapes.
         */
        static Optional<String> resolve(String directory, String relative) {
            String rel = relative.trim().replace('\\', '/');
            if (rel.startsWith("/") || rel.matches("^[A-Za-z]:.*")) {
                return Optional.empty();
            }
            List<String> parts = new ArrayList<>();
            for (String p : (directory.isEmpty() ? rel : directory + "/" + rel).split("/", -1)) {
                if (p.isEmpty() || ".".equals(p)) {
                    continue;
                }
                if ("..".equals(p)) {
                    if (parts.isEmpty()) {
                        return Optional.empty();
                    }
                    parts.remove(parts.size() - 1);
                } else {
                    parts.add(p);
                }
            }
            return Optional.of(String.join("/", parts));
        }

        /** Joins a directory and a file name. */
        static String join(String directory, String name) {
            return directory.isEmpty() ? name : directory + "/" + name;
        }

        /** Returns the relative path from one directory to a file, using "..". */
        static String relativize(String fromDirectory, String toFile) {
            List<String> from =
                    fromDirectory.isEmpty() ? List.of() : List.of(fromDirectory.split("/", -1));
            List<String> to = List.of(toFile.split("/", -1));
            int common = 0;
            while (common < from.size()
                    && common < to.size() - 1
                    && from.get(common).equals(to.get(common))) {
                common++;
            }
            List<String> parts = new ArrayList<>();
            for (int i = common; i < from.size(); i++) {
                parts.add("..");
            }
            parts.addAll(to.subList(common, to.size()));
            return String.join("/", parts);
        }
    }

    /**
     * The coordinates of a POM's {@code <parent>}.
     *
     * @param groupId declared groupId, if any
     * @param artifactId declared artifactId, if any
     * @param version declared version, if any
     * @param relativePath empty when the element is absent, "" when explicitly empty
     */
    record ParentRef(
            Optional<String> groupId,
            Optional<String> artifactId,
            Optional<String> version,
            Optional<String> relativePath) {}

    /**
     * A plugin declaration inside a POM.
     *
     * @param element the {@code <plugin>} element
     * @param groupId declared groupId or the default {@code org.apache.maven.plugins}
     * @param artifactId declared artifactId
     * @param managed whether it sits in a {@code pluginManagement} section
     */
    record PluginRef(XmlElement element, String groupId, String artifactId, boolean managed) {
        static final String DEFAULT_GROUP = "org.apache.maven.plugins";

        /** Returns {@code groupId:artifactId}. */
        String key() {
            return groupId + ":" + artifactId;
        }

        /** Returns the {@code <version>} element. */
        Optional<XmlElement> versionElement() {
            return element.child("version");
        }

        /** Returns the declared version text (may be an expression). */
        Optional<String> version() {
            return element.childText("version");
        }

        /** Creates a reference for a {@code <plugin>} element, or empty without artifactId. */
        static Optional<PluginRef> of(XmlElement plugin) {
            Optional<String> artifactId = plugin.childText("artifactId");
            if (artifactId.isEmpty()) {
                return Optional.empty();
            }
            String groupId = plugin.childText("groupId").orElse(DEFAULT_GROUP);
            boolean managed =
                    plugin.parent()
                            .flatMap(XmlElement::parent)
                            .map(p -> "pluginManagement".equals(p.name()))
                            .orElse(false);
            return Optional.of(new PluginRef(plugin, groupId, artifactId.get(), managed));
        }
    }

    /** A read-only view of one POM document with convenience accessors. */
    static final class Pom {
        private final String path;
        private final XmlDocument doc;
        private final FileContent content;

        /**
         * Parses a POM.
         *
         * @throws XmlParseException if the file is not well-formed or its root is not {@code
         *     <project>} (namespace-prefixed POMs are not supported)
         */
        Pom(String path, FileContent content) {
            this.path = path;
            this.content = content;
            this.doc = XmlDocument.parse(content.text(), path);
            if (!"project".equals(doc.root().name())) {
                throw new XmlParseException(
                        path
                                + ": root element is <"
                                + doc.root().name()
                                + ">, expected <project> (prefixed POM namespaces are not"
                                + " supported)");
            }
        }

        /** Returns the project-relative path of the POM file. */
        String path() {
            return path;
        }

        /** Returns the directory of the POM ("" for the root). */
        String directory() {
            return ProjectPaths.directory(path);
        }

        /** Returns the parsed document. */
        XmlDocument doc() {
            return doc;
        }

        /** Returns the file content (text and encoding). */
        FileContent content() {
            return content;
        }

        /** Returns the {@code <project>} element. */
        XmlElement project() {
            return doc.root();
        }

        /** Returns the declared groupId. */
        Optional<String> groupId() {
            return project().childText("groupId");
        }

        /** Returns the declared artifactId. */
        Optional<String> artifactId() {
            return project().childText("artifactId");
        }

        /** Returns the declared version. */
        Optional<String> version() {
            return project().childText("version");
        }

        /** Returns the packaging (default {@code jar}). */
        String packaging() {
            return project().childText("packaging").orElse("jar");
        }

        /** Returns the parent reference. */
        Optional<ParentRef> parent() {
            return project()
                    .child("parent")
                    .map(p ->
                            new ParentRef(
                                    p.childText("groupId"),
                                    p.childText("artifactId"),
                                    p.childText("version"),
                                    p.child("relativePath").map(XmlElement::text)));
        }

        /** Returns the model version from {@code <modelVersion>} or the namespace. */
        String modelVersion() {
            Optional<String> declared = project().childText("modelVersion");
            if (declared.isPresent()) {
                return declared.get();
            }
            String ns = project().attribute("xmlns").map(XmlAttribute::value).orElse("");
            return ns.startsWith("http://maven.apache.org/POM/")
                    ? ns.substring("http://maven.apache.org/POM/".length())
                    : "4.0.0";
        }

        /** Returns whether the POM uses model version 4.1.0. */
        boolean isModel410() {
            return Target.MODEL_VERSION_410.equals(modelVersion());
        }

        /** Returns the project element and every profile element (the "model bases"). */
        List<XmlElement> modelBases() {
            List<XmlElement> bases = new ArrayList<>();
            bases.add(project());
            project().child("profiles").ifPresent(p -> bases.addAll(p.children("profile")));
            return bases;
        }

        /**
         * Returns {@code <modules>}/{@code <subprojects>} entries of the project and all profiles.
         */
        List<XmlElement> moduleEntries() {
            List<XmlElement> result = new ArrayList<>();
            for (XmlElement base : modelBases()) {
                base.child("modules").ifPresent(m -> result.addAll(m.children("module")));
                base.child("subprojects").ifPresent(m -> result.addAll(m.children("subproject")));
            }
            return result;
        }

        /** Returns whether the project element itself (not a profile) lists modules/subprojects. */
        boolean declaresSubprojects() {
            return project().child("modules").map(m -> !m.children().isEmpty()).orElse(false)
                    || project()
                            .child("subprojects")
                            .map(m -> !m.children().isEmpty())
                            .orElse(false);
        }

        /** Returns the {@code <properties>} of the project element (profiles excluded). */
        Map<String, String> properties() {
            Map<String, String> props = new LinkedHashMap<>();
            project()
                    .child("properties")
                    .ifPresent(p -> p.children().forEach(c -> props.put(c.name(), c.text())));
            return props;
        }

        /**
         * Returns the {@code <plugins>} containers: build, pluginManagement, in project and
         * profiles.
         */
        List<XmlElement> pluginContainers() {
            List<XmlElement> result = new ArrayList<>();
            for (XmlElement base : modelBases()) {
                base.child("build")
                        .ifPresent(build -> {
                            build.child("plugins").ifPresent(result::add);
                            build.child("pluginManagement", "plugins").ifPresent(result::add);
                        });
            }
            return result;
        }

        /** Returns every plugin declaration in build sections (project and profiles). */
        List<PluginRef> plugins() {
            List<PluginRef> result = new ArrayList<>();
            for (XmlElement container : pluginContainers()) {
                for (XmlElement plugin : container.children("plugin")) {
                    PluginRef.of(plugin).ifPresent(result::add);
                }
            }
            return result;
        }

        /**
         * Returns the {@code <dependencies>} containers of the project and profiles, managed or
         * not.
         */
        List<XmlElement> dependencyContainers() {
            List<XmlElement> result = new ArrayList<>();
            for (XmlElement base : modelBases()) {
                base.child("dependencies").ifPresent(result::add);
                base.child("dependencyManagement", "dependencies").ifPresent(result::add);
            }
            return result;
        }

        /** Returns whether a {@code <dependencies>} container is a dependencyManagement section. */
        static boolean isManaged(XmlElement dependencies) {
            return dependencies
                    .parent()
                    .map(p -> "dependencyManagement".equals(p.name()))
                    .orElse(false);
        }
    }

    /**
     * Resolves {@code ${...}} expressions against an ordered property chain (nearest POM wins),
     * user properties from {@code .mvn/maven.config}, and basic project values.
     */
    static final class PropertyResolver {
        private static final Pattern EXPRESSION = Pattern.compile("\\$\\{([^}]+)}");
        private final Map<String, String> values;

        PropertyResolver(Map<String, String> values) {
            this.values = Map.copyOf(values);
        }

        /** Returns the raw (unresolved) value of a property. */
        Optional<String> raw(String name) {
            return Optional.ofNullable(values.get(name));
        }

        /**
         * Resolves all expressions it can (nested up to ten levels); unknown ones stay as written.
         */
        String resolve(String text) {
            String current = text;
            for (int depth = 0; depth < 10 && current.contains("${"); depth++) {
                Matcher m = EXPRESSION.matcher(current);
                StringBuilder sb = new StringBuilder();
                boolean changed = false;
                while (m.find()) {
                    String value = values.get(m.group(1));
                    if (value != null) {
                        changed = true;
                    }
                    m.appendReplacement(
                            sb, Matcher.quoteReplacement(value != null ? value : m.group()));
                }
                m.appendTail(sb);
                current = sb.toString();
                if (!changed) {
                    break;
                }
            }
            return current;
        }

        /** Returns the property name if the text is exactly one expression {@code ${name}}. */
        static Optional<String> singleExpression(String text) {
            Matcher m = EXPRESSION.matcher(text.trim());
            return m.matches() ? Optional.of(m.group(1)) : Optional.empty();
        }
    }

    /**
     * An external (non-project) ancestor POM read from the local repository.
     *
     * @param coordinates {@code groupId:artifactId:version}
     * @param doc the parsed POM
     */
    record ExternalPom(String coordinates, XmlDocument doc) {}

    /**
     * The project's POMs as Maven 4 discovers them: the root POM, every module/subproject reached
     * from it (profiles included), discovered subprojects of 4.1.0 aggregators, and local parents.
     * POMs outside this set (e.g. integration-test projects under src/it) are never touched.
     */
    static final class PomIndex {
        private final ProjectState state;
        private final Map<String, Pom> poms;
        private final Map<String, String> localParentPaths;
        private final Map<String, String> userProperties;

        private PomIndex(
                ProjectState state,
                Map<String, Pom> poms,
                Map<String, String> localParentPaths,
                Map<String, String> userProperties) {
            this.state = state;
            this.poms = poms;
            this.localParentPaths = localParentPaths;
            this.userProperties = userProperties;
        }

        /** Discovers and parses the project's POMs. */
        static PomIndex build(ProjectState state) {
            Map<String, Pom> poms = new LinkedHashMap<>();
            Map<String, String> parents = new HashMap<>();
            Deque<String> queue = new ArrayDeque<>(List.of("pom.xml"));
            while (!queue.isEmpty()) {
                String path = queue.removeFirst();
                if (poms.containsKey(path) || state.file(path).isEmpty()) {
                    continue;
                }
                Pom pom = new Pom(path, state.file(path).get());
                poms.put(path, pom);
                queue.addAll(modulePaths(state, pom));
                localParentPath(state, pom)
                        .ifPresent(parentPath -> {
                            parents.put(path, parentPath);
                            queue.add(parentPath);
                        });
            }
            return new PomIndex(state, poms, parents, MavenConfig.userProperties(state));
        }

        private static List<String> modulePaths(ProjectState state, Pom pom) {
            List<String> result = new ArrayList<>();
            for (XmlElement module : pom.moduleEntries()) {
                moduleToPomPath(state, pom.directory(), module.text()).ifPresent(result::add);
            }
            if (pom.isModel410() && "pom".equals(pom.packaging()) && !pom.declaresSubprojects()) {
                result.addAll(discoveredSubprojects(state, pom.directory()).values());
            }
            return result;
        }

        /** Resolves a module/subproject entry to the POM file it denotes. */
        static Optional<String> moduleToPomPath(
                ProjectState state, String directory, String entry) {
            Optional<String> resolved = ProjectPaths.resolve(directory, entry);
            if (resolved.isEmpty()) {
                return Optional.empty();
            }
            String p = resolved.get();
            String pomPath = p.endsWith(".xml") ? p : ProjectPaths.join(p, "pom.xml");
            return state.exists(pomPath) ? Optional.of(pomPath) : Optional.empty();
        }

        /**
         * Returns the direct subdirectories containing a pom.xml, as Maven 4 discovers subprojects
         * (DefaultModelBuilder, 4.0.0-rc-7): directory name to POM path, sorted by name.
         */
        static Map<String, String> discoveredSubprojects(ProjectState state, String directory) {
            Map<String, String> result = new TreeMap<>();
            String prefix = directory.isEmpty() ? "" : directory + "/";
            for (String path : state.paths()) {
                if (path.startsWith(prefix) && path.endsWith("/pom.xml")) {
                    String rest = path.substring(prefix.length());
                    String[] parts = rest.split("/", -1);
                    if (parts.length == 2) {
                        result.put(parts[0], path);
                    }
                }
            }
            return result;
        }

        /**
         * Resolves the local parent like Maven 4: relativePath (default "..") pointing at a POM
         * inside the project whose groupId/artifactId match the declaration (or that declares no
         * coordinates, as allowed by 4.1.0 parent inference).
         */
        static Optional<String> localParentPath(ProjectState state, Pom pom) {
            Optional<ParentRef> parent = pom.parent();
            if (parent.isEmpty()) {
                return Optional.empty();
            }
            Optional<String> candidate = relativePathTarget(state, pom, parent.get());
            if (candidate.isEmpty() || state.file(candidate.get()).isEmpty()) {
                return Optional.empty();
            }
            Pom candidatePom = new Pom(candidate.get(), state.file(candidate.get()).get());
            return coordinatesMatch(parent.get(), candidatePom) ? candidate : Optional.empty();
        }

        /** Returns the POM path the parent's relativePath points to (without checking it). */
        static Optional<String> relativePathTarget(ProjectState state, Pom pom, ParentRef parent) {
            String relative = parent.relativePath().orElse("..");
            if (relative.isBlank()) {
                return Optional.empty();
            }
            Optional<String> resolved = ProjectPaths.resolve(pom.directory(), relative);
            if (resolved.isEmpty()) {
                return Optional.empty();
            }
            String p = resolved.get();
            return Optional.of(p.endsWith(".xml") ? p : ProjectPaths.join(p, "pom.xml"));
        }

        /** Returns whether a parent declaration matches a POM by groupId and artifactId. */
        static boolean coordinatesMatch(ParentRef parent, Pom candidate) {
            Optional<String> candidateGroup =
                    candidate.groupId().or(() -> candidate.parent().flatMap(ParentRef::groupId));
            boolean groupOk = parent.groupId().isEmpty() || parent.groupId().equals(candidateGroup);
            boolean artifactOk =
                    parent.artifactId().isEmpty()
                            || parent.artifactId().equals(candidate.artifactId());
            return groupOk && artifactOk;
        }

        /** Returns all project POMs in discovery order (root first). */
        List<Pom> all() {
            return List.copyOf(poms.values());
        }

        /** Returns the POM at a path. */
        Optional<Pom> get(String path) {
            return Optional.ofNullable(poms.get(path));
        }

        /** Returns the root POM. */
        Pom root() {
            return poms.get("pom.xml");
        }

        /** Returns whether a path is one of the project POMs. */
        boolean contains(String path) {
            return poms.containsKey(path);
        }

        /** Returns the local parent of a POM. */
        Optional<Pom> localParent(Pom pom) {
            return Optional.ofNullable(localParentPaths.get(pom.path())).map(poms::get);
        }

        /** Returns the local ancestors, nearest first. */
        List<Pom> localAncestors(Pom pom) {
            List<Pom> result = new ArrayList<>();
            Optional<Pom> current = localParent(pom);
            while (current.isPresent() && !result.contains(current.get())) {
                result.add(current.get());
                current = localParent(current.get());
            }
            return result;
        }

        /**
         * Returns the topmost local POM of a POM's parent chain (the POM itself if it has none).
         */
        Pom localTop(Pom pom) {
            List<Pom> ancestors = localAncestors(pom);
            return ancestors.isEmpty() ? pom : ancestors.get(ancestors.size() - 1);
        }

        /** Returns the effective groupId (own, declared parent's, or inferred local parent's). */
        Optional<String> groupId(Pom pom) {
            return pom.groupId()
                    .or(() -> pom.parent().flatMap(ParentRef::groupId))
                    .or(() -> localParent(pom).flatMap(this::groupId));
        }

        /** Returns the effective version (own, declared parent's, or inferred local parent's). */
        Optional<String> version(Pom pom) {
            return pom.version()
                    .or(() -> pom.parent().flatMap(ParentRef::version))
                    .or(() -> localParent(pom).flatMap(this::version));
        }

        /** Returns the effective {@code groupId:artifactId}. */
        Optional<String> key(Pom pom) {
            return groupId(pom).flatMap(g -> pom.artifactId().map(a -> g + ":" + a));
        }

        /** Returns the project POM with the given groupId and artifactId. */
        Optional<Pom> byKey(String groupId, String artifactId) {
            return poms.values().stream()
                    .filter(p -> key(p).equals(Optional.of(groupId + ":" + artifactId)))
                    .findFirst();
        }

        /** Returns the project POMs with the given artifactId (any groupId). */
        List<Pom> byArtifactId(String artifactId) {
            return poms.values().stream()
                    .filter(p -> p.artifactId().equals(Optional.of(artifactId)))
                    .toList();
        }

        /**
         * Returns the external ancestors of a POM (beyond its local top), read from the local
         * repository; stops at the first one that is unavailable.
         */
        List<ExternalPom> externalChain(Pom pom) {
            Pom top = localTop(pom);
            List<ExternalPom> chain = new ArrayList<>();
            Optional<ParentRef> parent =
                    localParent(top).isPresent() ? Optional.empty() : top.parent();
            PropertyResolver resolver = new PropertyResolver(localProperties(top));
            for (int depth = 0; parent.isPresent() && depth < 20; depth++) {
                ParentRef ref = parent.get();
                if (ref.groupId().isEmpty()
                        || ref.artifactId().isEmpty()
                        || ref.version().isEmpty()) {
                    break;
                }
                String version = resolver.resolve(ref.version().get());
                String coords = ref.groupId().get() + ":" + ref.artifactId().get() + ":" + version;
                Optional<String> text =
                        state.externalPoms()
                                .read(ref.groupId().get(), ref.artifactId().get(), version);
                if (text.isEmpty()) {
                    break;
                }
                XmlDocument doc = XmlDocument.parse(text.get(), coords);
                chain.add(new ExternalPom(coords, doc));
                parent =
                        doc.root()
                                .child("parent")
                                .map(p ->
                                        new ParentRef(
                                                p.childText("groupId"),
                                                p.childText("artifactId"),
                                                p.childText("version"),
                                                Optional.empty()));
            }
            return chain;
        }

        /**
         * Returns the coordinates of the first external parent that could not be read, if the POM
         * has an external parent chain that is incomplete.
         */
        Optional<String> missingExternalParent(Pom pom) {
            Pom top = localTop(pom);
            if (top.parent().isEmpty() || localParent(top).isPresent()) {
                return Optional.empty();
            }
            List<ExternalPom> chain = externalChain(pom);
            Optional<ParentRef> next =
                    chain.isEmpty()
                            ? top.parent()
                            : chain.get(chain.size() - 1)
                                    .doc()
                                    .root()
                                    .child("parent")
                                    .map(p ->
                                            new ParentRef(
                                                    p.childText("groupId"),
                                                    p.childText("artifactId"),
                                                    p.childText("version"),
                                                    Optional.empty()));
            return next.map(ref ->
                    ref.groupId().orElse("?")
                            + ":"
                            + ref.artifactId().orElse("?")
                            + ":"
                            + ref.version().orElse("?"));
        }

        /**
         * Returns properties of a POM and its local ancestors (nearest wins) plus user properties.
         */
        private Map<String, String> localProperties(Pom pom) {
            Map<String, String> result = new HashMap<>();
            List<Pom> chain = new ArrayList<>(localAncestors(pom));
            Collections.reverse(chain);
            chain.add(pom);
            for (Pom p : chain) {
                result.putAll(p.properties());
            }
            addProjectValues(result, pom);
            result.putAll(userProperties);
            return result;
        }

        /**
         * Returns a resolver for a POM: user properties, then the POM's own and inherited
         * properties (local chain, then external chain), then project values.
         */
        PropertyResolver properties(Pom pom) {
            Map<String, String> result = new HashMap<>();
            List<ExternalPom> external = new ArrayList<>(externalChain(pom));
            Collections.reverse(external);
            for (ExternalPom ext : external) {
                ext.doc()
                        .root()
                        .child("properties")
                        .ifPresent(p -> p.children().forEach(c -> result.put(c.name(), c.text())));
            }
            result.putAll(localProperties(pom));
            return new PropertyResolver(result);
        }

        private void addProjectValues(Map<String, String> props, Pom pom) {
            version(pom).ifPresent(v -> props.put("project.version", v));
            groupId(pom).ifPresent(g -> props.put("project.groupId", g));
            pom.artifactId().ifPresent(a -> props.put("project.artifactId", a));
            pom.parent()
                    .flatMap(ParentRef::version)
                    .ifPresent(v -> props.put("project.parent.version", v));
        }

        /** Returns the project POMs whose local parent is the given POM. */
        List<Pom> localChildren(Pom pom) {
            return poms.values().stream()
                    .filter(p -> localParent(p).map(pp -> pp.equals(pom)).orElse(false))
                    .toList();
        }
    }

    /**
     * Reads {@code .mvn/maven.config}. Since Maven 3.9 and in Maven 4 every non-empty line that
     * does not start with '#' is exactly one command-line argument
     * (MavenParser.parseMavenConfigOptions, 4.0.0-rc-7).
     */
    static final class MavenConfig {
        static final String PATH = ".mvn/maven.config";

        private MavenConfig() {}

        /** Returns the arguments of a maven.config text (one per line, comments skipped). */
        static List<String> arguments(String text) {
            return text.lines()
                    .map(String::strip)
                    .filter(l -> !l.isEmpty() && !l.startsWith("#"))
                    .toList();
        }

        /** Returns the -D properties declared in .mvn/maven.config. */
        static Map<String, String> userProperties(ProjectState state) {
            Map<String, String> props = new HashMap<>();
            for (String argument : arguments(state.text(PATH).orElse(""))) {
                if (argument.startsWith("-D") && argument.length() > 2) {
                    String def = argument.substring(2);
                    int eq = def.indexOf('=');
                    props.put(
                            eq < 0 ? def : def.substring(0, eq),
                            eq < 0 ? "true" : def.substring(eq + 1));
                }
            }
            return props;
        }
    }

    /** Splits a user-supplied command (e.g. --maven3-cmd) into words; quotes group words. */
    static final class CommandLine {
        private static final Pattern WORD = Pattern.compile("\"([^\"]*)\"|'([^']*)'|(\\S+)");

        private CommandLine() {}

        /** Returns the words of a command string. */
        static List<String> split(String command) {
            List<String> words = new ArrayList<>();
            Matcher m = WORD.matcher(command);
            while (m.find()) {
                words.add(
                        m.group(1) != null
                                ? m.group(1)
                                : m.group(2) != null ? m.group(2) : m.group(3));
            }
            return words;
        }
    }

    /**
     * Per-project Java requirements: the minimum JDK that can run the migrated build, and the
     * lowest compilation target that JDK still supports.
     *
     * @param buildJdk minimum JDK to run the build
     * @param reasons why (one entry per contributing factor, highest first)
     * @param toolchains whether maven-toolchains-plugin selects a separate compile JDK
     * @param minimumSourceLevel lowest --source/--release accepted by {@code buildJdk}
     */
    record JavaRequirement(
            int buildJdk, List<String> reasons, boolean toolchains, int minimumSourceLevel) {

        /** Analyses the state; see {@link PluginCatalog#JAVA_REQUIREMENTS} for plugin data. */
        static JavaRequirement analyze(ProjectState state) {
            PomIndex index = state.poms();
            boolean toolchains = index.all().stream().anyMatch(JavaRequirement::usesToolchains);
            List<Need> needs = new ArrayList<>();
            needs.add(
                    new Need(
                            Target.MAVEN_MIN_JAVA,
                            "Maven "
                                    + Target.MAVEN_VERSION
                                    + " requires Java "
                                    + Target.MAVEN_MIN_JAVA));
            for (Pom pom : index.all()) {
                PropertyResolver props = index.properties(pom);
                if (!toolchains) {
                    needs.addAll(compileNeeds(pom, props));
                }
                needs.addAll(pluginNeeds(pom, props));
            }
            int jdk = needs.stream().mapToInt(Need::java).max().orElse(Target.MAVEN_MIN_JAVA);
            List<String> reasons = new ArrayList<>();
            needs.stream()
                    .filter(n -> n.java() > Target.MAVEN_MIN_JAVA)
                    .sorted((a, b) -> Integer.compare(b.java(), a.java()))
                    .forEach(n -> reasons.add(n.reason()));
            reasons.add(needs.get(0).reason());
            return new JavaRequirement(
                    jdk, List.copyOf(reasons), toolchains, JavaVersions.minimumSourceLevel(jdk));
        }

        /** One factor that requires a Java version, with a human-readable reason. */
        private record Need(int java, String reason) {}

        private static boolean usesToolchains(Pom pom) {
            return pom.plugins().stream()
                    .anyMatch(
                            p -> !p.managed() && "maven-toolchains-plugin".equals(p.artifactId()));
        }

        /** The build JDK must be able to compile for the declared release/source/target. */
        private static List<Need> compileNeeds(Pom pom, PropertyResolver props) {
            List<Need> needs = new ArrayList<>();
            for (CompileLevel level : CompileLevel.find(pom)) {
                JavaVersions.feature(props.resolve(level.value()))
                        .ifPresent(f ->
                                needs.add(
                                        new Need(
                                                f,
                                                pom.path()
                                                        + " compiles for Java "
                                                        + f
                                                        + " ("
                                                        + level.description()
                                                        + ")")));
            }
            return needs;
        }

        /** Plugin versions with a known Java requirement (PluginCatalog.JAVA_REQUIREMENTS). */
        private static List<Need> pluginNeeds(Pom pom, PropertyResolver props) {
            List<Need> needs = new ArrayList<>();
            for (PluginRef plugin : pom.plugins()) {
                Optional<String> version = plugin.version().map(props::resolve);
                int required =
                        version.map(v -> PluginCatalog.requiredJava(plugin.key(), v)).orElse(0);
                if (required > 0) {
                    needs.add(
                            new Need(
                                    required,
                                    plugin.key()
                                            + ":"
                                            + version.get()
                                            + " requires Java "
                                            + required));
                }
            }
            return needs;
        }
    }

    /**
     * A compilation level declaration (release, source or target) in a POM.
     *
     * @param element the element holding the value
     * @param value the raw value (may be an expression)
     * @param description e.g. "property maven.compiler.release"
     */
    record CompileLevel(XmlElement element, String value, String description) {
        private static final List<String> PROPERTIES =
                List.of(
                        "maven.compiler.release",
                        "maven.compiler.source",
                        "maven.compiler.target",
                        "maven.compiler.testRelease",
                        "maven.compiler.testSource",
                        "maven.compiler.testTarget");
        private static final List<String> CONFIG =
                List.of("release", "source", "target", "testRelease", "testSource", "testTarget");

        /**
         * Finds the compile levels declared in a POM: properties and compiler plugin configuration.
         */
        static List<CompileLevel> find(Pom pom) {
            List<CompileLevel> result = new ArrayList<>();
            for (XmlElement base : pom.modelBases()) {
                base.child("properties")
                        .ifPresent(props -> {
                            for (String name : PROPERTIES) {
                                props.child(name)
                                        .ifPresent(e ->
                                                result.add(
                                                        new CompileLevel(
                                                                e, e.text(), "property " + name)));
                            }
                        });
            }
            for (PluginRef plugin : pom.plugins()) {
                if (!"maven-compiler-plugin".equals(plugin.artifactId())) {
                    continue;
                }
                List<XmlElement> configs = new ArrayList<>();
                plugin.element().child("configuration").ifPresent(configs::add);
                plugin.element()
                        .child("executions")
                        .ifPresent(ex ->
                                ex.children("execution")
                                        .forEach(e ->
                                                e.child("configuration").ifPresent(configs::add)));
                for (XmlElement config : configs) {
                    for (String name : CONFIG) {
                        config.child(name)
                                .ifPresent(e ->
                                        result.add(
                                                new CompileLevel(
                                                        e,
                                                        e.text(),
                                                        "maven-compiler-plugin <" + name + ">")));
                    }
                }
            }
            return result;
        }
    }

    // =============================================================================================
    // 7. XML - lossless reading and span-based editing
    //
    // Why not javax.xml (DOM/StAX)? Those parsers drop or normalise the XML declaration, attribute
    // quoting and order, whitespace inside tags, entity references and (with a Transformer) the
    // indentation. Here the document is kept as the original string; the parser only records the
    // character offsets of elements and attributes, and edits replace exact spans of that string.
    // Everything outside an edited span therefore stays byte-identical.
    // =============================================================================================

    /** Thrown for XML that cannot be read; carries a human-readable location. */
    static final class XmlParseException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        XmlParseException(String message) {
            super(message);
        }
    }

    /**
     * One attribute of a start tag.
     *
     * @param name the qualified attribute name as written (e.g. {@code xsi:schemaLocation})
     * @param value the attribute value with entity references decoded
     * @param start offset of the first character of the attribute name
     * @param valueStart offset of the first character inside the quotes
     * @param valueEnd offset of the closing quote
     */
    record XmlAttribute(String name, String value, int start, int valueStart, int valueEnd) {}

    /**
     * An element of a parsed document with the offsets needed for editing. Instances are created by
     * {@link XmlDocument#parse} and are immutable afterwards.
     */
    static final class XmlElement {
        private final XmlDocument document;
        private final XmlElement parent;
        private final String name;
        private final int start;
        private final List<XmlAttribute> attributes = new ArrayList<>();
        private final List<XmlElement> children = new ArrayList<>();
        private int startTagEnd;
        private int contentEnd;
        private int end;
        private boolean selfClosing;

        /** Creates an element; offsets other than {@code start} are filled in by the parser. */
        XmlElement(XmlDocument document, XmlElement parent, String name, int start) {
            this.document = document;
            this.parent = parent;
            this.name = name;
            this.start = start;
        }

        /** Returns the element name as written. */
        String name() {
            return name;
        }

        /** Returns the parent element, empty for the root. */
        Optional<XmlElement> parent() {
            return Optional.ofNullable(parent);
        }

        /** Returns the offset of {@code <}. */
        int start() {
            return start;
        }

        /** Returns the offset just after the {@code >} of the start tag. */
        int startTagEnd() {
            return startTagEnd;
        }

        /**
         * Returns the offset of the {@code <} of the end tag (equals startTagEnd if self-closing).
         */
        int contentEnd() {
            return contentEnd;
        }

        /** Returns the offset just after the element (after the end tag). */
        int end() {
            return end;
        }

        /** Returns whether the element was written as {@code <name/>}. */
        boolean selfClosing() {
            return selfClosing;
        }

        /** Returns the owning document. */
        XmlDocument document() {
            return document;
        }

        /** Returns the attributes in document order. */
        List<XmlAttribute> attributes() {
            return Collections.unmodifiableList(attributes);
        }

        /** Returns the attribute with the given qualified name. */
        Optional<XmlAttribute> attribute(String qualifiedName) {
            return attributes.stream().filter(a -> a.name().equals(qualifiedName)).findFirst();
        }

        /** Returns all child elements in document order. */
        List<XmlElement> children() {
            return Collections.unmodifiableList(children);
        }

        /** Returns the child elements with the given name in document order. */
        List<XmlElement> children(String childName) {
            return children.stream().filter(c -> c.name.equals(childName)).toList();
        }

        /** Returns the first child element with the given name. */
        Optional<XmlElement> child(String childName) {
            return children.stream().filter(c -> c.name.equals(childName)).findFirst();
        }

        /** Follows a path of child names, e.g. {@code child("build", "plugins")}. */
        Optional<XmlElement> child(String first, String... more) {
            Optional<XmlElement> current = child(first);
            for (String next : more) {
                current = current.flatMap(e -> e.child(next));
            }
            return current;
        }

        /** Returns the trimmed text of the named child, or empty if absent or blank. */
        Optional<String> childText(String childName) {
            return child(childName).map(XmlElement::text).filter(t -> !t.isEmpty());
        }

        /** Returns the raw characters between the start and end tag. */
        String rawContent() {
            return document.text().substring(startTagEnd, contentEnd);
        }

        /**
         * Returns the decoded, trimmed text content (text and CDATA, comments skipped). For an
         * element with child elements this is the concatenation of its direct text only.
         */
        String text() {
            return XmlText.decodeContent(rawContent()).trim();
        }

        /** Returns the element's source text including its tags. */
        String source() {
            return document.text().substring(start, end);
        }

        /** Returns the slash-separated path from the root, e.g. {@code project/build/plugins}. */
        String path() {
            return parent == null ? name : parent.path() + "/" + name;
        }

        /** Returns all descendant elements (depth-first, document order), excluding this one. */
        List<XmlElement> descendants() {
            List<XmlElement> result = new ArrayList<>();
            for (XmlElement child : children) {
                result.add(child);
                result.addAll(child.descendants());
            }
            return result;
        }

        @Override
        public String toString() {
            return "<" + name + "> at offset " + start;
        }
    }

    /** XML text decoding and encoding helpers. */
    static final class XmlText {
        /** One part of element content: CDATA (group 1), comment/PI/tag, or text (group 2). */
        private static final Pattern CONTENT_PART =
                Pattern.compile(
                        "<!\\[CDATA\\[(.*?)(?:]]>|$)|<!--.*?(?:-->|$)|<[^>]*>?|([^<]+)",
                        Pattern.DOTALL);

        private static final Pattern ENTITY =
                Pattern.compile("&(#x[0-9a-fA-F]+|#[0-9]+|lt|gt|amp|quot|apos);");

        private XmlText() {}

        /** Decodes the five predefined entities and character references; others are kept. */
        static String decodeEntities(String raw) {
            if (raw.indexOf('&') < 0) {
                return raw;
            }
            Matcher m = ENTITY.matcher(raw);
            StringBuilder sb = new StringBuilder();
            while (m.find()) {
                String e = m.group(1);
                String replacement =
                        switch (e) {
                            case "lt" -> "<";
                            case "gt" -> ">";
                            case "amp" -> "&";
                            case "quot" -> "\"";
                            case "apos" -> "'";
                            default ->
                                    e.startsWith("#x")
                                            ? new String(
                                                    Character.toChars(
                                                            Integer.parseInt(e.substring(2), 16)))
                                            : new String(
                                                    Character.toChars(
                                                            Integer.parseInt(e.substring(1))));
                        };
                m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
            }
            m.appendTail(sb);
            return sb.toString();
        }

        /**
         * Decodes element content: text and CDATA are kept, comments, PIs and child tags dropped.
         */
        static String decodeContent(String raw) {
            StringBuilder sb = new StringBuilder();
            Matcher m = CONTENT_PART.matcher(raw);
            while (m.find()) {
                if (m.group(1) != null) {
                    sb.append(m.group(1));
                } else if (m.group(2) != null) {
                    sb.append(decodeEntities(m.group(2)));
                }
            }
            return sb.toString();
        }

        /** Escapes text for use as element content. */
        static String escapeText(String text) {
            return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        }

        /** Escapes text for use inside a double-quoted attribute value. */
        static String escapeAttribute(String text) {
            return escapeText(text).replace("\"", "&quot;");
        }
    }

    /**
     * A parsed XML document: the original text plus an element tree with offsets. Formatting
     * conventions (line ending, indentation unit) are detected once for use by edits.
     */
    static final class XmlDocument {
        private final String text;
        private final String lineEnding;
        private XmlElement root;

        private XmlDocument(String text) {
            this.text = text;
            this.lineEnding = LineEndings.detect(text);
        }

        /**
         * Parses the text. Supports the XML declaration, processing instructions, comments, CDATA,
         * a DOCTYPE (skipped), elements and attributes. Namespace prefixes are kept as part of the
         * name. Fails on malformed input instead of guessing.
         *
         * @param text the document text
         * @param description used in error messages (usually the file path)
         * @return the parsed document
         * @throws XmlParseException if the text is not well-formed
         */
        static XmlDocument parse(String text, String description) {
            XmlDocument doc = new XmlDocument(text);
            doc.root = new XmlParser(doc, description).parseRoot();
            return doc;
        }

        /** Returns the original text. */
        String text() {
            return text;
        }

        /** Returns the root element. */
        XmlElement root() {
            return root;
        }

        /** Returns the dominant line ending of the document. */
        String lineEnding() {
            return lineEnding;
        }

        /** Returns the offset of the start of the line containing {@code offset}. */
        int lineStart(int offset) {
            int nl = text.lastIndexOf('\n', offset - 1);
            return nl + 1;
        }

        /** Returns the 1-based line number of an offset (for messages). */
        int lineOf(int offset) {
            int line = 1;
            for (int i = 0; i < offset && i < text.length(); i++) {
                if (text.charAt(i) == '\n') {
                    line++;
                }
            }
            return line;
        }

        /** Returns the leading whitespace of the line on which the element starts. */
        String indentOf(XmlElement element) {
            int ls = lineStart(element.start());
            int i = ls;
            while (i < text.length() && (text.charAt(i) == ' ' || text.charAt(i) == '\t')) {
                i++;
            }
            return text.substring(ls, i);
        }

        /**
         * Returns the indentation unit: the indentation of the root's first child if it starts on
         * its own line, a tab if that indentation uses tabs, otherwise four spaces.
         */
        String indentUnit() {
            for (XmlElement child : root.children()) {
                String indent = indentOf(child);
                String rootIndent = indentOf(root);
                if (indent.startsWith(rootIndent) && indent.length() > rootIndent.length()) {
                    String unit = indent.substring(rootIndent.length());
                    return unit.contains("\t") ? "\t" : unit;
                }
            }
            return "    ";
        }

        /** Returns whether the element is the only thing on its line(s) apart from whitespace. */
        boolean standsOnOwnLine(XmlElement element) {
            int ls = lineStart(element.start());
            return text.substring(ls, element.start()).isBlank();
        }
    }

    /** Recursive-descent XML reader used by {@link XmlDocument#parse}. */
    private static final class XmlParser {
        private final XmlDocument doc;
        private final String text;
        private final String description;
        private int pos;

        XmlParser(XmlDocument doc, String description) {
            this.doc = doc;
            this.text = doc.text();
            this.description = description;
        }

        XmlElement parseRoot() {
            if (text.startsWith("﻿")) {
                pos = 1;
            }
            skipMisc();
            if (pos >= text.length() || text.charAt(pos) != '<') {
                throw error("expected the root element");
            }
            XmlElement root = parseElement(null);
            skipMisc();
            if (pos < text.length()) {
                throw error("unexpected content after the root element");
            }
            return root;
        }

        private void skipMisc() {
            while (pos < text.length()) {
                char c = text.charAt(pos);
                if (Character.isWhitespace(c)) {
                    pos++;
                } else if (text.startsWith("<?", pos)) {
                    pos = expectEnd("?>", "processing instruction");
                } else if (text.startsWith("<!--", pos)) {
                    pos = expectEnd("-->", "comment");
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
                } else if (c == '>' && depth <= 0) {
                    return;
                }
            }
            throw error("unterminated DOCTYPE");
        }

        private int expectEnd(String terminator, String what) {
            int close = text.indexOf(terminator, pos);
            if (close < 0) {
                throw error("unterminated " + what);
            }
            return close + terminator.length();
        }

        private XmlElement parseElement(XmlElement parent) {
            int start = pos;
            pos++; // '<'
            String name = readName();
            XmlElement element = new XmlElement(doc, parent, name, start);
            readAttributes(element);
            if (text.startsWith("/>", pos)) {
                pos += 2;
                element.selfClosing = true;
                element.startTagEnd = pos;
                element.contentEnd = pos;
                element.end = pos;
                return element;
            }
            if (pos >= text.length() || text.charAt(pos) != '>') {
                throw error("malformed start tag <" + name + ">");
            }
            pos++;
            element.startTagEnd = pos;
            parseContent(element);
            return element;
        }

        private void parseContent(XmlElement element) {
            while (true) {
                int lt = text.indexOf('<', pos);
                if (lt < 0) {
                    throw error("missing end tag </" + element.name + ">");
                }
                pos = lt;
                if (text.startsWith("</", pos)) {
                    parseEndTag(element);
                    return;
                }
                if (!skipNonElement()) {
                    element.children.add(parseElement(element));
                }
            }
        }

        /** Skips a comment, CDATA section or PI at the cursor; false if an element starts there. */
        private boolean skipNonElement() {
            if (text.startsWith("<!--", pos)) {
                pos = expectEnd("-->", "comment");
            } else if (text.startsWith("<![CDATA[", pos)) {
                pos = expectEnd("]]>", "CDATA section");
            } else if (text.startsWith("<?", pos)) {
                pos = expectEnd("?>", "processing instruction");
            } else {
                return false;
            }
            return true;
        }

        private void parseEndTag(XmlElement element) {
            element.contentEnd = pos;
            pos += 2;
            String endName = readName();
            skipWhitespace();
            if (!endName.equals(element.name)) {
                throw error("end tag </" + endName + "> does not match <" + element.name + ">");
            }
            if (pos >= text.length() || text.charAt(pos) != '>') {
                throw error("malformed end tag </" + endName + ">");
            }
            pos++;
            element.end = pos;
        }

        private void readAttributes(XmlElement element) {
            while (true) {
                skipWhitespace();
                if (pos >= text.length()) {
                    throw error("unterminated start tag <" + element.name + ">");
                }
                if (text.charAt(pos) == '>' || text.startsWith("/>", pos)) {
                    return;
                }
                element.attributes.add(readAttribute(pos));
            }
        }

        /** Reads {@code name="value"} (or single quotes) starting at {@code attrStart}. */
        private XmlAttribute readAttribute(int attrStart) {
            String attrName = readName();
            skipWhitespace();
            if (pos >= text.length() || text.charAt(pos) != '=') {
                throw error("attribute " + attrName + " has no value");
            }
            pos++;
            skipWhitespace();
            char quote = pos < text.length() ? text.charAt(pos) : 0;
            if (quote != '"' && quote != '\'') {
                throw error("attribute " + attrName + " value is not quoted");
            }
            int valueStart = pos + 1;
            int valueEnd = text.indexOf(quote, valueStart);
            if (valueEnd < 0) {
                throw error("unterminated attribute value of " + attrName);
            }
            pos = valueEnd + 1;
            String value = XmlText.decodeEntities(text.substring(valueStart, valueEnd));
            return new XmlAttribute(attrName, value, attrStart, valueStart, valueEnd);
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

        private XmlParseException error(String message) {
            return new XmlParseException(
                    description + ": malformed XML at line " + doc.lineOf(pos) + ": " + message);
        }
    }

    /**
     * A set of non-overlapping replacements on a string. Edits are collected and applied at once;
     * overlapping edits indicate a bug in a rule and fail loudly.
     */
    static final class TextEdits {
        private final String text;
        private final List<Edit> edits = new ArrayList<>();

        private record Edit(int start, int end, String replacement, int order) {}

        /** Creates an empty edit set for the given text. */
        TextEdits(String text) {
            this.text = text;
        }

        /** Replaces the characters {@code [start, end)}. */
        TextEdits replace(int start, int end, String replacement) {
            if (start < 0 || end < start || end > text.length()) {
                throw new IllegalArgumentException("invalid edit range " + start + ".." + end);
            }
            edits.add(new Edit(start, end, replacement, edits.size()));
            return this;
        }

        /** Inserts text at an offset. Several inserts at one offset keep their call order. */
        TextEdits insert(int offset, String insertion) {
            return replace(offset, offset, insertion);
        }

        /** Returns whether no edit was recorded. */
        boolean isEmpty() {
            return edits.isEmpty();
        }

        /** Applies all edits and returns the new text. */
        String apply() {
            List<Edit> sorted = new ArrayList<>(edits);
            sorted.sort((a, b) ->
                    a.start() != b.start()
                            ? Integer.compare(a.start(), b.start())
                            : Integer.compare(a.order(), b.order()));
            StringBuilder sb = new StringBuilder(text.length() + 256);
            int cursor = 0;
            for (Edit e : sorted) {
                if (e.start() < cursor) {
                    throw new IllegalStateException(
                            "overlapping text edits at offset " + e.start());
                }
                sb.append(text, cursor, e.start()).append(e.replacement());
                cursor = e.end();
            }
            sb.append(text, cursor, text.length());
            return sb.toString();
        }
    }

    /**
     * A small XML fragment to insert, rendered with the target document's indentation and line
     * ending. Either a text element ({@code <name>text</name>}) or a container of children.
     *
     * @param name element name
     * @param text text content (escaped when rendered), empty for containers
     * @param children child fragments
     */
    record XmlSnippet(String name, String text, List<XmlSnippet> children) {

        /** Creates {@code <name>text</name>}. */
        static XmlSnippet text(String name, String text) {
            return new XmlSnippet(name, text, List.of());
        }

        /** Creates a container element with the given children. */
        static XmlSnippet of(String name, XmlSnippet... children) {
            return new XmlSnippet(name, "", List.of(children));
        }

        /** Creates a container element with the given children. */
        static XmlSnippet of(String name, List<XmlSnippet> children) {
            return new XmlSnippet(name, "", List.copyOf(children));
        }

        /** Renders the snippet; the first line is not indented (the caller positions it). */
        String render(String indent, String unit, String lineEnding) {
            if (children.isEmpty()) {
                return "<" + name + ">" + XmlText.escapeText(text) + "</" + name + ">";
            }
            StringBuilder sb = new StringBuilder("<").append(name).append('>');
            for (XmlSnippet child : children) {
                sb.append(lineEnding)
                        .append(indent)
                        .append(unit)
                        .append(child.render(indent + unit, unit, lineEnding));
            }
            return sb.append(lineEnding)
                    .append(indent)
                    .append("</")
                    .append(name)
                    .append('>')
                    .toString();
        }
    }

    /**
     * Formatting-preserving edit operations on a parsed document. Each method records edits in a
     * {@link TextEdits}; nothing outside the affected spans changes.
     */
    static final class XmlEdit {
        private XmlEdit() {}

        /**
         * Removes an element. When it stands on its own line(s) the whole line(s) including the
         * line break are removed, so no blank line remains; otherwise just the element and the
         * whitespace directly before it.
         */
        static void remove(TextEdits edits, XmlElement element) {
            XmlDocument doc = element.document();
            String text = doc.text();
            int from = element.start();
            int to = element.end();
            if (doc.standsOnOwnLine(element)) {
                int lineEnd = indexOfLineEnd(text, to);
                if (text.substring(to, lineEnd).isBlank()) {
                    from = doc.lineStart(element.start());
                    to = lineEnd < text.length() ? lineEnd + 1 : lineEnd;
                }
            } else {
                while (from > 0
                        && (text.charAt(from - 1) == ' ' || text.charAt(from - 1) == '\t')) {
                    from--;
                }
            }
            edits.replace(from, to, "");
        }

        private static int indexOfLineEnd(String text, int from) {
            int nl = text.indexOf('\n', from);
            return nl < 0 ? text.length() : nl;
        }

        /**
         * Replaces the text of an element without child elements. Whitespace around the old value
         * inside the tags is kept; a self-closing element is expanded.
         */
        static void setText(TextEdits edits, XmlElement element, String value) {
            String escaped = XmlText.escapeText(value);
            if (element.selfClosing()) {
                int slash = element.document().text().lastIndexOf("/>", element.end());
                edits.replace(slash, element.end(), ">" + escaped + "</" + element.name() + ">");
                return;
            }
            String raw = element.rawContent();
            int lead = 0;
            while (lead < raw.length() && Character.isWhitespace(raw.charAt(lead))) {
                lead++;
            }
            int trail = raw.length();
            while (trail > lead && Character.isWhitespace(raw.charAt(trail - 1))) {
                trail--;
            }
            edits.replace(element.startTagEnd() + lead, element.startTagEnd() + trail, escaped);
        }

        /** Renames an element in its start and end tag. */
        static void rename(TextEdits edits, XmlElement element, String newName) {
            edits.replace(
                    element.start() + 1, element.start() + 1 + element.name().length(), newName);
            if (!element.selfClosing()) {
                int nameStart = element.contentEnd() + 2;
                edits.replace(nameStart, nameStart + element.name().length(), newName);
            }
        }

        /** Sets an attribute value, adding the attribute after the last one when absent. */
        static void setAttribute(TextEdits edits, XmlElement element, String name, String value) {
            Optional<XmlAttribute> existing = element.attribute(name);
            if (existing.isPresent()) {
                edits.replace(
                        existing.get().valueStart(),
                        existing.get().valueEnd(),
                        XmlText.escapeAttribute(value));
                return;
            }
            int insertAt =
                    element.attributes().isEmpty()
                            ? element.start() + 1 + element.name().length()
                            : element.attributes().get(element.attributes().size() - 1).valueEnd()
                                    + 1;
            edits.insert(insertAt, " " + name + "=\"" + XmlText.escapeAttribute(value) + "\"");
        }

        /** Removes an attribute together with the whitespace before it. */
        static void removeAttribute(TextEdits edits, XmlElement element, XmlAttribute attribute) {
            String text = element.document().text();
            int from = attribute.start();
            while (from > 0 && Character.isWhitespace(text.charAt(from - 1))) {
                from--;
            }
            edits.replace(from, attribute.valueEnd() + 1, "");
        }

        /**
         * Inserts a child element at a position. The indentation of existing children is reused;
         * without children one indentation unit is added to the parent's indentation. A
         * self-closing or empty parent is expanded.
         */
        static void insertChild(
                TextEdits edits, XmlElement parent, XmlSnippet snippet, Position position) {
            XmlDocument doc = parent.document();
            String nl = doc.lineEnding();
            String unit = doc.indentUnit();
            String parentIndent = doc.indentOf(parent);
            String childIndent =
                    parent.children().isEmpty()
                            ? parentIndent + unit
                            : doc.indentOf(parent.children().get(0));
            String rendered = snippet.render(childIndent, unit, nl);
            if (parent.selfClosing()) {
                int slash = doc.text().lastIndexOf("/>", parent.end());
                edits.replace(
                        slash,
                        parent.end(),
                        ">"
                                + nl
                                + childIndent
                                + rendered
                                + nl
                                + parentIndent
                                + "</"
                                + parent.name()
                                + ">");
            } else if (parent.children().isEmpty()) {
                if (parent.rawContent().isBlank()) {
                    edits.replace(
                            parent.startTagEnd(),
                            parent.contentEnd(),
                            nl + childIndent + rendered + nl + parentIndent);
                } else {
                    edits.insert(parent.startTagEnd(), nl + childIndent + rendered);
                }
            } else {
                insertAmongChildren(edits, parent, position, childIndent + rendered, nl);
            }
        }

        private static void insertAmongChildren(
                TextEdits edits,
                XmlElement parent,
                Position position,
                String indentedText,
                String nl) {
            List<XmlElement> children = parent.children();
            XmlElement anchor =
                    switch (position.kind()) {
                        case FIRST -> children.get(0);
                        case LAST -> children.get(children.size() - 1);
                        case AFTER, BEFORE -> position.sibling().orElseThrow();
                    };
            boolean before =
                    position.kind() == Position.Kind.FIRST
                            || position.kind() == Position.Kind.BEFORE;
            XmlDocument doc = parent.document();
            if (!before) {
                edits.insert(anchor.end(), nl + indentedText);
            } else if (doc.standsOnOwnLine(anchor)) {
                edits.insert(doc.lineStart(anchor.start()), indentedText + nl);
            } else {
                edits.insert(anchor.start(), indentedText.strip() + " ");
            }
        }
    }

    /**
     * Where to insert a child element.
     *
     * @param kind first, last, after or before a sibling
     * @param sibling the reference sibling for AFTER and BEFORE
     */
    record Position(Kind kind, Optional<XmlElement> sibling) {
        /** Position kinds. */
        enum Kind {
            FIRST,
            LAST,
            AFTER,
            BEFORE
        }

        /** As the last child. */
        static Position last() {
            return new Position(Kind.LAST, Optional.empty());
        }

        /** Right after a sibling. */
        static Position after(XmlElement sibling) {
            return new Position(Kind.AFTER, Optional.of(sibling));
        }

        /** Right before a sibling. */
        static Position before(XmlElement sibling) {
            return new Position(Kind.BEFORE, Optional.of(sibling));
        }

        /** Before the first child with one of the names, else last. */
        static Position beforeFirstOf(XmlElement parent, String... names) {
            Set<String> set = Set.of(names);
            return parent.children().stream()
                    .filter(c -> set.contains(c.name()))
                    .findFirst()
                    .map(Position::before)
                    .orElse(last());
        }
    }

    // =============================================================================================
    // 8. SUPPORT - text formats, versions, diff, JSON
    // =============================================================================================

    /** Line ending detection. */
    static final class LineEndings {
        private LineEndings() {}

        /**
         * Returns "\r\n" if CRLF line breaks dominate, otherwise "\n" (also for no line breaks).
         */
        static String detect(String text) {
            int crlf = 0;
            int lf = 0;
            for (int i = 0; i < text.length(); i++) {
                if (text.charAt(i) == '\n') {
                    if (i > 0 && text.charAt(i - 1) == '\r') {
                        crlf++;
                    } else {
                        lf++;
                    }
                }
            }
            return crlf > lf ? "\r\n" : "\n";
        }

        /** Converts all line breaks of a text to the given line ending. */
        static String convert(String text, String lineEnding) {
            String lf = text.replace("\r\n", "\n");
            return "\n".equals(lineEnding) ? lf : lf.replace("\n", lineEnding);
        }
    }

    /**
     * How a text file is stored on disk, so it can be written back the same way.
     *
     * @param charset the character encoding
     * @param bom whether the file starts with a byte-order mark
     */
    record TextFormat(Charset charset, boolean bom) {
        /** UTF-8 without BOM, used for files the script creates. */
        static final TextFormat UTF8 = new TextFormat(StandardCharsets.UTF_8, /* bom= */ false);
    }

    /**
     * The content of a text file as the rules see it.
     *
     * @param text the decoded text without BOM
     * @param format the on-disk encoding
     * @param executable whether the file is (or must become) executable
     */
    record FileContent(String text, TextFormat format, boolean executable) {

        /** Returns a copy with different text and the same format. */
        FileContent withText(String newText) {
            return new FileContent(newText, format, executable);
        }

        /**
         * Encodes the text with the original charset and BOM.
         *
         * @throws MigrationException if a character cannot be represented in the charset
         */
        byte[] encode(String path) {
            CharsetEncoder encoder =
                    format.charset()
                            .newEncoder()
                            .onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT);
            ByteBuffer buffer;
            try {
                buffer = encoder.encode(CharBuffer.wrap(text));
            } catch (CharacterCodingException e) {
                throw new MigrationException(
                        path + ": new content cannot be encoded as " + format.charset(), e);
            }
            byte[] bom = format.bom() ? TextCodec.bomFor(format.charset()) : new byte[0];
            byte[] out = new byte[bom.length + buffer.remaining()];
            System.arraycopy(bom, 0, out, 0, bom.length);
            buffer.get(out, bom.length, buffer.remaining());
            return out;
        }
    }

    /** Decoding of file bytes with BOM and XML-declaration awareness. */
    static final class TextCodec {
        private static final Pattern XML_ENCODING =
                Pattern.compile("<\\?xml[^>]*encoding\\s*=\\s*[\"']([A-Za-z0-9._:-]+)[\"']");
        private static final byte[] UTF8_BOM = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
        private static final byte[] UTF16LE_BOM = {(byte) 0xFF, (byte) 0xFE};
        private static final byte[] UTF16BE_BOM = {(byte) 0xFE, (byte) 0xFF};

        private TextCodec() {}

        /**
         * Decodes bytes strictly. The charset comes from the BOM, else (for XML) from the XML
         * declaration, else UTF-8.
         *
         * @return the content, or empty if the bytes are not valid text in that charset
         */
        static Optional<FileContent> decode(byte[] bytes, boolean xml, boolean executable) {
            Charset charset = StandardCharsets.UTF_8;
            boolean bom = false;
            int offset = 0;
            if (startsWith(bytes, UTF8_BOM)) {
                bom = true;
                offset = 3;
            } else if (startsWith(bytes, UTF16LE_BOM)) {
                charset = StandardCharsets.UTF_16LE;
                bom = true;
                offset = 2;
            } else if (startsWith(bytes, UTF16BE_BOM)) {
                charset = StandardCharsets.UTF_16BE;
                bom = true;
                offset = 2;
            } else if (xml) {
                charset = declaredXmlCharset(bytes).orElse(StandardCharsets.UTF_8);
            }
            CharsetDecoder decoder =
                    charset.newDecoder()
                            .onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT);
            try {
                String text =
                        decoder.decode(ByteBuffer.wrap(bytes, offset, bytes.length - offset))
                                .toString();
                return Optional.of(new FileContent(text, new TextFormat(charset, bom), executable));
            } catch (CharacterCodingException e) {
                return Optional.empty();
            }
        }

        private static Optional<Charset> declaredXmlCharset(byte[] bytes) {
            String head =
                    new String(bytes, 0, Math.min(bytes.length, 256), StandardCharsets.ISO_8859_1);
            Matcher m = XML_ENCODING.matcher(head);
            if (!m.find()) {
                return Optional.empty();
            }
            try {
                return Optional.of(Charset.forName(m.group(1)));
            } catch (IllegalArgumentException e) {
                throw new MigrationException("Unsupported XML encoding '" + m.group(1) + "'", e);
            }
        }

        /** Returns the byte-order mark bytes for a charset (UTF-8 unless UTF-16 LE/BE). */
        static byte[] bomFor(Charset charset) {
            if (charset.equals(StandardCharsets.UTF_16LE)) {
                return UTF16LE_BOM.clone();
            }
            if (charset.equals(StandardCharsets.UTF_16BE)) {
                return UTF16BE_BOM.clone();
            }
            return UTF8_BOM.clone();
        }

        private static boolean startsWith(byte[] bytes, byte[] prefix) {
            if (bytes.length < prefix.length) {
                return false;
            }
            for (int i = 0; i < prefix.length; i++) {
                if (bytes[i] != prefix[i]) {
                    return false;
                }
            }
            return true;
        }
    }

    /**
     * A Maven version with Maven's ordering (a faithful subset of ComparableVersion): numbers
     * compare numerically, qualifiers order as alpha < beta < milestone < rc < snapshot < release <
     * sp, a missing part equals 0 (numbers) or the release qualifier (strings), and a number is
     * newer than any qualifier at the same position.
     */
    static final class MavenVersion implements Comparable<MavenVersion> {
        private static final List<String> QUALIFIERS =
                List.of("alpha", "beta", "milestone", "rc", "snapshot", "", "sp");
        private static final Pattern TOKEN = Pattern.compile("\\d+|[a-z]+");
        private final String original;
        private final List<Object> items;

        private MavenVersion(String original, List<Object> items) {
            this.original = original;
            this.items = items;
        }

        /**
         * Parses a version string; never fails. Tokens are runs of digits or of letters, so both
         * separators ('.', '-', '_') and digit/letter transitions ("rc7") split items, as in
         * Maven's ComparableVersion. Trailing zero/release items are dropped ("1.0" == "1").
         */
        static MavenVersion parse(String version) {
            List<Object> items = new ArrayList<>();
            Matcher m = TOKEN.matcher(version.trim().toLowerCase(Locale.ROOT));
            while (m.find()) {
                String token = m.group();
                items.add(item(token, Character.isDigit(token.charAt(0))));
            }
            while (!items.isEmpty() && isNull(items.get(items.size() - 1))) {
                items.remove(items.size() - 1);
            }
            return new MavenVersion(version.trim(), items);
        }

        private static Object item(String token, boolean numeric) {
            if (numeric) {
                return new BigInteger(token);
            }
            return switch (token) {
                case "a" -> "alpha";
                case "b" -> "beta";
                case "m" -> "milestone";
                case "cr" -> "rc";
                case "ga", "final", "release" -> "";
                default -> token;
            };
        }

        private static boolean isNull(Object item) {
            return item instanceof BigInteger n ? n.signum() == 0 : "".equals(item);
        }

        @Override
        public int compareTo(MavenVersion other) {
            int n = Math.max(items.size(), other.items.size());
            for (int i = 0; i < n; i++) {
                Object a = i < items.size() ? items.get(i) : null;
                Object b = i < other.items.size() ? other.items.get(i) : null;
                int c = compareItems(a, b);
                if (c != 0) {
                    return c;
                }
            }
            return 0;
        }

        private static int compareItems(Object a, Object b) {
            if (a == null && b == null) {
                return 0;
            }
            if (a == null) {
                return -compareItems(b, null);
            }
            if (a instanceof BigInteger x) {
                if (b == null) {
                    return x.signum();
                }
                return b instanceof BigInteger y ? x.compareTo(y) : 1;
            }
            String s = (String) a;
            if (b == null) {
                return compareQualifiers(s, "");
            }
            return b instanceof String t ? compareQualifiers(s, t) : -1;
        }

        private static int compareQualifiers(String a, String b) {
            int ia = QUALIFIERS.indexOf(a);
            int ib = QUALIFIERS.indexOf(b);
            int ra = ia >= 0 ? ia : QUALIFIERS.size();
            int rb = ib >= 0 ? ib : QUALIFIERS.size();
            if (ra != rb) {
                return Integer.compare(ra, rb);
            }
            return ia >= 0 ? 0 : a.compareTo(b);
        }

        /** Returns whether this version is older than {@code other}. */
        boolean isBefore(String other) {
            return compareTo(parse(other)) < 0;
        }

        /** Returns the first numeric component, or -1. */
        int major() {
            return !items.isEmpty() && items.get(0) instanceof BigInteger n ? n.intValue() : -1;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof MavenVersion other && compareTo(other) == 0;
        }

        @Override
        public int hashCode() {
            return items.hashCode();
        }

        @Override
        public String toString() {
            return original;
        }
    }

    /**
     * A Maven version range as used by the Enforcer rules: a plain version means "at least",
     * otherwise a comma-separated union of bracketed restrictions.
     */
    static final class VersionRange {
        private static final Pattern RESTRICTION =
                Pattern.compile("([\\[(])\\s*([^,\\])]*?)\\s*(?:,\\s*([^\\])]*?)\\s*)?([\\])])");
        private final List<Restriction> restrictions;

        private record Restriction(
                Optional<MavenVersion> lower,
                boolean lowerInclusive,
                Optional<MavenVersion> upper,
                boolean upperInclusive) {
            boolean contains(MavenVersion v) {
                boolean aboveLower =
                        lower.map(l -> lowerInclusive ? v.compareTo(l) >= 0 : v.compareTo(l) > 0)
                                .orElse(true);
                boolean belowUpper =
                        upper.map(u -> upperInclusive ? v.compareTo(u) <= 0 : v.compareTo(u) < 0)
                                .orElse(true);
                return aboveLower && belowUpper;
            }
        }

        private VersionRange(List<Restriction> restrictions) {
            this.restrictions = restrictions;
        }

        /** Parses a range; returns empty if the syntax is not understood. */
        static Optional<VersionRange> parse(String spec) {
            String s = spec.trim();
            if (s.isEmpty() || s.contains("${")) {
                return Optional.empty();
            }
            if (!s.startsWith("[") && !s.startsWith("(")) {
                return Optional.of(
                        new VersionRange(
                                List.of(
                                        new Restriction(
                                                Optional.of(MavenVersion.parse(s)),
                                                /* lowerInclusive= */ true,
                                                Optional.empty(),
                                                /* upperInclusive= */ false))));
            }
            List<Restriction> list = new ArrayList<>();
            Matcher m = RESTRICTION.matcher(s);
            int consumed = 0;
            while (m.find()) {
                if (!s.substring(consumed, m.start()).replace(",", "").isBlank()) {
                    return Optional.empty();
                }
                boolean single = m.group(3) == null;
                Optional<MavenVersion> lower = blankToEmpty(m.group(2));
                Optional<MavenVersion> upper = single ? lower : blankToEmpty(m.group(3));
                list.add(
                        new Restriction(
                                lower, "[".equals(m.group(1)), upper, "]".equals(m.group(4))));
                consumed = m.end();
            }
            if (list.isEmpty() || !s.substring(consumed).isBlank()) {
                return Optional.empty();
            }
            return Optional.of(new VersionRange(list));
        }

        private static Optional<MavenVersion> blankToEmpty(String v) {
            return v == null || v.isBlank() ? Optional.empty() : Optional.of(MavenVersion.parse(v));
        }

        /** Returns whether the version satisfies the range. */
        boolean contains(MavenVersion version) {
            return restrictions.stream().anyMatch(r -> r.contains(version));
        }

        /** Returns the smallest lower bound (inclusive or not), empty if unbounded below. */
        Optional<MavenVersion> lowestLowerBound() {
            return restrictions.stream()
                    .map(Restriction::lower)
                    .flatMap(Optional::stream)
                    .min(MavenVersion::compareTo);
        }
    }

    /** Java version numbers as written in POMs ("1.8", "8", "17", "21.0.1"). */
    static final class JavaVersions {
        private static final Pattern FEATURE = Pattern.compile("^(?:1\\.)?(\\d+)(?:[._].*)?$");

        private JavaVersions() {}

        /** Normalises to the feature number ("1.8" -> 8), or empty if not a plain version. */
        static Optional<Integer> feature(String raw) {
            String v = raw.trim();
            Matcher m = FEATURE.matcher(v);
            if (!m.matches()) {
                return Optional.empty();
            }
            int n = Integer.parseInt(m.group(1));
            if (v.startsWith("1.") && n == 0) {
                return Optional.empty();
            }
            return Optional.of(n);
        }

        /**
         * Lowest {@code --source}/{@code --release} a JDK accepts (JEP 182 retirement schedule;
         * mirrors Maven's own {@code JdkSourceLevelSupport} in 4.0.0-rc-7).
         */
        static int minimumSourceLevel(int jdk) {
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

        /** Formats a feature number in the style of an original value ("1.6" style stays "1.x"). */
        static String formatLike(String original, int feature) {
            return original.trim().startsWith("1.") && feature <= 8
                    ? "1." + feature
                    : Integer.toString(feature);
        }
    }

    /** Unified diff (Myers algorithm) for --dry-run output. */
    static final class UnifiedDiff {
        private static final int CONTEXT = 3;

        private UnifiedDiff() {}

        /** Builds the diff of every file the migration changes, in path order. */
        static String forResult(ProjectState before, MigrationResult result) {
            StringBuilder sb = new StringBuilder();
            for (String path : result.changedPaths()) {
                Optional<String> old = before.text(path);
                Optional<String> neu = result.finalState().text(path);
                boolean oldBinary = before.exists(path) && old.isEmpty();
                if (oldBinary && !result.finalState().exists(path)) {
                    sb.append("--- a/")
                            .append(path)
                            .append('\n')
                            .append("+++ /dev/null\n")
                            .append("Binary file deleted\n");
                    continue;
                }
                sb.append(diff(path, old, neu));
            }
            return sb.toString();
        }

        /** Returns the unified diff of two optional texts (empty = file absent). */
        static String diff(String path, Optional<String> oldText, Optional<String> newText) {
            List<String> a = oldText.map(UnifiedDiff::lines).orElse(List.of());
            List<String> b = newText.map(UnifiedDiff::lines).orElse(List.of());
            List<int[]> ops = myers(a, b);
            if (ops.stream().allMatch(op -> op[0] == 0)) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            sb.append("--- ").append(oldText.isPresent() ? "a/" + path : "/dev/null").append('\n');
            sb.append("+++ ").append(newText.isPresent() ? "b/" + path : "/dev/null").append('\n');
            appendHunks(sb, ops, a, b);
            return sb.toString();
        }

        private static List<String> lines(String text) {
            List<String> result = new ArrayList<>();
            int start = 0;
            for (int i = 0; i < text.length(); i++) {
                if (text.charAt(i) == '\n') {
                    result.add(text.substring(start, i + 1));
                    start = i + 1;
                }
            }
            if (start < text.length()) {
                result.add(text.substring(start));
            }
            return result;
        }

        /**
         * Returns edit operations {type, aIndex, bIndex}; type 0 = equal, -1 = delete, 1 = insert.
         */
        private static List<int[]> myers(List<String> a, List<String> b) {
            int max = a.size() + b.size();
            int[] v = new int[2 * max + 2];
            List<int[]> trace = new ArrayList<>();
            boolean done = false;
            for (int d = 0; d <= max && !done; d++) {
                trace.add(v.clone());
                done = extendPaths(a, b, v, d);
            }
            return backtrack(trace, a.size(), b.size(), max);
        }

        /** Runs round {@code d} of Myers' algorithm; returns true when the end is reached. */
        private static boolean extendPaths(List<String> a, List<String> b, int[] v, int d) {
            int max = (v.length - 2) / 2;
            for (int k = -d; k <= d; k += 2) {
                int x = stepsDown(v, k, d, max) ? v[k + 1 + max] : v[k - 1 + max] + 1;
                int y = x - k;
                while (x < a.size() && y < b.size() && a.get(x).equals(b.get(y))) {
                    x++;
                    y++;
                }
                v[k + max] = x;
                if (x >= a.size() && y >= b.size()) {
                    return true;
                }
            }
            return false;
        }

        /**
         * Myers' choice for diagonal {@code k} in round {@code d}: move down (an insertion) when at
         * the lower edge, or when the diagonal above reached further than the one below.
         */
        private static boolean stepsDown(int[] v, int k, int d, int max) {
            return k == -d || aboveIsFurther(v, k, d, max);
        }

        /** True when diagonal k+1 reached further than k-1 (and k is not the upper edge). */
        private static boolean aboveIsFurther(int[] v, int k, int d, int max) {
            return k != d && v[k - 1 + max] < v[k + 1 + max];
        }

        private static List<int[]> backtrack(List<int[]> trace, int n, int m, int max) {
            List<int[]> ops = new ArrayList<>();
            int x = n;
            int y = m;
            for (int d = trace.size() - 1; d >= 0; d--) {
                int[] v = trace.get(d);
                int k = x - y;
                int prevK = stepsDown(v, k, d, max) ? k + 1 : k - 1;
                int prevX = d == 0 ? 0 : v[prevK + max];
                int prevY = prevX - prevK;
                while (x > prevX && y > prevY) {
                    ops.add(new int[] {0, x - 1, y - 1});
                    x--;
                    y--;
                }
                if (d > 0) {
                    ops.add(x == prevX ? new int[] {1, x, y - 1} : new int[] {-1, x - 1, y});
                }
                x = prevX;
                y = prevY;
            }
            Collections.reverse(ops);
            return ops;
        }

        private static void appendHunks(
                StringBuilder sb, List<int[]> ops, List<String> a, List<String> b) {
            List<Integer> changes = new ArrayList<>();
            for (int i = 0; i < ops.size(); i++) {
                if (ops.get(i)[0] != 0) {
                    changes.add(i);
                }
            }
            int g = 0;
            while (g < changes.size()) {
                int first = changes.get(g);
                int last = first;
                int h = g + 1;
                while (h < changes.size() && changes.get(h) - last <= 2 * CONTEXT + 1) {
                    last = changes.get(h);
                    h++;
                }
                appendHunk(
                        sb,
                        ops.subList(
                                Math.max(0, first - CONTEXT),
                                Math.min(ops.size(), last + CONTEXT + 1)),
                        a,
                        b);
                g = h;
            }
        }

        private static void appendHunk(
                StringBuilder sb, List<int[]> hunk, List<String> a, List<String> b) {
            int aStart = -1;
            int bStart = -1;
            int aCount = 0;
            int bCount = 0;
            StringBuilder body = new StringBuilder();
            for (int[] op : hunk) {
                if (aStart < 0) {
                    aStart = op[1];
                    bStart = op[2];
                }
                String line;
                if (op[0] == 0) {
                    line = " " + a.get(op[1]);
                    aCount++;
                    bCount++;
                } else if (op[0] < 0) {
                    line = "-" + a.get(op[1]);
                    aCount++;
                } else {
                    line = "+" + b.get(op[2]);
                    bCount++;
                }
                body.append(line.endsWith("\n") ? line : line + "\n\\ No newline at end of file\n");
            }
            sb.append("@@ -")
                    .append(aCount == 0 ? aStart : aStart + 1)
                    .append(',')
                    .append(aCount)
                    .append(" +")
                    .append(bCount == 0 ? bStart : bStart + 1)
                    .append(',')
                    .append(bCount)
                    .append(" @@\n")
                    .append(body);
        }
    }

    /** Minimal JSON writer for the machine-readable report (no external library). */
    static final class Json {
        private Json() {}

        /**
         * Serialises maps, lists, strings, numbers, booleans and null with two-space indentation.
         */
        static String write(Object value) {
            StringBuilder sb = new StringBuilder();
            writeValue(sb, value, "");
            return sb.append('\n').toString();
        }

        private static void writeValue(StringBuilder sb, Object value, String indent) {
            if (value == null) {
                sb.append("null");
            } else if (value instanceof String s) {
                sb.append(quote(s));
            } else if (value instanceof Number || value instanceof Boolean) {
                sb.append(value);
            } else if (value instanceof Map<?, ?> map) {
                writeObject(sb, map, indent);
            } else if (value instanceof List<?> list) {
                writeArray(sb, list, indent);
            } else if (value instanceof Optional<?> opt) {
                writeValue(sb, opt.orElse(null), indent);
            } else {
                sb.append(quote(value.toString()));
            }
        }

        private static void writeObject(StringBuilder sb, Map<?, ?> map, String indent) {
            if (map.isEmpty()) {
                sb.append("{}");
                return;
            }
            sb.append("{\n");
            int i = 0;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                sb.append(indent)
                        .append("  ")
                        .append(quote(String.valueOf(e.getKey())))
                        .append(": ");
                writeValue(sb, e.getValue(), indent + "  ");
                i++;
                sb.append(i < map.size() ? ",\n" : "\n");
            }
            sb.append(indent).append('}');
        }

        private static void writeArray(StringBuilder sb, List<?> list, String indent) {
            if (list.isEmpty()) {
                sb.append("[]");
                return;
            }
            sb.append("[\n");
            for (int i = 0; i < list.size(); i++) {
                sb.append(indent).append("  ");
                writeValue(sb, list.get(i), indent + "  ");
                sb.append(i + 1 < list.size() ? ",\n" : "\n");
            }
            sb.append(indent).append(']');
        }

        /** Quotes and escapes a string as a JSON string literal. */
        static String quote(String s) {
            StringBuilder sb = new StringBuilder("\"");
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                switch (c) {
                    case '"' -> sb.append("\\\"");
                    case '\\' -> sb.append("\\\\");
                    case '\n' -> sb.append("\\n");
                    case '\r' -> sb.append("\\r");
                    case '\t' -> sb.append("\\t");
                    default -> {
                        if (c < 0x20) {
                            sb.append(String.format("\\u%04x", (int) c));
                        } else {
                            sb.append(c);
                        }
                    }
                }
            }
            return sb.append('"').toString();
        }
    }

    // =============================================================================================
    // 9. I/O EDGE - everything that touches the file system or runs processes lives here
    // =============================================================================================

    /** Loads a project directory into a {@link ProjectState}. Reads only; never writes. */
    static final class ProjectLoader {
        private static final Set<String> SKIPPED_DIRECTORIES =
                Set.of(".git", ".hg", ".svn", "target", "node_modules", ".idea", ".vscode");

        private ProjectLoader() {}

        /**
         * Lists every file of the project (skipping VCS, build output and IDE directories) and
         * loads the text of the files rules may inspect or change.
         */
        static ProjectState load(Path root, Optional<Path> localRepository, boolean addWrapper) {
            Set<String> paths = new TreeSet<>();
            Map<String, FileContent> files = new TreeMap<>();
            try {
                Files.walkFileTree(
                        root,
                        new SimpleFileVisitor<>() {
                            @Override
                            public FileVisitResult preVisitDirectory(
                                    Path dir, BasicFileAttributes attrs) {
                                if (!dir.equals(root)
                                        && SKIPPED_DIRECTORIES.contains(
                                                dir.getFileName().toString())) {
                                    return FileVisitResult.SKIP_SUBTREE;
                                }
                                String rel = relative(root, dir);
                                if (".mvn".equals(rel)) {
                                    paths.add(".mvn/");
                                }
                                return FileVisitResult.CONTINUE;
                            }

                            @Override
                            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                                if (attrs.isRegularFile()) {
                                    paths.add(relative(root, file));
                                }
                                return FileVisitResult.CONTINUE;
                            }
                        });
                for (String path : paths) {
                    if (!path.endsWith("/") && shouldPreload(path)) {
                        readText(root, path).ifPresent(content -> files.put(path, content));
                    }
                }
            } catch (IOException e) {
                throw new MigrationException(
                        "Cannot read project " + root + ": " + e.getMessage(), e);
            }
            ExternalPoms external =
                    localRepository
                            .map(repo ->
                                    (ExternalPoms)
                                            new LocalRepositoryPoms(
                                                    effectiveRepository(root, repo)))
                            .orElse(ExternalPoms.none());
            return new ProjectState(
                    root, files, paths, path -> readLenient(root, path), external, addWrapper);
        }

        private static String relative(Path root, Path path) {
            return root.relativize(path).toString().replace('\\', '/');
        }

        private static boolean shouldPreload(String path) {
            String name = path.substring(path.lastIndexOf('/') + 1);
            boolean ci =
                    path.startsWith(".github/workflows/")
                            || name.startsWith("Dockerfile")
                            || Set.of(
                                            "Jenkinsfile",
                                            ".gitlab-ci.yml",
                                            ".travis.yml",
                                            "azure-pipelines.yml",
                                            ".sdkmanrc",
                                            ".java-version",
                                            ".tool-versions",
                                            "bitbucket-pipelines.yml")
                                    .contains(name)
                            || ".circleci/config.yml".equals(path);
            boolean mavenConfig = path.startsWith(".mvn/") && !path.endsWith(".jar");
            return "pom.xml".equals(name)
                    || mavenConfig
                    || "mvnw".equals(path)
                    || "mvnw.cmd".equals(path)
                    || ci;
        }

        private static Optional<FileContent> readText(Path root, String path) throws IOException {
            Path file = root.resolve(path);
            byte[] bytes = Files.readAllBytes(file);
            boolean xml = path.endsWith(".xml");
            Optional<FileContent> content = TextCodec.decode(bytes, xml, isExecutable(file));
            if (content.isEmpty() && path.endsWith("pom.xml")) {
                throw new MigrationException(
                        path + ": cannot decode the file with its declared encoding");
            }
            return content;
        }

        private static boolean isExecutable(Path file) {
            PosixFileAttributeView view =
                    Files.getFileAttributeView(
                            file, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            return view != null && Files.isExecutable(file);
        }

        private static Optional<String> readLenient(Path root, String path) {
            try {
                Path file = root.resolve(path).normalize();
                if (!file.startsWith(root) || !Files.isRegularFile(file)) {
                    return Optional.empty();
                }
                return Optional.of(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
            } catch (IOException e) {
                return Optional.empty();
            }
        }

        /**
         * Uses -Dmaven.repo.local from .mvn/maven.config when present, else the given directory.
         */
        private static Path effectiveRepository(Path root, Path defaultRepository) {
            Path config = root.resolve(MavenConfig.PATH);
            if (Files.isRegularFile(config)) {
                try {
                    for (String token :
                            MavenConfig.arguments(
                                    Files.readString(config, StandardCharsets.UTF_8))) {
                        if (token.startsWith("-Dmaven.repo.local=")) {
                            return root.resolve(token.substring("-Dmaven.repo.local=".length()))
                                    .normalize();
                        }
                    }
                } catch (IOException e) {
                    return defaultRepository;
                }
            }
            return defaultRepository;
        }
    }

    /** Reads POMs from a local Maven repository (read-only; results are cached). */
    static final class LocalRepositoryPoms implements ExternalPoms {
        private final Path repository;
        private final Map<Path, Optional<String>> cache = new HashMap<>();

        LocalRepositoryPoms(Path repository) {
            this.repository = repository;
        }

        @Override
        public Optional<String> read(String groupId, String artifactId, String version) {
            if (version.contains("${") || groupId.contains("${") || artifactId.contains("${")) {
                return Optional.empty();
            }
            Path pom =
                    repository
                            .resolve(groupId.replace('.', '/'))
                            .resolve(artifactId)
                            .resolve(version)
                            .resolve(artifactId + "-" + version + ".pom");
            return cache.computeIfAbsent(pom, LocalRepositoryPoms::readPom);
        }

        private static Optional<String> readPom(Path pom) {
            try {
                return Files.isRegularFile(pom)
                        ? TextCodec.decode(
                                        Files.readAllBytes(pom),
                                        /* xml= */ true,
                                        /* executable= */ false)
                                .map(FileContent::text)
                        : Optional.empty();
            } catch (IOException e) {
                return Optional.empty();
            }
        }
    }

    /**
     * Writes the final state transactionally: all new contents go to temporary files first; only
     * when every temporary file is written are the targets replaced by atomic renames. If any
     * rename fails, the files already replaced are restored, so a failure never leaves a
     * half-migrated project.
     */
    static final class ProjectWriter {
        private ProjectWriter() {}

        private record Pending(Path target, Optional<Path> temp, Optional<Path> backup) {}

        /** Writes every changed file of {@code finalState} under {@code root}. */
        static void write(Path root, ProjectState initial, ProjectState finalState) {
            List<String> changed = new ArrayList<>();
            Set<String> all = new TreeSet<>(initial.paths());
            all.addAll(finalState.paths());
            for (String path : all) {
                if (!Objects.equals(initial.file(path), finalState.file(path))
                        || initial.exists(path) != finalState.exists(path)) {
                    changed.add(path);
                }
            }
            Path realRoot = realPath(root);
            List<Pending> staged = stage(realRoot, changed, finalState);
            commit(staged);
        }

        private static List<Pending> stage(
                Path root, List<String> changed, ProjectState finalState) {
            List<Pending> staged = new ArrayList<>();
            try {
                for (String path : changed) {
                    Path target = root.resolve(path).normalize();
                    checkInside(root, target);
                    Optional<FileContent> content = finalState.file(path);
                    if (content.isEmpty()) {
                        staged.add(new Pending(target, Optional.empty(), Optional.empty()));
                        continue;
                    }
                    Files.createDirectories(target.getParent());
                    checkInside(root, realPath(target.getParent()).resolve(target.getFileName()));
                    Path temp =
                            Files.createTempFile(
                                    target.getParent(), "." + target.getFileName(), ".migrate-tmp");
                    staged.add(new Pending(target, Optional.of(temp), Optional.empty()));
                    Files.write(temp, content.get().encode(path));
                    copyPermissions(target, temp, content.get().executable());
                }
                return staged;
            } catch (IOException | MigrationException e) {
                staged.forEach(p -> p.temp().ifPresent(ProjectWriter::deleteQuietly));
                throw new MigrationException(
                        "Writing failed before any project file was changed: " + e.getMessage(), e);
            }
        }

        private static void commit(List<Pending> staged) {
            List<Pending> done = new ArrayList<>();
            try {
                for (Pending p : staged) {
                    Optional<Path> backup = Optional.empty();
                    if (Files.exists(p.target(), LinkOption.NOFOLLOW_LINKS)) {
                        Path b =
                                p.target()
                                        .resolveSibling(
                                                "."
                                                        + p.target().getFileName()
                                                        + ".migrate-bak-"
                                                        + System.nanoTime());
                        move(p.target(), b);
                        backup = Optional.of(b);
                    }
                    Pending moved = new Pending(p.target(), p.temp(), backup);
                    done.add(moved);
                    if (p.temp().isPresent()) {
                        move(p.temp().get(), p.target());
                    }
                }
            } catch (IOException e) {
                rollback(done);
                staged.forEach(p -> p.temp().ifPresent(ProjectWriter::deleteQuietly));
                throw new MigrationException(
                        "Writing failed; all files were restored to their original state: "
                                + e.getMessage(),
                        e);
            }
            done.forEach(p -> p.backup().ifPresent(ProjectWriter::deleteQuietly));
        }

        private static void rollback(List<Pending> done) {
            for (int i = done.size() - 1; i >= 0; i--) {
                Pending p = done.get(i);
                try {
                    if (p.temp().isPresent()) {
                        Files.deleteIfExists(p.target());
                    }
                    if (p.backup().isPresent()) {
                        move(p.backup().get(), p.target());
                    }
                } catch (IOException ignored) {
                    // best effort: the backup file stays next to the target and is named in the
                    // error
                }
            }
        }

        private static void move(Path from, Path to) throws IOException {
            try {
                Files.move(
                        from,
                        to,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
            }
        }

        private static void copyPermissions(Path original, Path temp, boolean executable)
                throws IOException {
            PosixFileAttributeView tempView =
                    Files.getFileAttributeView(temp, PosixFileAttributeView.class);
            if (tempView == null) {
                return;
            }
            Set<PosixFilePermission> perms;
            if (Files.exists(original)) {
                perms = Files.getPosixFilePermissions(original);
            } else {
                perms =
                        EnumSet.of(
                                PosixFilePermission.OWNER_READ,
                                PosixFilePermission.OWNER_WRITE,
                                PosixFilePermission.GROUP_READ,
                                PosixFilePermission.OTHERS_READ);
            }
            if (executable) {
                perms = EnumSet.copyOf(perms);
                perms.addAll(
                        EnumSet.of(
                                PosixFilePermission.OWNER_EXECUTE,
                                PosixFilePermission.GROUP_EXECUTE,
                                PosixFilePermission.OTHERS_EXECUTE));
            }
            tempView.setPermissions(perms);
        }

        private static void checkInside(Path root, Path target) {
            if (!target.normalize().startsWith(root)) {
                throw new MigrationException(
                        "Refusing to write outside the project directory: " + target);
            }
        }

        private static Path realPath(Path path) {
            try {
                return path.toRealPath();
            } catch (IOException e) {
                throw new MigrationException("Cannot resolve " + path + ": " + e.getMessage(), e);
            }
        }

        private static void deleteQuietly(Path path) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException ignored) {
                // a leftover temporary file is harmless and recognisable by its .migrate-* suffix
            }
        }
    }

    /** Runs external commands (git, Maven) with a timeout and captures their output. */
    static final class Processes {
        private Processes() {}

        /**
         * Result of a process.
         *
         * @param exitCode exit code, or -1 if the command could not be started or timed out
         * @param output combined stdout and stderr
         */
        record Result(int exitCode, String output) {}

        /** Runs a command in a directory; never throws. */
        static Result run(List<String> command, Path directory, long timeoutMinutes) {
            List<String> full = new ArrayList<>(command);
            if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")
                    && !command.get(0).toLowerCase(Locale.ROOT).endsWith(".exe")) {
                full.add(0, "/c");
                full.add(0, "cmd.exe");
            }
            try {
                Process process =
                        new ProcessBuilder(full)
                                .directory(directory.toFile())
                                .redirectErrorStream(true)
                                .start();
                process.getOutputStream().close();
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                Thread reader = new Thread(() -> copy(process.getInputStream(), out));
                reader.start();
                if (!process.waitFor(timeoutMinutes, TimeUnit.MINUTES)) {
                    process.destroyForcibly();
                    return new Result(-1, "timed out after " + timeoutMinutes + " minutes");
                }
                reader.join();
                return new Result(process.exitValue(), out.toString(StandardCharsets.UTF_8));
            } catch (IOException e) {
                return new Result(-1, e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new Result(-1, "interrupted");
            }
        }

        private static void copy(InputStream in, ByteArrayOutputStream out) {
            try {
                in.transferTo(out);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    /** Refuses to migrate a Git working tree with uncommitted changes. */
    static final class GitCheck {
        private GitCheck() {}

        /**
         * Returns a description of the problem, or empty when the tree is clean or not under Git.
         */
        static Optional<String> uncommittedChanges(Path root) {
            if (!insideGitWorkTree(root)) {
                return Optional.empty();
            }
            Processes.Result result =
                    Processes.run(List.of("git", "status", "--porcelain", "--", "."), root, 2);
            if (result.exitCode() != 0) {
                return Optional.of(
                        "The project is in a Git working tree, but 'git status' failed ("
                                + result.output().strip()
                                + "), so uncommitted changes cannot be ruled out.");
            }
            long count = result.output().lines().filter(l -> !l.isBlank()).count();
            return count == 0
                    ? Optional.empty()
                    : Optional.of(
                            "The Git working tree has uncommitted changes (" + count + " paths).");
        }

        private static boolean insideGitWorkTree(Path root) {
            for (Path p = root; p != null; p = p.getParent()) {
                if (Files.exists(p.resolve(".git"))) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * --verify: runs Maven 3 before and Maven 4 after the migration (validate and
     * help:effective-pom) and compares the effective POMs semantically.
     */
    static final class Verifier {
        /** The help plugin version used for both runs, so both print comparable output. */
        static final String EFFECTIVE_POM_GOAL =
                "org.apache.maven.plugins:maven-help-plugin:3.5.2:effective-pom";

        private Verifier() {}

        /**
         * Output of one Maven installation.
         *
         * @param command the command used
         * @param validateOk whether 'validate' succeeded
         * @param validateTail the last lines of the validate output (for the report)
         * @param effectivePoms per project id ("groupId:artifactId"): flattened key/value pairs
         */
        record Snapshot(
                String command,
                boolean validateOk,
                String validateTail,
                Map<String, Map<String, String>> effectivePoms) {}

        /**
         * One difference between the effective POMs.
         *
         * @param project project id
         * @param key flattened key such as plugin:g:a or property:name
         * @param before value before (empty when absent)
         * @param after value after (empty when absent)
         * @param explanation why it is expected, or empty when unexpected
         */
        record Difference(
                String project, String key, String before, String after, String explanation) {}

        /**
         * Result of the verification.
         *
         * @param status "compared" or "skipped"
         * @param message human-readable summary
         * @param maven4ValidateOk whether Maven 4 validated the migrated project (empty if not run)
         * @param expected differences explained by applied rules or by Maven 4 itself
         * @param unexpected differences nobody explains (warnings)
         */
        record Outcome(
                String status,
                String message,
                Optional<Boolean> maven4ValidateOk,
                List<Difference> expected,
                List<Difference> unexpected) {

            /** Creates an outcome without a comparison (skipped or failed). */
            static Outcome without(String status, String message, Optional<Boolean> validated) {
                return new Outcome(status, message, validated, List.of(), List.of());
            }
        }

        /** Returns the migrated project's wrapper script for this OS, if present. */
        private static Optional<String> wrapperCommand(Path root) {
            boolean windows =
                    System.getProperty("os.name", "")
                            .toLowerCase(Locale.ROOT)
                            .startsWith("windows");
            Path wrapper = root.resolve(windows ? "mvnw.cmd" : "mvnw");
            return Files.exists(wrapper) ? Optional.of(wrapper.toString()) : Optional.empty();
        }

        /**
         * Runs Maven 3 on the unmigrated project; empty (with a message) when Maven 3 is missing.
         */
        static Optional<Snapshot> before(Path root, Options options, Console console) {
            String command = options.maven3Command().orElse("mvn");
            Optional<Snapshot> snapshot = snapshot(root, command, console, "Maven 3");
            if (snapshot.isEmpty()) {
                console.note(
                        "--verify: Maven 3 command '"
                                + command
                                + "' is not available; the before/after comparison will be skipped"
                                + " (use --maven3-cmd).");
            }
            return snapshot;
        }

        /** Runs Maven 4 on the migrated project and compares with the Maven 3 snapshot. */
        static Outcome after(
                Path root,
                Options options,
                Optional<Snapshot> before,
                MigrationResult result,
                Console console) {
            Optional<String> command = options.maven4Command().or(() -> wrapperCommand(root));
            if (command.isEmpty()) {
                return Outcome.without(
                        "skipped",
                        "no Maven 4 command: no wrapper and no --maven4-cmd",
                        Optional.empty());
            }
            Optional<Snapshot> after = snapshot(root, command.get(), console, "Maven 4");
            if (after.isEmpty()) {
                return Outcome.without(
                        "skipped",
                        "Maven 4 command '" + command.get() + "' could not be run",
                        Optional.empty());
            }
            if (!after.get().validateOk()) {
                String message = "Maven 4 'validate' failed on the migrated project:\n";
                return Outcome.without(
                        "failed", message + after.get().validateTail(), Optional.of(false));
            }
            if (before.isEmpty()) {
                return Outcome.without(
                        "skipped",
                        "Maven 4 validated the migrated project; no Maven 3 snapshot to compare",
                        Optional.of(true));
            }
            List<Difference> differences =
                    compare(before.get().effectivePoms(), after.get().effectivePoms(), result);
            List<Difference> expected =
                    differences.stream().filter(d -> !d.explanation().isEmpty()).toList();
            List<Difference> unexpected =
                    differences.stream().filter(d -> d.explanation().isEmpty()).toList();
            return new Outcome(
                    "compared",
                    "Maven 4 validated the migrated project; "
                            + expected.size()
                            + " expected and "
                            + unexpected.size()
                            + " unexpected effective-POM differences",
                    Optional.of(true),
                    expected,
                    unexpected);
        }

        private static Optional<Snapshot> snapshot(
                Path root, String command, Console console, String label) {
            List<String> base = new ArrayList<>(CommandLine.split(command));
            Processes.Result version = Processes.run(concat(base, List.of("-v")), root, 5);
            if (version.exitCode() != 0) {
                console.note(
                        "--verify: '"
                                + command
                                + " -v' failed in "
                                + root
                                + ":\n"
                                + tail(version.output(), 15));
                return Optional.empty();
            }
            console.note("--verify: running " + label + " (" + command + ")");
            Processes.Result validate =
                    Processes.run(
                            concat(base, List.of("-B", "-Dstyle.color=never", "validate")),
                            root,
                            30);
            Processes.Result effective =
                    Processes.run(
                            concat(base, List.of("-B", "-Dstyle.color=never", EFFECTIVE_POM_GOAL)),
                            root,
                            30);
            Map<String, Map<String, String>> poms =
                    effective.exitCode() == 0
                            ? EffectivePom.parse(EffectivePom.extract(effective.output()))
                            : Map.of();
            if (effective.exitCode() != 0) {
                console.note(
                        "--verify: "
                                + label
                                + " help:effective-pom failed:\n"
                                + tail(effective.output(), 15));
            }
            return Optional.of(
                    new Snapshot(
                            command, validate.exitCode() == 0, tail(validate.output(), 25), poms));
        }

        private static String tail(String output, int lines) {
            return output.lines()
                    .skip(Math.max(0, output.lines().count() - lines))
                    .collect(Collectors.joining("\n"));
        }

        private static List<String> concat(List<String> a, List<String> b) {
            List<String> result = new ArrayList<>(a);
            result.addAll(b);
            return result;
        }

        /** Compares two effective-POM maps and classifies every difference. */
        static List<Difference> compare(
                Map<String, Map<String, String>> before,
                Map<String, Map<String, String>> after,
                MigrationResult result) {
            Set<String> explained = result.verifyKeys();
            List<Difference> differences = new ArrayList<>();
            Set<String> projects = new TreeSet<>(before.keySet());
            projects.addAll(after.keySet());
            for (String project : projects) {
                Map<String, String> b = before.getOrDefault(project, Map.of());
                Map<String, String> a = after.getOrDefault(project, Map.of());
                Set<String> keys = new TreeSet<>(b.keySet());
                keys.addAll(a.keySet());
                for (String key : keys) {
                    String vb = b.getOrDefault(key, "");
                    String va = a.getOrDefault(key, "");
                    if (!vb.equals(va)) {
                        differences.add(
                                new Difference(
                                        project, key, vb, va, explain(key, vb, va, explained)));
                    }
                }
            }
            return differences;
        }

        /**
         * Explains a difference, or returns "" when nothing explains it. A difference is expected
         * when an applied rule declared the key, or when it is one of Maven 4's own baseline
         * changes (super POM properties and plugin management, central repository, default
         * lifecycle plugin versions).
         */
        private static String explain(
                String key, String before, String after, Set<String> explained) {
            return byRule(key, explained)
                    .or(() -> superPomProperty(key, before, after))
                    .or(() -> maven3SuperPomManagement(key, before, after))
                    .or(() -> centralRepository(key, after))
                    .or(() -> maven4DefaultVersion(key, after))
                    .orElse("");
        }

        private static Optional<String> byRule(String key, Set<String> explained) {
            return explained.stream()
                    .filter(e ->
                            key.equals(e) || key.startsWith(e + ":") || key.startsWith(e + "|"))
                    .findFirst()
                    .map(e -> "changed by a migration rule (" + e + ")");
        }

        private static Optional<String> superPomProperty(String key, String before, String after) {
            String name = key.substring(key.indexOf(':') + 1);
            boolean matches =
                    key.startsWith("property:")
                            && before.isEmpty()
                            && after.equals(SuperPom.MAVEN4_PROPERTIES.get(name));
            return matches ? Optional.of("Maven 4 super POM default property") : Optional.empty();
        }

        private static Optional<String> maven3SuperPomManagement(
                String key, String before, String after) {
            String m3 = SuperPom.MAVEN3_MANAGED_PLUGINS.get(key.substring(key.indexOf(':') + 1));
            boolean matches =
                    key.startsWith("pluginManagement:")
                            && after.isEmpty()
                            && m3 != null
                            && before.startsWith(m3 + "|");
            return matches
                    ? Optional.of("managed by the Maven 3 super POM, not by Maven 4's")
                    : Optional.empty();
        }

        private static Optional<String> centralRepository(String key, String after) {
            boolean central =
                    "repository:central".equals(key) || "pluginRepository:central".equals(key);
            return central && after.isEmpty()
                    ? Optional.of("Maven 4's super POM no longer declares central (still default)")
                    : Optional.empty();
        }

        private static Optional<String> maven4DefaultVersion(String key, String after) {
            boolean plugin = key.startsWith("plugin:") || key.startsWith("pluginManagement:");
            String defaultVersion =
                    PluginCatalog.MAVEN4_DEFAULT_VERSIONS.get(key.substring(key.indexOf(':') + 1));
            return plugin && defaultVersion != null && after.startsWith(defaultVersion + "|")
                    ? Optional.of(
                            "Maven "
                                    + Target.MAVEN_VERSION
                                    + " default version of an unpinned plugin")
                    : Optional.empty();
        }
    }

    /** Extracts and flattens effective POMs printed by help:effective-pom. */
    static final class EffectivePom {
        private EffectivePom() {}

        /** Returns the XML part of the help:effective-pom output. */
        static String extract(String output) {
            int start = output.indexOf("<?xml");
            if (start < 0) {
                start = Math.max(output.indexOf("<projects"), -1);
            }
            if (start < 0) {
                start = output.indexOf("<project");
            }
            int end =
                    Math.max(
                            output.lastIndexOf("</projects>") + "</projects>".length(),
                            output.lastIndexOf("</project>") + "</project>".length());
            return start >= 0 && end > start ? output.substring(start, end) : "";
        }

        /** Parses effective POM XML into per-project maps of comparable keys. */
        static Map<String, Map<String, String>> parse(String xml) {
            Map<String, Map<String, String>> result = new TreeMap<>();
            if (xml.isBlank()) {
                return result;
            }
            try {
                DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
                factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
                factory.setNamespaceAware(false);
                DocumentBuilder builder = factory.newDocumentBuilder();
                Element root =
                        builder.parse(new InputSource(new StringReader(xml))).getDocumentElement();
                List<Element> projects =
                        "projects".equals(root.getTagName())
                                ? children(root, "project")
                                : List.of(root);
                for (Element project : projects) {
                    result.put(
                            text(project, "groupId") + ":" + text(project, "artifactId"),
                            flatten(project));
                }
            } catch (ParserConfigurationException | SAXException | IOException e) {
                result.put("(unparseable effective POM)", Map.of("error", e.getMessage()));
            }
            return result;
        }

        private static Map<String, String> flatten(Element project) {
            Map<String, String> map = new TreeMap<>();
            for (Element p : path(project, "properties", null)) {
                map.put("property:" + p.getTagName(), p.getTextContent().trim());
            }
            for (Element d : path(project, "dependencies", "dependency")) {
                map.put("dependency:" + depKey(d), depValue(d));
            }
            for (Element d : path(project, "dependencyManagement/dependencies", "dependency")) {
                map.put("managed:" + depKey(d), depValue(d));
            }
            for (Element p : path(project, "build/plugins", "plugin")) {
                map.put("plugin:" + pluginKey(p), pluginValue(p));
            }
            for (Element p : path(project, "build/pluginManagement/plugins", "plugin")) {
                map.put("pluginManagement:" + pluginKey(p), pluginValue(p));
            }
            for (Element r : path(project, "repositories", null)) {
                map.put("repository:" + text(r, "id"), text(r, "url"));
            }
            for (Element r : path(project, "pluginRepositories", null)) {
                map.put("pluginRepository:" + text(r, "id"), text(r, "url"));
            }
            return map;
        }

        /**
         * Returns the children named {@code name} (all children for null) of the element at the
         * slash-separated {@code containerPath} below {@code parent}; empty if the path is absent.
         */
        private static List<Element> path(Element parent, String containerPath, String name) {
            Optional<Element> current = Optional.of(parent);
            for (String step : containerPath.split("/", -1)) {
                current = current.flatMap(e -> child(e, step));
            }
            return current.map(e -> children(e, name)).orElse(List.of());
        }

        private static String depKey(Element d) {
            String type = text(d, "type");
            return text(d, "groupId")
                    + ":"
                    + text(d, "artifactId")
                    + ":"
                    + (type.isEmpty() ? "jar" : type)
                    + ":"
                    + text(d, "classifier");
        }

        private static String depValue(Element d) {
            String scope = text(d, "scope");
            return text(d, "version")
                    + "|"
                    + (scope.isEmpty() ? "compile" : scope)
                    + "|"
                    + text(d, "optional");
        }

        private static String pluginKey(Element p) {
            String group = text(p, "groupId");
            return (group.isEmpty() ? PluginRef.DEFAULT_GROUP : group)
                    + ":"
                    + text(p, "artifactId");
        }

        private static String pluginValue(Element p) {
            return text(p, "version")
                    + "|"
                    + child(p, "configuration").map(EffectivePom::canonical).orElse("")
                    + "|"
                    + child(p, "executions").map(EffectivePom::canonical).orElse("");
        }

        private static String canonical(Node node) {
            StringBuilder sb = new StringBuilder();
            if (node.getNodeType() == Node.ELEMENT_NODE) {
                sb.append('<').append(node.getNodeName()).append('>');
                for (Node c = node.getFirstChild(); c != null; c = c.getNextSibling()) {
                    sb.append(canonical(c));
                }
                sb.append("</").append(node.getNodeName()).append('>');
            } else if (node.getNodeType() == Node.TEXT_NODE
                    || node.getNodeType() == Node.CDATA_SECTION_NODE) {
                sb.append(node.getNodeValue().trim());
            }
            return sb.toString();
        }

        private static Optional<Element> child(Element parent, String name) {
            return children(parent, name).stream().findFirst();
        }

        private static List<Element> children(Element parent, String name) {
            List<Element> result = new ArrayList<>();
            for (Node c = parent.getFirstChild(); c != null; c = c.getNextSibling()) {
                if (c instanceof Element e && (name == null || name.equals(e.getTagName()))) {
                    result.add(e);
                }
            }
            return result;
        }

        private static String text(Element parent, String name) {
            return child(parent, name).map(e -> e.getTextContent().trim()).orElse("");
        }
    }

    // =============================================================================================
    // 10. REPORTING - text and JSON output
    // =============================================================================================

    /**
     * Everything the user sees about a run.
     *
     * @param options the options of the run
     * @param result the migration result
     * @param java Java requirement of the migrated project
     * @param verification --verify outcome, if run
     */
    record Report(
            Options options,
            MigrationResult result,
            JavaRequirement java,
            Optional<Verifier.Outcome> verification) {

        /** Creates the report of a run (before writing). */
        static Report of(Options options, MigrationResult result) {
            return new Report(options, result, result.finalState().java(), Optional.empty());
        }

        /** Returns a copy with the verification outcome. */
        Report withVerification(Optional<Verifier.Outcome> outcome) {
            return new Report(options, result, java, outcome);
        }

        /**
         * Returns the report as JSON-ready maps and lists (stable field names, schema version 1).
         */
        Map<String, Object> toJson(Optional<String> diff) {
            Map<String, Object> json = new LinkedHashMap<>();
            json.put("schemaVersion", 1);
            json.put("tool", "migrate.java");
            json.put("toolVersion", Target.SCRIPT_VERSION);
            json.put("targetMavenVersion", Target.MAVEN_VERSION);
            json.put("project", options.projectDir().toString());
            json.put("mode", options.dryRun() ? "dry-run" : "apply");
            json.put("passes", result.passes());
            json.put("changedFiles", result.changedPaths());
            List<Object> changes = new ArrayList<>();
            for (LoggedChange l : result.log()) {
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("rule", l.rule().id());
                c.put("category", l.rule().category().name());
                c.put("file", l.change().path());
                c.put("action", l.change().content().isPresent() ? "write" : "delete");
                c.put("summary", l.change().summary());
                c.put("details", l.change().details());
                c.put("preventsError", l.change().preventedError());
                c.put("rationale", l.rule().rationale());
                c.put("sources", l.rule().sources());
                changes.add(c);
            }
            json.put("changes", changes);
            Map<String, Object> javaJson = new LinkedHashMap<>();
            javaJson.put("minimumBuildJdk", java.buildJdk());
            javaJson.put("reasons", java.reasons());
            javaJson.put("toolchains", java.toolchains());
            json.put("java", javaJson);
            List<Object> findings = new ArrayList<>();
            for (Finding f : result.findings()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("rule", f.ruleId());
                m.put("severity", f.severity().name());
                m.put("file", f.path());
                m.put("message", f.message());
                findings.add(m);
            }
            json.put("findings", findings);
            verification.ifPresent(v -> json.put("verify", verifyJson(v)));
            diff.ifPresent(d -> json.put("diff", d));
            return json;
        }

        private static Map<String, Object> verifyJson(Verifier.Outcome v) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("status", v.status());
            m.put("message", v.message());
            m.put("maven4ValidateOk", v.maven4ValidateOk());
            m.put("expected", v.expected().stream().map(Report::differenceJson).toList());
            m.put("unexpected", v.unexpected().stream().map(Report::differenceJson).toList());
            return m;
        }

        private static Map<String, Object> differenceJson(Verifier.Difference d) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("project", d.project());
            m.put("key", d.key());
            m.put("before", d.before());
            m.put("after", d.after());
            m.put("explanation", d.explanation());
            return m;
        }
    }

    /** Writes progress notes and the final report in the selected format. */
    static final class Console {
        private final OutputFormat format;
        private final PrintStream out;
        private final PrintStream err;

        /**
         * Creates a console.
         *
         * @param format text output goes to {@code out}; in JSON mode only the JSON document goes
         *     to {@code out} and progress notes go to {@code err}
         * @param out standard output
         * @param err standard error
         */
        Console(OutputFormat format, PrintStream out, PrintStream err) {
            this.format = format;
            this.out = out;
            this.err = err;
        }

        /** Prints the start banner, which always names the target Maven version. */
        void banner(Options options) {
            String line =
                    "migrate.java "
                            + Target.SCRIPT_VERSION
                            + " - target Maven version: "
                            + Target.MAVEN_VERSION
                            + (options.dryRun() ? " (dry run)" : "");
            (format == OutputFormat.TEXT ? out : err).println(line);
        }

        /** Prints a progress note (stderr in JSON mode, so stdout stays valid JSON). */
        void note(String message) {
            (format == OutputFormat.TEXT ? out : err).println(message);
        }

        /** Prints the report and, for dry runs, the diff. */
        void printReport(Report report, Optional<String> diff) {
            if (format == OutputFormat.JSON) {
                out.print(Json.write(report.toJson(diff)));
            } else {
                out.print(TextReport.render(report, diff));
            }
        }
    }

    /** Human-readable rendering of a {@link Report}. */
    static final class TextReport {
        private TextReport() {}

        /** Renders the report as plain text: changes, Java requirement, findings, verification. */
        static String render(Report report, Optional<String> diff) {
            StringBuilder sb = new StringBuilder();
            MigrationResult result = report.result();
            sb.append("Project: ").append(report.options().projectDir()).append('\n');
            sb.append("Target Maven version: ").append(Target.MAVEN_VERSION).append("\n\n");
            appendChanges(sb, result);
            appendJava(sb, report.java());
            appendFindings(sb, result.findings());
            report.verification().ifPresent(v -> appendVerification(sb, v));
            String outcome =
                    report.options().dryRun()
                            ? "Dry run: nothing was written."
                            : "Wrote " + result.changedPaths().size() + " files.";
            sb.append('\n').append(outcome).append('\n');
            diff.filter(d -> !d.isEmpty()).ifPresent(d -> sb.append('\n').append(d));
            return sb.toString();
        }

        private static void appendChanges(StringBuilder sb, MigrationResult result) {
            sb.append("Changes (").append(result.log().size()).append(" in ");
            sb.append(result.changedPaths().size()).append(" files):\n");
            for (LoggedChange l : result.log()) {
                sb.append("  [").append(l.rule().id()).append("] ").append(l.change().path());
                sb.append(": ").append(l.change().summary());
                sb.append(" (").append(l.rule().category().label()).append(")\n");
                l.change().details().forEach(d -> sb.append("      - ").append(d).append('\n'));
                l.change()
                        .preventedError()
                        .ifPresent(e -> sb.append("      prevents: ").append(e).append('\n'));
            }
            if (result.log().isEmpty()) {
                sb.append("  none - the project is already migrated\n");
            }
        }

        private static void appendJava(StringBuilder sb, JavaRequirement java) {
            sb.append("\nMinimum JDK to run the build: ").append(java.buildJdk()).append('\n');
            java.reasons().forEach(r -> sb.append("  - ").append(r).append('\n'));
            if (java.toolchains()) {
                sb.append("  - maven-toolchains-plugin selects the compiler JDK;");
                sb.append(" compile targets were not checked\n");
            }
        }

        private static void appendFindings(StringBuilder sb, List<Finding> findings) {
            long warnings = findings.stream().filter(f -> f.severity() == Severity.WARNING).count();
            sb.append("\nDetected problems that need manual action (").append(warnings);
            sb.append("):\n");
            for (Finding f : findings) {
                sb.append("  ").append(f.severity()).append(" [").append(f.ruleId()).append("] ");
                sb.append(f.path().isEmpty() ? "" : f.path() + ": ")
                        .append(f.message())
                        .append('\n');
            }
            if (findings.isEmpty()) {
                sb.append("  none\n");
            }
        }

        private static void appendVerification(StringBuilder sb, Verifier.Outcome v) {
            sb.append('\n')
                    .append("Verification (")
                    .append(v.status())
                    .append("): ")
                    .append(v.message())
                    .append('\n');
            for (Verifier.Difference d : v.expected()) {
                sb.append("  expected   ")
                        .append(d.project())
                        .append(' ')
                        .append(d.key())
                        .append(": '")
                        .append(d.before())
                        .append("' -> '")
                        .append(d.after())
                        .append("' (")
                        .append(d.explanation())
                        .append(")\n");
            }
            for (Verifier.Difference d : v.unexpected()) {
                sb.append("  WARNING    ")
                        .append(d.project())
                        .append(' ')
                        .append(d.key())
                        .append(": '")
                        .append(d.before())
                        .append("' -> '")
                        .append(d.after())
                        .append("'\n");
            }
        }
    }

    // =============================================================================================
    // CHECKSTYLE.OFF: EmbeddedResource - verbatim third-party scripts, not code
    // 11. EMBEDDED RESOURCES - Maven Wrapper 3.3.4 only-script launchers (Apache License 2.0),
    // copied byte for byte from maven-wrapper-distribution:3.3.4:only-script.zip.
    // MVNW_CMD is stored with LF line breaks and written with CRLF, as distributed.
    // =============================================================================================

    /** The embedded wrapper scripts and their SHA-256 checksums (verified before use). */
    static final class WrapperScripts {
        static final String MVNW =
"""
#!/bin/sh
# ----------------------------------------------------------------------------
# Licensed to the Apache Software Foundation (ASF) under one
# or more contributor license agreements.  See the NOTICE file
# distributed with this work for additional information
# regarding copyright ownership.  The ASF licenses this file
# to you under the Apache License, Version 2.0 (the
# "License"); you may not use this file except in compliance
# with the License.  You may obtain a copy of the License at
#
#    http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing,
# software distributed under the License is distributed on an
# "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
# KIND, either express or implied.  See the License for the
# specific language governing permissions and limitations
# under the License.
# ----------------------------------------------------------------------------

# ----------------------------------------------------------------------------
# Apache Maven Wrapper startup batch script, version 3.3.4
#
# Optional ENV vars
# -----------------
#   JAVA_HOME - location of a JDK home dir, required when download maven via java source
#   MVNW_REPOURL - repo url base for downloading maven distribution
#   MVNW_USERNAME/MVNW_PASSWORD - user and password for downloading maven
#   MVNW_VERBOSE - true: enable verbose log; debug: trace the mvnw script; others: silence the output
# ----------------------------------------------------------------------------

set -euf
[ "${MVNW_VERBOSE-}" != debug ] || set -x

# OS specific support.
native_path() { printf %s\\\\n "$1"; }
case "$(uname)" in
CYGWIN* | MINGW*)
  [ -z "${JAVA_HOME-}" ] || JAVA_HOME="$(cygpath --unix "$JAVA_HOME")"
  native_path() { cygpath --path --windows "$1"; }
  ;;
esac

# set JAVACMD and JAVACCMD
set_java_home() {
  # For Cygwin and MinGW, ensure paths are in Unix format before anything is touched
  if [ -n "${JAVA_HOME-}" ]; then
    if [ -x "$JAVA_HOME/jre/sh/java" ]; then
      # IBM's JDK on AIX uses strange locations for the executables
      JAVACMD="$JAVA_HOME/jre/sh/java"
      JAVACCMD="$JAVA_HOME/jre/sh/javac"
    else
      JAVACMD="$JAVA_HOME/bin/java"
      JAVACCMD="$JAVA_HOME/bin/javac"

      if [ ! -x "$JAVACMD" ] || [ ! -x "$JAVACCMD" ]; then
        echo "The JAVA_HOME environment variable is not defined correctly, so mvnw cannot run." >&2
        echo "JAVA_HOME is set to \\"$JAVA_HOME\\", but \\"\\$JAVA_HOME/bin/java\\" or \\"\\$JAVA_HOME/bin/javac\\" does not exist." >&2
        return 1
      fi
    fi
  else
    JAVACMD="$(
      'set' +e
      'unset' -f command 2>/dev/null
      'command' -v java
    )" || :
    JAVACCMD="$(
      'set' +e
      'unset' -f command 2>/dev/null
      'command' -v javac
    )" || :

    if [ ! -x "${JAVACMD-}" ] || [ ! -x "${JAVACCMD-}" ]; then
      echo "The java/javac command does not exist in PATH nor is JAVA_HOME set, so mvnw cannot run." >&2
      return 1
    fi
  fi
}

# hash string like Java String::hashCode
hash_string() {
  str="${1:-}" h=0
  while [ -n "$str" ]; do
    char="${str%"${str#?}"}"
    h=$(((h * 31 + $(LC_CTYPE=C printf %d "'$char")) % 4294967296))
    str="${str#?}"
  done
  printf %x\\\\n $h
}

verbose() { :; }
[ "${MVNW_VERBOSE-}" != true ] || verbose() { printf %s\\\\n "${1-}"; }

die() {
  printf %s\\\\n "$1" >&2
  exit 1
}

trim() {
  # MWRAPPER-139:
  #   Trims trailing and leading whitespace, carriage returns, tabs, and linefeeds.
  #   Needed for removing poorly interpreted newline sequences when running in more
  #   exotic environments such as mingw bash on Windows.
  printf "%s" "${1}" | tr -d '[:space:]'
}

scriptDir="$(dirname "$0")"
scriptName="$(basename "$0")"

# parse distributionUrl and optional distributionSha256Sum, requires .mvn/wrapper/maven-wrapper.properties
while IFS="=" read -r key value; do
  case "${key-}" in
  distributionUrl) distributionUrl=$(trim "${value-}") ;;
  distributionSha256Sum) distributionSha256Sum=$(trim "${value-}") ;;
  esac
done <"$scriptDir/.mvn/wrapper/maven-wrapper.properties"
[ -n "${distributionUrl-}" ] || die "cannot read distributionUrl property in $scriptDir/.mvn/wrapper/maven-wrapper.properties"

case "${distributionUrl##*/}" in
maven-mvnd-*bin.*)
  MVN_CMD=mvnd.sh _MVNW_REPO_PATTERN=/maven/mvnd/
  case "${PROCESSOR_ARCHITECTURE-}${PROCESSOR_ARCHITEW6432-}:$(uname -a)" in
  *AMD64:CYGWIN* | *AMD64:MINGW*) distributionPlatform=windows-amd64 ;;
  :Darwin*x86_64) distributionPlatform=darwin-amd64 ;;
  :Darwin*arm64) distributionPlatform=darwin-aarch64 ;;
  :Linux*x86_64*) distributionPlatform=linux-amd64 ;;
  *)
    echo "Cannot detect native platform for mvnd on $(uname)-$(uname -m), use pure java version" >&2
    distributionPlatform=linux-amd64
    ;;
  esac
  distributionUrl="${distributionUrl%-bin.*}-$distributionPlatform.zip"
  ;;
maven-mvnd-*) MVN_CMD=mvnd.sh _MVNW_REPO_PATTERN=/maven/mvnd/ ;;
*) MVN_CMD="mvn${scriptName#mvnw}" _MVNW_REPO_PATTERN=/org/apache/maven/ ;;
esac

# apply MVNW_REPOURL and calculate MAVEN_HOME
# maven home pattern: ~/.m2/wrapper/dists/{apache-maven-<version>,maven-mvnd-<version>-<platform>}/<hash>
[ -z "${MVNW_REPOURL-}" ] || distributionUrl="$MVNW_REPOURL$_MVNW_REPO_PATTERN${distributionUrl#*"$_MVNW_REPO_PATTERN"}"
distributionUrlName="${distributionUrl##*/}"
distributionUrlNameMain="${distributionUrlName%.*}"
distributionUrlNameMain="${distributionUrlNameMain%-bin}"
MAVEN_USER_HOME="${MAVEN_USER_HOME:-${HOME}/.m2}"
MAVEN_HOME="${MAVEN_USER_HOME}/wrapper/dists/${distributionUrlNameMain-}/$(hash_string "$distributionUrl")"

exec_maven() {
  unset MVNW_VERBOSE MVNW_USERNAME MVNW_PASSWORD MVNW_REPOURL || :
  exec "$MAVEN_HOME/bin/$MVN_CMD" "$@" || die "cannot exec $MAVEN_HOME/bin/$MVN_CMD"
}

if [ -d "$MAVEN_HOME" ]; then
  verbose "found existing MAVEN_HOME at $MAVEN_HOME"
  exec_maven "$@"
fi

case "${distributionUrl-}" in
*?-bin.zip | *?maven-mvnd-?*-?*.zip) ;;
*) die "distributionUrl is not valid, must match *-bin.zip or maven-mvnd-*.zip, but found '${distributionUrl-}'" ;;
esac

# prepare tmp dir
if TMP_DOWNLOAD_DIR="$(mktemp -d)" && [ -d "$TMP_DOWNLOAD_DIR" ]; then
  clean() { rm -rf -- "$TMP_DOWNLOAD_DIR"; }
  trap clean HUP INT TERM EXIT
else
  die "cannot create temp dir"
fi

mkdir -p -- "${MAVEN_HOME%/*}"

# Download and Install Apache Maven
verbose "Couldn't find MAVEN_HOME, downloading and installing it ..."
verbose "Downloading from: $distributionUrl"
verbose "Downloading to: $TMP_DOWNLOAD_DIR/$distributionUrlName"

# select .zip or .tar.gz
if ! command -v unzip >/dev/null; then
  distributionUrl="${distributionUrl%.zip}.tar.gz"
  distributionUrlName="${distributionUrl##*/}"
fi

# verbose opt
__MVNW_QUIET_WGET=--quiet __MVNW_QUIET_CURL=--silent __MVNW_QUIET_UNZIP=-q __MVNW_QUIET_TAR=''
[ "${MVNW_VERBOSE-}" != true ] || __MVNW_QUIET_WGET='' __MVNW_QUIET_CURL='' __MVNW_QUIET_UNZIP='' __MVNW_QUIET_TAR=v

# normalize http auth
case "${MVNW_PASSWORD:+has-password}" in
'') MVNW_USERNAME='' MVNW_PASSWORD='' ;;
has-password) [ -n "${MVNW_USERNAME-}" ] || MVNW_USERNAME='' MVNW_PASSWORD='' ;;
esac

if [ -z "${MVNW_USERNAME-}" ] && command -v wget >/dev/null; then
  verbose "Found wget ... using wget"
  wget ${__MVNW_QUIET_WGET:+"$__MVNW_QUIET_WGET"} "$distributionUrl" -O "$TMP_DOWNLOAD_DIR/$distributionUrlName" || die "wget: Failed to fetch $distributionUrl"
elif [ -z "${MVNW_USERNAME-}" ] && command -v curl >/dev/null; then
  verbose "Found curl ... using curl"
  curl ${__MVNW_QUIET_CURL:+"$__MVNW_QUIET_CURL"} -f -L -o "$TMP_DOWNLOAD_DIR/$distributionUrlName" "$distributionUrl" || die "curl: Failed to fetch $distributionUrl"
elif set_java_home; then
  verbose "Falling back to use Java to download"
  javaSource="$TMP_DOWNLOAD_DIR/Downloader.java"
  targetZip="$TMP_DOWNLOAD_DIR/$distributionUrlName"
  cat >"$javaSource" <<-END
	public class Downloader extends java.net.Authenticator
	{
	  protected java.net.PasswordAuthentication getPasswordAuthentication()
	  {
	    return new java.net.PasswordAuthentication( System.getenv( "MVNW_USERNAME" ), System.getenv( "MVNW_PASSWORD" ).toCharArray() );
	  }
	  public static void main( String[] args ) throws Exception
	  {
	    setDefault( new Downloader() );
	    java.nio.file.Files.copy( java.net.URI.create( args[0] ).toURL().openStream(), java.nio.file.Paths.get( args[1] ).toAbsolutePath().normalize() );
	  }
	}
	END
  # For Cygwin/MinGW, switch paths to Windows format before running javac and java
  verbose " - Compiling Downloader.java ..."
  "$(native_path "$JAVACCMD")" "$(native_path "$javaSource")" || die "Failed to compile Downloader.java"
  verbose " - Running Downloader.java ..."
  "$(native_path "$JAVACMD")" -cp "$(native_path "$TMP_DOWNLOAD_DIR")" Downloader "$distributionUrl" "$(native_path "$targetZip")"
fi

# If specified, validate the SHA-256 sum of the Maven distribution zip file
if [ -n "${distributionSha256Sum-}" ]; then
  distributionSha256Result=false
  if [ "$MVN_CMD" = mvnd.sh ]; then
    echo "Checksum validation is not supported for maven-mvnd." >&2
    echo "Please disable validation by removing 'distributionSha256Sum' from your maven-wrapper.properties." >&2
    exit 1
  elif command -v sha256sum >/dev/null; then
    if echo "$distributionSha256Sum  $TMP_DOWNLOAD_DIR/$distributionUrlName" | sha256sum -c - >/dev/null 2>&1; then
      distributionSha256Result=true
    fi
  elif command -v shasum >/dev/null; then
    if echo "$distributionSha256Sum  $TMP_DOWNLOAD_DIR/$distributionUrlName" | shasum -a 256 -c >/dev/null 2>&1; then
      distributionSha256Result=true
    fi
  else
    echo "Checksum validation was requested but neither 'sha256sum' or 'shasum' are available." >&2
    echo "Please install either command, or disable validation by removing 'distributionSha256Sum' from your maven-wrapper.properties." >&2
    exit 1
  fi
  if [ $distributionSha256Result = false ]; then
    echo "Error: Failed to validate Maven distribution SHA-256, your Maven distribution might be compromised." >&2
    echo "If you updated your Maven version, you need to update the specified distributionSha256Sum property." >&2
    exit 1
  fi
fi

# unzip and move
if command -v unzip >/dev/null; then
  unzip ${__MVNW_QUIET_UNZIP:+"$__MVNW_QUIET_UNZIP"} "$TMP_DOWNLOAD_DIR/$distributionUrlName" -d "$TMP_DOWNLOAD_DIR" || die "failed to unzip"
else
  tar xzf${__MVNW_QUIET_TAR:+"$__MVNW_QUIET_TAR"} "$TMP_DOWNLOAD_DIR/$distributionUrlName" -C "$TMP_DOWNLOAD_DIR" || die "failed to untar"
fi

# Find the actual extracted directory name (handles snapshots where filename != directory name)
actualDistributionDir=""

# First try the expected directory name (for regular distributions)
if [ -d "$TMP_DOWNLOAD_DIR/$distributionUrlNameMain" ]; then
  if [ -f "$TMP_DOWNLOAD_DIR/$distributionUrlNameMain/bin/$MVN_CMD" ]; then
    actualDistributionDir="$distributionUrlNameMain"
  fi
fi

# If not found, search for any directory with the Maven executable (for snapshots)
if [ -z "$actualDistributionDir" ]; then
  # enable globbing to iterate over items
  set +f
  for dir in "$TMP_DOWNLOAD_DIR"/*; do
    if [ -d "$dir" ]; then
      if [ -f "$dir/bin/$MVN_CMD" ]; then
        actualDistributionDir="$(basename "$dir")"
        break
      fi
    fi
  done
  set -f
fi

if [ -z "$actualDistributionDir" ]; then
  verbose "Contents of $TMP_DOWNLOAD_DIR:"
  verbose "$(ls -la "$TMP_DOWNLOAD_DIR")"
  die "Could not find Maven distribution directory in extracted archive"
fi

verbose "Found extracted Maven distribution directory: $actualDistributionDir"
printf %s\\\\n "$distributionUrl" >"$TMP_DOWNLOAD_DIR/$actualDistributionDir/mvnw.url"
mv -- "$TMP_DOWNLOAD_DIR/$actualDistributionDir" "$MAVEN_HOME" || [ -d "$MAVEN_HOME" ] || die "fail to move MAVEN_HOME"

clean || :
exec_maven "$@"
""";

        static final String MVNW_SHA256 =
                "cae96cef89ebea3531221f4ae17c23cf8edf67d00eae8306d4186ae1bbed4d02";

        static final String MVNW_CMD =
"""
<# : batch portion
@REM ----------------------------------------------------------------------------
@REM Licensed to the Apache Software Foundation (ASF) under one
@REM or more contributor license agreements.  See the NOTICE file
@REM distributed with this work for additional information
@REM regarding copyright ownership.  The ASF licenses this file
@REM to you under the Apache License, Version 2.0 (the
@REM "License"); you may not use this file except in compliance
@REM with the License.  You may obtain a copy of the License at
@REM
@REM    http://www.apache.org/licenses/LICENSE-2.0
@REM
@REM Unless required by applicable law or agreed to in writing,
@REM software distributed under the License is distributed on an
@REM "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
@REM KIND, either express or implied.  See the License for the
@REM specific language governing permissions and limitations
@REM under the License.
@REM ----------------------------------------------------------------------------

@REM ----------------------------------------------------------------------------
@REM Apache Maven Wrapper startup batch script, version 3.3.4
@REM
@REM Optional ENV vars
@REM   MVNW_REPOURL - repo url base for downloading maven distribution
@REM   MVNW_USERNAME/MVNW_PASSWORD - user and password for downloading maven
@REM   MVNW_VERBOSE - true: enable verbose log; others: silence the output
@REM ----------------------------------------------------------------------------

@IF "%__MVNW_ARG0_NAME__%"=="" (SET __MVNW_ARG0_NAME__=%~nx0)
@SET __MVNW_CMD__=
@SET __MVNW_ERROR__=
@SET __MVNW_PSMODULEP_SAVE=%PSModulePath%
@SET PSModulePath=
@FOR /F "usebackq tokens=1* delims==" %%A IN (`powershell -noprofile "& {$scriptDir='%~dp0'; $script='%__MVNW_ARG0_NAME__%'; icm -ScriptBlock ([Scriptblock]::Create((Get-Content -Raw '%~f0'))) -NoNewScope}"`) DO @(
  IF "%%A"=="MVN_CMD" (set __MVNW_CMD__=%%B) ELSE IF "%%B"=="" (echo %%A) ELSE (echo %%A=%%B)
)
@SET PSModulePath=%__MVNW_PSMODULEP_SAVE%
@SET __MVNW_PSMODULEP_SAVE=
@SET __MVNW_ARG0_NAME__=
@SET MVNW_USERNAME=
@SET MVNW_PASSWORD=
@IF NOT "%__MVNW_CMD__%"=="" ("%__MVNW_CMD__%" %*)
@echo Cannot start maven from wrapper >&2 && exit /b 1
@GOTO :EOF
: end batch / begin powershell #>

$ErrorActionPreference = "Stop"
if ($env:MVNW_VERBOSE -eq "true") {
  $VerbosePreference = "Continue"
}

# calculate distributionUrl, requires .mvn/wrapper/maven-wrapper.properties
$distributionUrl = (Get-Content -Raw "$scriptDir/.mvn/wrapper/maven-wrapper.properties" | ConvertFrom-StringData).distributionUrl
if (!$distributionUrl) {
  Write-Error "cannot read distributionUrl property in $scriptDir/.mvn/wrapper/maven-wrapper.properties"
}

switch -wildcard -casesensitive ( $($distributionUrl -replace '^.*/','') ) {
  "maven-mvnd-*" {
    $USE_MVND = $true
    $distributionUrl = $distributionUrl -replace '-bin\\.[^.]*$',"-windows-amd64.zip"
    $MVN_CMD = "mvnd.cmd"
    break
  }
  default {
    $USE_MVND = $false
    $MVN_CMD = $script -replace '^mvnw','mvn'
    break
  }
}

# apply MVNW_REPOURL and calculate MAVEN_HOME
# maven home pattern: ~/.m2/wrapper/dists/{apache-maven-<version>,maven-mvnd-<version>-<platform>}/<hash>
if ($env:MVNW_REPOURL) {
  $MVNW_REPO_PATTERN = if ($USE_MVND -eq $False) { "/org/apache/maven/" } else { "/maven/mvnd/" }
  $distributionUrl = "$env:MVNW_REPOURL$MVNW_REPO_PATTERN$($distributionUrl -replace "^.*$MVNW_REPO_PATTERN",'')"
}
$distributionUrlName = $distributionUrl -replace '^.*/',''
$distributionUrlNameMain = $distributionUrlName -replace '\\.[^.]*$','' -replace '-bin$',''

$MAVEN_M2_PATH = "$HOME/.m2"
if ($env:MAVEN_USER_HOME) {
  $MAVEN_M2_PATH = "$env:MAVEN_USER_HOME"
}

if (-not (Test-Path -Path $MAVEN_M2_PATH)) {
    New-Item -Path $MAVEN_M2_PATH -ItemType Directory | Out-Null
}

$MAVEN_WRAPPER_DISTS = $null
if ((Get-Item $MAVEN_M2_PATH).Target[0] -eq $null) {
  $MAVEN_WRAPPER_DISTS = "$MAVEN_M2_PATH/wrapper/dists"
} else {
  $MAVEN_WRAPPER_DISTS = (Get-Item $MAVEN_M2_PATH).Target[0] + "/wrapper/dists"
}

$MAVEN_HOME_PARENT = "$MAVEN_WRAPPER_DISTS/$distributionUrlNameMain"
$MAVEN_HOME_NAME = ([System.Security.Cryptography.SHA256]::Create().ComputeHash([byte[]][char[]]$distributionUrl) | ForEach-Object {$_.ToString("x2")}) -join ''
$MAVEN_HOME = "$MAVEN_HOME_PARENT/$MAVEN_HOME_NAME"

if (Test-Path -Path "$MAVEN_HOME" -PathType Container) {
  Write-Verbose "found existing MAVEN_HOME at $MAVEN_HOME"
  Write-Output "MVN_CMD=$MAVEN_HOME/bin/$MVN_CMD"
  exit $?
}

if (! $distributionUrlNameMain -or ($distributionUrlName -eq $distributionUrlNameMain)) {
  Write-Error "distributionUrl is not valid, must end with *-bin.zip, but found $distributionUrl"
}

# prepare tmp dir
$TMP_DOWNLOAD_DIR_HOLDER = New-TemporaryFile
$TMP_DOWNLOAD_DIR = New-Item -Itemtype Directory -Path "$TMP_DOWNLOAD_DIR_HOLDER.dir"
$TMP_DOWNLOAD_DIR_HOLDER.Delete() | Out-Null
trap {
  if ($TMP_DOWNLOAD_DIR.Exists) {
    try { Remove-Item $TMP_DOWNLOAD_DIR -Recurse -Force | Out-Null }
    catch { Write-Warning "Cannot remove $TMP_DOWNLOAD_DIR" }
  }
}

New-Item -Itemtype Directory -Path "$MAVEN_HOME_PARENT" -Force | Out-Null

# Download and Install Apache Maven
Write-Verbose "Couldn't find MAVEN_HOME, downloading and installing it ..."
Write-Verbose "Downloading from: $distributionUrl"
Write-Verbose "Downloading to: $TMP_DOWNLOAD_DIR/$distributionUrlName"

$webclient = New-Object System.Net.WebClient
if ($env:MVNW_USERNAME -and $env:MVNW_PASSWORD) {
  $webclient.Credentials = New-Object System.Net.NetworkCredential($env:MVNW_USERNAME, $env:MVNW_PASSWORD)
}
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
$webclient.DownloadFile($distributionUrl, "$TMP_DOWNLOAD_DIR/$distributionUrlName") | Out-Null

# If specified, validate the SHA-256 sum of the Maven distribution zip file
$distributionSha256Sum = (Get-Content -Raw "$scriptDir/.mvn/wrapper/maven-wrapper.properties" | ConvertFrom-StringData).distributionSha256Sum
if ($distributionSha256Sum) {
  if ($USE_MVND) {
    Write-Error "Checksum validation is not supported for maven-mvnd. `nPlease disable validation by removing 'distributionSha256Sum' from your maven-wrapper.properties."
  }
  Import-Module $PSHOME\\Modules\\Microsoft.PowerShell.Utility -Function Get-FileHash
  if ((Get-FileHash "$TMP_DOWNLOAD_DIR/$distributionUrlName" -Algorithm SHA256).Hash.ToLower() -ne $distributionSha256Sum) {
    Write-Error "Error: Failed to validate Maven distribution SHA-256, your Maven distribution might be compromised. If you updated your Maven version, you need to update the specified distributionSha256Sum property."
  }
}

# unzip and move
Expand-Archive "$TMP_DOWNLOAD_DIR/$distributionUrlName" -DestinationPath "$TMP_DOWNLOAD_DIR" | Out-Null

# Find the actual extracted directory name (handles snapshots where filename != directory name)
$actualDistributionDir = ""

# First try the expected directory name (for regular distributions)
$expectedPath = Join-Path "$TMP_DOWNLOAD_DIR" "$distributionUrlNameMain"
$expectedMvnPath = Join-Path "$expectedPath" "bin/$MVN_CMD"
if ((Test-Path -Path $expectedPath -PathType Container) -and (Test-Path -Path $expectedMvnPath -PathType Leaf)) {
  $actualDistributionDir = $distributionUrlNameMain
}

# If not found, search for any directory with the Maven executable (for snapshots)
if (!$actualDistributionDir) {
  Get-ChildItem -Path "$TMP_DOWNLOAD_DIR" -Directory | ForEach-Object {
    $testPath = Join-Path $_.FullName "bin/$MVN_CMD"
    if (Test-Path -Path $testPath -PathType Leaf) {
      $actualDistributionDir = $_.Name
    }
  }
}

if (!$actualDistributionDir) {
  Write-Error "Could not find Maven distribution directory in extracted archive"
}

Write-Verbose "Found extracted Maven distribution directory: $actualDistributionDir"
Rename-Item -Path "$TMP_DOWNLOAD_DIR/$actualDistributionDir" -NewName $MAVEN_HOME_NAME | Out-Null
try {
  Move-Item -Path "$TMP_DOWNLOAD_DIR/$MAVEN_HOME_NAME" -Destination $MAVEN_HOME_PARENT | Out-Null
} catch {
  if (! (Test-Path -Path "$MAVEN_HOME" -PathType Container)) {
    Write-Error "fail to move MAVEN_HOME"
  }
} finally {
  try { Remove-Item $TMP_DOWNLOAD_DIR -Recurse -Force | Out-Null }
  catch { Write-Warning "Cannot remove $TMP_DOWNLOAD_DIR" }
}

Write-Output "MVN_CMD=$MAVEN_HOME/bin/$MVN_CMD"
""";

        static final String MVNW_CMD_SHA256 =
                "46eedb8419bd14fe70d5bb2916d7b6f51806e51b39d5b76a42610384ca929c1c";

        // CHECKSTYLE.ON: EmbeddedResource

        private WrapperScripts() {}

        /** Returns mvnw (LF line breaks, executable), verified against its checksum. */
        static FileContent mvnw() {
            return verified("mvnw", MVNW, MVNW_SHA256, /* executable= */ true);
        }

        /** Returns mvnw.cmd (CRLF line breaks), verified against its checksum. */
        static FileContent mvnwCmd() {
            return verified(
                    "mvnw.cmd",
                    LineEndings.convert(MVNW_CMD, "\r\n"),
                    MVNW_CMD_SHA256,
                    /* executable= */ false);
        }

        private static FileContent verified(
                String name, String text, String expectedSha256, boolean executable) {
            try {
                byte[] digest =
                        MessageDigest.getInstance("SHA-256")
                                .digest(text.getBytes(StandardCharsets.UTF_8));
                if (!HexFormat.of().formatHex(digest).equals(expectedSha256)) {
                    throw new IllegalStateException(
                            "embedded "
                                    + name
                                    + " does not match its SHA-256; the script file was altered");
                }
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException("SHA-256 is not available", e);
            }
            return new FileContent(text, TextFormat.UTF8, executable);
        }
    }
}
