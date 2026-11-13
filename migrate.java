/*
 * migrate.java - migrates a Maven 3 project to Maven 4.0.0-rc-7.
 *
 * Run it with nothing but a JDK 17 (or newer):
 *
 *     java migrate.java [options] <project-directory>
 *
 * OVERVIEW (read this first)
 * --------------------------
 * The file is one Java source file so that the JDK 17 source launcher can run it without a
 * compilation step, a build tool, or any third-party library. It is organised in numbered
 * sections; each section is a group of small nested types inside the single top-level class:
 *
 *   1. Target constants ....... the one Maven version this script targets, and facts about it.
 *   2. Entry point and CLI .... argument parsing, exit codes, orchestration of one run.
 *   3. Text and XML ........... lossless text files, edits, and a comment/format preserving
 *                               XML syntax tree. Nothing here knows about Maven.
 *   4. Project model .......... POMs, parent/module relations, property interpolation, and the
 *                               read-only view of everything outside the editable files.
 *   5. Rule API and engine .... the Rule interface, findings, and the generic engine that runs
 *                               rules until the project no longer changes.
 *   6. Shared Maven knowledge . version comparison, version ranges, the plugin compatibility
 *                               table, and the per-project Java requirement.
 *   7. RULES .................. one self-contained class per migration step.
 *   8. RULE REGISTRY .......... the single list that decides which rules run, and in which order.
 *   9. Verification ........... the opt-in --verify mode (runs Maven before and after).
 *  10. Reporting .............. unified diffs, the text report, and the JSON report.
 *  11. Disk and process I/O ... the only code that touches the file system or starts processes.
 *
 * DATA FLOW
 * ---------
 *   disk --(DiskProjectLoader)--> Project (immutable snapshot)
 *        --(Engine + registry)--> Project' + change log + follow-ups      [pure, no I/O]
 *        --(Reports)-----------> diff / summary / JSON
 *        --(DiskWriter)--------> atomic writes, only when not --dry-run
 *
 * HOW TO ADD OR CHANGE A MIGRATION RULE
 * -------------------------------------
 * Write one class that implements Rule in section 7 and add one line to RuleRegistry.all() in
 * section 8. The engine never needs to change. See docs/ARCHITECTURE.md for a worked example.
 *
 * Every rule carries its sources (official documentation, Maven source code, or an experiment);
 * the complete list with access dates is in SOURCES.md.
 */

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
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
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Maven 3 to Maven 4 migration script; see the overview at the top of this file.
 *
 * <p>The class is only a namespace for the nested types and is never instantiated.
 */
final class Migrate {

  private Migrate() {}

  // Section 1: Target constants

  /**
   * The one Maven release this script migrates to.
   *
   * <p>This is the only place the target version is defined. There is deliberately no command line
   * option for it: every rule below was researched and tested against exactly this release, so
   * supporting another release means re-doing that research and rebuilding the script.
   *
   * <p>Source: https://maven.apache.org/docs/history.html (4.0.0-rc-7, released 2026-09-24, is the
   * newest Maven 4 release; no 4.0.0 GA exists yet).
   */
  static final String TARGET_MAVEN_VERSION = "4.0.0-rc-7";

  /**
   * Minimum Java version needed to run the target Maven version.
   *
   * <p>Source: https://maven.apache.org/docs/history.html ("4.0.0-rc-7 ... Java 17").
   */
  static final int MAVEN_MIN_JAVA = 17;

  /** POM model version introduced by Maven 4; required for all Maven 4 only POM features. */
  static final String TARGET_MODEL_VERSION = "4.1.0";

  /** Model version of Maven 3 POMs. */
  static final String LEGACY_MODEL_VERSION = "4.0.0";

  /** Prefix shared by all POM XML namespaces; the model version is appended to it. */
  static final String POM_NAMESPACE_PREFIX = "http://maven.apache.org/POM/";

  /** Value of {@code xsi:schemaLocation} for a POM of the target model version. */
  static final String TARGET_SCHEMA_LOCATION =
      POM_NAMESPACE_PREFIX
          + TARGET_MODEL_VERSION
          + " https://maven.apache.org/xsd/maven-"
          + TARGET_MODEL_VERSION
          + ".xsd";

  /** Group id Maven assumes for a plugin that declares none. */
  static final String DEFAULT_PLUGIN_GROUP = "org.apache.maven.plugins";

  /**
   * SHA-256 checksums of the target Maven binary distributions, keyed by file name suffix.
   *
   * <p>Used to keep an existing {@code distributionSha256Sum} in the wrapper configuration valid.
   * Computed from the artifacts on Maven Central on 2026-11-13.
   */
  static final Map<String, String> TARGET_DISTRIBUTION_SHA256 =
      Map.of(
          "-bin.zip", "6ef648cbd5d06c4669fb43256b2fd03954019d97ab4f42fdfaa0a2d46ede9f2e",
          "-bin.tar.gz", "951c63267687d418bb9c06c08e25544328583519919b96617aa722f813b19e6f");

  /**
   * Versions of the plugins that Maven {@value #TARGET_MAVEN_VERSION} binds to the built-in
   * lifecycles when a project does not choose a version itself.
   *
   * <p>Source: {@code org/apache/maven/lifecycle/plugin-versions.properties} inside {@code
   * maven-core-4.0.0-rc-7.jar}.
   */
  static final Map<String, String> MAVEN_DEFAULT_PLUGIN_VERSIONS =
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

  // Section 2: Entry point and command line

  /**
   * Program entry point.
   *
   * @param args command line arguments, see {@link Cli#USAGE}
   */
  public static void main(String[] args) {
    Application application = new Application(System.out, System.err, new DiskProcessRunner());
    System.exit(application.run(args));
  }

  /** Process exit codes; stable, so that scripts and CI jobs can rely on them. */
  static final class ExitCode {
    /** The run finished; changes were written, or (with --dry-run) would be written, or none. */
    static final int OK = 0;

    /** The run was aborted by an error; no file was modified. */
    static final int ERROR = 1;

    /** The command line was invalid. */
    static final int USAGE = 2;

    /** The Git working tree has uncommitted changes and --force was not given. */
    static final int DIRTY_WORKING_TREE = 3;

    /** --verify found a Maven failure or an effective POM difference no rule explains. */
    static final int VERIFY_FAILED = 4;

    private ExitCode() {}
  }

  /** Output format of the final report. */
  enum Format {
    /** Human readable text. */
    TEXT,
    /** One JSON document on standard output; see README for the schema. */
    JSON
  }

  /**
   * Parsed command line options.
   *
   * @param projectDir the project directory to migrate
   * @param dryRun whether to only show what would change
   * @param force whether to run despite uncommitted Git changes
   * @param verify whether to run Maven before and after and compare the effective POMs
   * @param format report format
   * @param maven3Command explicit Maven 3 command for --verify, empty to auto-detect
   * @param maven4Command explicit Maven 4 command for --verify, empty to auto-detect
   * @param localRepository explicit local repository to read parent POMs and plugins from
   * @param skippedRules rule ids that must not run
   * @param enabledRules ids of opt-in rules that should run
   * @param listRules whether to print the rule catalogue and exit
   * @param help whether to print the usage text and exit
   */
  record Options(
      Optional<Path> projectDir,
      boolean dryRun,
      boolean force,
      boolean verify,
      Format format,
      Optional<String> maven3Command,
      Optional<String> maven4Command,
      Optional<Path> localRepository,
      Set<String> skippedRules,
      Set<String> enabledRules,
      boolean listRules,
      boolean help) {}

  /** Command line parsing; pure, so it can be tested without running a migration. */
  static final class Cli {
    /** Usage text printed by --help and after a usage error. */
    static final String USAGE =
        String.join(
            System.lineSeparator(),
            "Usage: java migrate.java [options] <project-directory>",
            "",
            "Migrates a Maven 3 project to Maven " + TARGET_MAVEN_VERSION + ".",
            "",
            "Options:",
            "  --dry-run            Show a unified diff of every planned change, write nothing.",
            "  --force              Run even if the Git working tree has uncommitted changes.",
            "  --verify             Run Maven before and after the migration and compare the",
            "                       effective POMs (needs Maven 3 and Maven 4, see README).",
            "  --mvn3 <command>     Maven 3 command for --verify (default: mvn, or the wrapper).",
            "  --mvn4 <command>     Maven 4 command for --verify (default: the migrated wrapper,",
            "                       or mvn).",
            "  --local-repo <dir>   Local repository to read parent POMs and plugins from",
            "                       (default: ~/.m2/repository). It is never written to.",
            "  --format text|json   Report format (default: text).",
            "  --skip <rule-id>     Do not run this rule (repeatable).",
            "  --enable <rule-id>   Run this opt-in rule (repeatable).",
            "  --list-rules         Print all rules with their rationale and sources, then exit.",
            "  --help               Print this help, then exit.",
            "",
            "Exit codes: 0 ok, 1 error, 2 usage, 3 uncommitted Git changes, 4 --verify failed.");

    private Cli() {}

    /**
     * Parses the command line.
     *
     * @param args raw arguments
     * @return the parsed options
     * @throws UsageException if an option is unknown, lacks its value, or the directory is missing
     */
    static Options parse(String[] args) {
      Optional<Path> projectDir = Optional.empty();
      boolean dryRun = false;
      boolean force = false;
      boolean verify = false;
      boolean listRules = false;
      boolean help = false;
      Format format = Format.TEXT;
      Optional<String> maven3 = Optional.empty();
      Optional<String> maven4 = Optional.empty();
      Optional<Path> localRepository = Optional.empty();
      Set<String> skipped = new LinkedHashSet<>();
      Set<String> enabled = new LinkedHashSet<>();
      Deque<String> queue = new ArrayDeque<>(Arrays.asList(args));
      while (!queue.isEmpty()) {
        String arg = queue.removeFirst();
        switch (arg) {
          case "--dry-run" -> dryRun = true;
          case "--force" -> force = true;
          case "--verify" -> verify = true;
          case "--list-rules" -> listRules = true;
          case "--help", "-h" -> help = true;
          case "--format" -> format = parseFormat(value(arg, queue));
          case "--mvn3" -> maven3 = Optional.of(value(arg, queue));
          case "--mvn4" -> maven4 = Optional.of(value(arg, queue));
          case "--local-repo" -> localRepository = Optional.of(Path.of(value(arg, queue)));
          case "--skip" -> skipped.add(value(arg, queue));
          case "--enable" -> enabled.add(value(arg, queue));
          default -> {
            if (arg.startsWith("-")) {
              throw new UsageException("Unknown option: " + arg);
            }
            if (projectDir.isPresent()) {
              throw new UsageException("Only one project directory can be given, got also: " + arg);
            }
            projectDir = Optional.of(Path.of(arg));
          }
        }
      }
      if (projectDir.isEmpty() && !help && !listRules) {
        throw new UsageException("Missing <project-directory>.");
      }
      if (dryRun && verify) {
        throw new UsageException(
            "--verify needs the migrated files on disk and cannot be combined with --dry-run.");
      }
      return new Options(
          projectDir,
          dryRun,
          force,
          verify,
          format,
          maven3,
          maven4,
          localRepository,
          Set.copyOf(skipped),
          Set.copyOf(enabled),
          listRules,
          help);
    }

    private static String value(String option, Deque<String> queue) {
      if (queue.isEmpty()) {
        throw new UsageException("Option " + option + " needs a value.");
      }
      return queue.removeFirst();
    }

    private static Format parseFormat(String value) {
      return switch (value) {
        case "text" -> Format.TEXT;
        case "json" -> Format.JSON;
        default -> throw new UsageException("Unknown format '" + value + "', use text or json.");
      };
    }
  }

  /** Thrown for an invalid command line; reported together with the usage text. */
  static final class UsageException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param message what is wrong with the command line
     */
    UsageException(String message) {
      super(message);
    }
  }

  /**
   * Thrown when the migration cannot continue; the message is shown to the user as is.
   *
   * <p>Nothing has been written when this is thrown before the write phase, and each file is
   * written atomically, so a project is never left with a half-written file.
   */
  static final class MigrationException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param message a complete, user readable description of the problem
     */
    MigrationException(String message) {
      super(message);
    }

    /**
     * Creates the exception.
     *
     * @param message a complete, user readable description of the problem
     * @param cause the underlying failure
     */
    MigrationException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /**
   * One run of the script: parse arguments, load, migrate, report, write.
   *
   * <p>All collaborators that touch the outside world are passed in, so the orchestration can be
   * exercised in tests.
   */
  static final class Application {
    private final PrintStream out;
    private final PrintStream err;
    private final ProcessRunner processes;

    /**
     * Creates the application.
     *
     * @param out stream for the report
     * @param err stream for errors and, with JSON output, for progress messages
     * @param processes runner for external commands (git, mvn)
     */
    Application(PrintStream out, PrintStream err, ProcessRunner processes) {
      this.out = out;
      this.err = err;
      this.processes = processes;
    }

    /**
     * Runs the script.
     *
     * @param args command line arguments
     * @return the process exit code, one of {@link ExitCode}
     */
    int run(String[] args) {
      try {
        Options options = Cli.parse(args);
        if (options.help()) {
          out.println(Cli.USAGE);
          return ExitCode.OK;
        }
        if (options.listRules()) {
          out.print(Reports.ruleCatalogue(RuleRegistry.all()));
          return ExitCode.OK;
        }
        return migrate(options);
      } catch (UsageException e) {
        err.println("ERROR: " + e.getMessage());
        err.println();
        err.println(Cli.USAGE);
        return ExitCode.USAGE;
      } catch (MigrationException e) {
        err.println("ERROR: " + e.getMessage());
        err.println("No file was modified.");
        return ExitCode.ERROR;
      }
    }

    private int migrate(Options options) {
      Path projectDir = options.projectDir().orElseThrow().toAbsolutePath().normalize();
      if (!Files.isDirectory(projectDir)) {
        throw new MigrationException("Not a directory: " + projectDir);
      }
      Optional<String> dirty = GitGuard.uncommittedChanges(projectDir, processes);
      if (dirty.isPresent() && !options.force() && !options.dryRun()) {
        err.println("ERROR: " + dirty.get());
        err.println("Commit or stash the changes, or pass --force. No file was modified.");
        return ExitCode.DIRTY_WORKING_TREE;
      }

      Path localRepository =
          options.localRepository().orElseGet(DiskSurroundings::defaultRepository);
      Project before = DiskProjectLoader.load(projectDir, localRepository);
      List<Rule> rules = RuleRegistry.active(options.skippedRules(), options.enabledRules());
      MigrationResult result = Engine.run(before, rules);

      Optional<VerifyResult> verification = Optional.empty();
      if (options.verify()) {
        Verifier verifier = new Verifier(projectDir, options, processes, err, rules);
        verification =
            Optional.of(verifier.verify(result, () -> write(projectDir, options, result)));
      } else {
        write(projectDir, options, result);
      }

      Report report = Report.of(projectDir, options, result, verification);
      out.print(options.format() == Format.JSON ? Reports.json(report) : Reports.text(report));
      out.flush();
      boolean verifyFailed = verification.map(VerifyResult::failed).orElse(false);
      return verifyFailed ? ExitCode.VERIFY_FAILED : ExitCode.OK;
    }

    private static void write(Path projectDir, Options options, MigrationResult result) {
      if (!options.dryRun()) {
        DiskWriter.write(projectDir, result.before(), result.after());
      }
    }
  }

  // Section 3: Text files, edits, and a lossless XML syntax tree

  /** Byte order mark found at the start of a file; kept so the file is written back identically. */
  enum Bom {
    /** No byte order mark. */
    NONE(new int[] {}, StandardCharsets.UTF_8),
    /** UTF-8 byte order mark. */
    UTF_8(new int[] {0xEF, 0xBB, 0xBF}, StandardCharsets.UTF_8),
    /** UTF-16 big endian byte order mark. */
    UTF_16BE(new int[] {0xFE, 0xFF}, StandardCharsets.UTF_16BE),
    /** UTF-16 little endian byte order mark. */
    UTF_16LE(new int[] {0xFF, 0xFE}, StandardCharsets.UTF_16LE);

    private final int[] bytes;
    private final Charset charset;

    Bom(int[] bytes, Charset charset) {
      this.bytes = bytes;
      this.charset = charset;
    }

    /**
     * Returns the number of bytes of the mark.
     *
     * @return the length in bytes
     */
    int length() {
      return bytes.length;
    }

    /**
     * Returns the encoding the mark stands for.
     *
     * @return the charset
     */
    Charset charset() {
      return charset;
    }

    /**
     * Tells whether file content starts with this mark.
     *
     * @param content raw file content
     * @return true if the first bytes are this mark
     */
    boolean startsFile(byte[] content) {
      if (bytes.length == 0 || content.length < bytes.length) {
        return false;
      }
      for (int i = 0; i < bytes.length; i++) {
        if ((content[i] & 0xFF) != bytes[i]) {
          return false;
        }
      }
      return true;
    }

    /**
     * Finds the byte order mark of file content.
     *
     * @param content raw file content
     * @return the mark, {@link #NONE} if there is none
     */
    static Bom detect(byte[] content) {
      for (Bom bom : List.of(UTF_8, UTF_16BE, UTF_16LE)) {
        if (bom.startsFile(content)) {
          return bom;
        }
      }
      return NONE;
    }

    /**
     * Writes the bytes of the mark.
     *
     * @param target receives the bytes
     */
    void writeTo(ByteArrayOutputStream target) {
      for (int value : bytes) {
        target.write(value);
      }
    }
  }

  /**
   * An editable text file together with everything needed to write it back byte-identically.
   *
   * @param path path relative to the project directory, with {@code /} as separator
   * @param text decoded content, without the byte order mark
   * @param charset encoding the file was read with and will be written with
   * @param bom byte order mark of the file
   */
  record TextFile(String path, String text, Charset charset, Bom bom) {

    private static final Pattern XML_ENCODING =
        Pattern.compile("^<\\?xml[^>]*?encoding\\s*=\\s*[\"']([A-Za-z0-9._-]+)[\"']");

    /**
     * Decodes raw file content.
     *
     * <p>The encoding is taken from the byte order mark, else from the XML declaration, else UTF-8.
     * Decoding is strict: content that is not valid in that encoding is rejected instead of being
     * silently replaced, because writing it back would corrupt the file.
     *
     * @param path project relative path, used in error messages
     * @param content raw bytes
     * @return the decoded file
     * @throws MigrationException if the content cannot be decoded and re-encoded losslessly
     */
    static TextFile decode(String path, byte[] content) {
      Bom bom = Bom.detect(content);
      Charset charset = bom == Bom.NONE ? declaredCharset(path, content) : bom.charset();
      ByteBuffer body = ByteBuffer.wrap(content, bom.length(), content.length - bom.length());
      try {
        String text =
            charset
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(body)
                .toString();
        TextFile file = new TextFile(path, text, charset, bom);
        if (!Arrays.equals(file.encode(), content)) {
          throw new MigrationException(
              path + ": cannot be re-encoded losslessly as " + charset + "; refusing to touch it.");
        }
        return file;
      } catch (CharacterCodingException e) {
        throw new MigrationException(
            path + ": content is not valid " + charset + "; fix the file encoding first.", e);
      }
    }

    /**
     * Decodes a file that has no declared encoding, such as {@code .mvn/maven.config}.
     *
     * <p>UTF-8 is tried first; content that is not valid UTF-8 is read as ISO-8859-1, which maps
     * every byte to one character and therefore always round-trips.
     *
     * @param path project relative path
     * @param content raw bytes
     * @return the decoded file
     */
    static TextFile decodeLeniently(String path, byte[] content) {
      try {
        return decode(path, content);
      } catch (MigrationException e) {
        return new TextFile(
            path,
            new String(content, StandardCharsets.ISO_8859_1),
            StandardCharsets.ISO_8859_1,
            Bom.NONE);
      }
    }

    private static Charset declaredCharset(String path, byte[] content) {
      int probeLength = Math.min(content.length, 200);
      String probe = new String(content, 0, probeLength, StandardCharsets.ISO_8859_1);
      Matcher matcher = XML_ENCODING.matcher(probe);
      if (!matcher.find()) {
        return StandardCharsets.UTF_8;
      }
      try {
        return Charset.forName(matcher.group(1));
      } catch (IllegalArgumentException e) {
        throw new MigrationException(
            path + ": unsupported encoding '" + matcher.group(1) + "' in the XML declaration.", e);
      }
    }

    /**
     * Encodes the file for writing.
     *
     * @return byte order mark (if any) followed by the encoded text
     */
    byte[] encode() {
      ByteArrayOutputStream bytes = new ByteArrayOutputStream(text.length() + bom.length());
      bom.writeTo(bytes);
      try {
        ByteBuffer encoded =
            charset
                .newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .encode(CharBuffer.wrap(text));
        bytes.write(encoded.array(), encoded.arrayOffset(), encoded.remaining());
      } catch (CharacterCodingException e) {
        throw new MigrationException(
            path + ": new content cannot be encoded as " + charset + ".", e);
      }
      return bytes.toByteArray();
    }

    /**
     * Returns a copy with different text and the same encoding.
     *
     * @param newText the new content
     * @return the changed file
     */
    TextFile withText(String newText) {
      return new TextFile(path, newText, charset, bom);
    }

    /**
     * Returns the line separator the file uses.
     *
     * @return {@code "\r\n"} if the file contains one, otherwise {@code "\n"}
     */
    String lineSeparator() {
      return text.contains("\r\n") ? "\r\n" : "\n";
    }
  }

  /** A planned change to the project; produced by rules, applied by the engine. */
  sealed interface Change permits Edit, NewFile {
    /**
     * Returns the file the change applies to.
     *
     * @return project relative path
     */
    String file();
  }

  /**
   * Replaces the characters {@code [start, end)} of a file. Everything outside the range stays
   * byte-identical, which is how the script preserves formatting and comments.
   *
   * @param file project relative path
   * @param start offset of the first replaced character
   * @param end offset after the last replaced character; equal to {@code start} for an insertion
   * @param replacement the new text for the range
   */
  record Edit(String file, int start, int end, String replacement) implements Change {
    /**
     * Validates the range.
     *
     * @param file project relative path
     * @param start offset of the first replaced character
     * @param end offset after the last replaced character
     * @param replacement the new text for the range
     */
    Edit {
      if (start < 0 || end < start) {
        throw new IllegalArgumentException("Invalid edit range " + start + ".." + end);
      }
    }

    /**
     * Tells whether two edits cannot be applied in the same pass.
     *
     * @param other another edit
     * @return true if both touch the same file and their ranges intersect or start at the same
     *     offset (the order of two insertions at one offset would be ambiguous)
     */
    boolean conflictsWith(Edit other) {
      if (!file.equals(other.file)) {
        return false;
      }
      return start == other.start || (start < other.end && other.start < end);
    }
  }

  /**
   * Creates a file that does not exist yet.
   *
   * @param file project relative path
   * @param content the complete content, encoded as UTF-8
   */
  record NewFile(String file, String content) implements Change {}

  /** Pure helpers for applying edits to text. */
  static final class Edits {
    private Edits() {}

    /**
     * Applies non-conflicting edits to a text.
     *
     * @param text the original text
     * @param edits edits for this text, in any order, none conflicting with another
     * @return the edited text
     */
    static String apply(String text, List<Edit> edits) {
      List<Edit> ordered = new ArrayList<>(edits);
      ordered.sort(Comparator.comparingInt(Edit::start).reversed());
      StringBuilder result = new StringBuilder(text);
      int previousStart = Integer.MAX_VALUE;
      for (Edit edit : ordered) {
        if (edit.end() > previousStart || edit.end() > text.length()) {
          throw new IllegalStateException("Overlapping or out-of-range edits in " + edit.file());
        }
        result.replace(edit.start(), edit.end(), edit.replacement());
        previousStart = edit.start();
      }
      return result.toString();
    }
  }

  /** A node of the XML syntax tree; covers the characters {@code [start, end)} of the text. */
  abstract static sealed class Node permits Element, Text, Comment, Markup {
    private final int start;
    private final int end;

    /**
     * Creates a node.
     *
     * @param start offset of the first character
     * @param end offset after the last character
     */
    Node(int start, int end) {
      this.start = start;
      this.end = end;
    }

    /**
     * Returns where the node starts.
     *
     * @return offset of the first character
     */
    int start() {
      return start;
    }

    /**
     * Returns where the node ends.
     *
     * @return offset after the last character
     */
    int end() {
      return end;
    }
  }

  /** Character data, either plain text or a CDATA section. */
  static final class Text extends Node {
    private final String value;

    /**
     * Creates character data.
     *
     * @param start offset of the first character
     * @param end offset after the last character
     * @param value decoded text
     */
    Text(int start, int end, String value) {
      super(start, end);
      this.value = value;
    }

    /**
     * Returns the text with entity references resolved.
     *
     * @return decoded character data
     */
    String value() {
      return value;
    }
  }

  /** An XML comment; never interpreted, always preserved. */
  static final class Comment extends Node {
    /**
     * Creates a comment node.
     *
     * @param start offset of the first character
     * @param end offset after the last character
     */
    Comment(int start, int end) {
      super(start, end);
    }
  }

  /** XML declaration, processing instruction or DOCTYPE; never interpreted, always preserved. */
  static final class Markup extends Node {
    /**
     * Creates a markup node.
     *
     * @param start offset of the first character
     * @param end offset after the last character
     */
    Markup(int start, int end) {
      super(start, end);
    }
  }

  /**
   * An attribute of an element.
   *
   * @param name attribute name as written, including a namespace prefix if present
   * @param value decoded value
   * @param start offset of the whitespace that precedes the attribute name
   * @param valueStart offset of the first character inside the quotes
   * @param valueEnd offset of the closing quote
   * @param end offset after the closing quote
   */
  record Attribute(String name, String value, int start, int valueStart, int valueEnd, int end) {}

  /** An XML element with its attributes and children. */
  static final class Element extends Node {
    private final String name;
    private final List<Attribute> attributes;
    private final List<Node> children;
    private final int openEnd;
    private final int closeStart;
    private Element parent;

    /**
     * Creates an element and becomes the parent of its child elements.
     *
     * @param start offset of the opening angle bracket
     * @param end offset after the element
     * @param name tag name
     * @param attributes attributes in document order
     * @param children child nodes in document order
     * @param openEnd offset after the start tag
     * @param closeStart offset of the end tag
     */
    Element(
        int start,
        int end,
        String name,
        List<Attribute> attributes,
        List<Node> children,
        int openEnd,
        int closeStart) {
      super(start, end);
      this.name = name;
      this.attributes = List.copyOf(attributes);
      this.children = List.copyOf(children);
      this.openEnd = openEnd;
      this.closeStart = closeStart;
      for (Node child : children) {
        if (child instanceof Element element) {
          element.parent = this;
        }
      }
    }

    /**
     * Returns the element name.
     *
     * @return the tag name as written
     */
    String name() {
      return name;
    }

    /**
     * Returns the enclosing element.
     *
     * @return the parent, empty for the root element
     */
    Optional<Element> parent() {
      return Optional.ofNullable(parent);
    }

    /**
     * Returns the attributes.
     *
     * @return attributes in document order
     */
    List<Attribute> attributes() {
      return attributes;
    }

    /**
     * Looks up an attribute.
     *
     * @param attributeName name as written
     * @return the attribute if present
     */
    Optional<Attribute> attribute(String attributeName) {
      return attributes.stream().filter(a -> a.name().equals(attributeName)).findFirst();
    }

    /**
     * Returns all child nodes.
     *
     * @return children in document order, including text and comments
     */
    List<Node> children() {
      return children;
    }

    /**
     * Returns the offset after the {@code >} of the start tag.
     *
     * @return start of the element content; equal to {@link #end()} for {@code <a/>}
     */
    int openEnd() {
      return openEnd;
    }

    /**
     * Returns the offset of the {@code </} of the end tag.
     *
     * @return end of the element content; equal to {@link #end()} for {@code <a/>}
     */
    int closeStart() {
      return closeStart;
    }

    /**
     * Tells whether the element is written as {@code <a/>}.
     *
     * @return true for a self-closing element
     */
    boolean selfClosing() {
      return closeStart == end();
    }

    /**
     * Returns the child elements.
     *
     * @return child elements in document order
     */
    List<Element> elements() {
      List<Element> result = new ArrayList<>();
      for (Node child : children) {
        if (child instanceof Element element) {
          result.add(element);
        }
      }
      return result;
    }

    /**
     * Returns the child elements with a given name.
     *
     * @param childName element name
     * @return matching children in document order
     */
    List<Element> elements(String childName) {
      return elements().stream().filter(e -> e.name().equals(childName)).toList();
    }

    /**
     * Returns the first child element with a given name.
     *
     * @param childName element name
     * @return the child if present
     */
    Optional<Element> child(String childName) {
      return elements().stream().filter(e -> e.name().equals(childName)).findFirst();
    }

    /**
     * Follows a path of child element names.
     *
     * @param path element names, outermost first
     * @return the element at the end of the path if every step exists
     */
    Optional<Element> find(String... path) {
      Optional<Element> current = Optional.of(this);
      for (String step : path) {
        current = current.flatMap(e -> e.child(step));
      }
      return current;
    }

    /**
     * Returns the direct character data of the element.
     *
     * @return decoded text and CDATA of the direct children, trimmed
     */
    String text() {
      StringBuilder result = new StringBuilder();
      for (Node child : children) {
        if (child instanceof Text text) {
          result.append(text.value());
        }
      }
      return result.toString().trim();
    }

    /**
     * Returns the trimmed text of a child element.
     *
     * @param childName element name
     * @return the text if the child exists (possibly empty)
     */
    Optional<String> childText(String childName) {
      return child(childName).map(Element::text);
    }

    /**
     * Returns this element and all elements below it.
     *
     * @return elements in document order
     */
    Stream<Element> descendants() {
      return Stream.concat(Stream.of(this), elements().stream().flatMap(Element::descendants));
    }

    /**
     * Tells whether the element has any content besides whitespace.
     *
     * @return true if there is no child element, comment or non-blank text
     */
    boolean isBlank() {
      for (Node child : children) {
        boolean blankText = child instanceof Text text && text.value().isBlank();
        if (!blankText) {
          return false;
        }
      }
      return true;
    }

    /**
     * Returns the names of the elements from the root down to this element.
     *
     * @return for example {@code project/build/plugins/plugin}
     */
    String path() {
      return parent().map(p -> p.path() + "/" + name).orElse(name);
    }
  }

  /** Thrown when a file is not well-formed XML. */
  static final class XmlSyntaxException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param message position and description of the syntax error
     */
    XmlSyntaxException(String message) {
      super(message);
    }
  }

  /**
   * Parsed XML document that remembers the exact source position of everything.
   *
   * <p>Standard XML libraries (DOM, StAX) cannot write a document back without changing quotes,
   * whitespace inside tags, entity usage or the prolog. This tree is therefore never serialised:
   * rules derive {@link Edit}s from node positions, and unchanged regions are never rewritten.
   */
  static final class XmlDocument {
    private final String text;
    private final List<Node> nodes;
    private final Element root;

    private XmlDocument(String text, List<Node> nodes, Element root) {
      this.text = text;
      this.nodes = List.copyOf(nodes);
      this.root = root;
    }

    /**
     * Parses XML text.
     *
     * @param text the complete document
     * @return the syntax tree
     * @throws XmlSyntaxException if the text is not well-formed or has no root element
     */
    static XmlDocument parse(String text) {
      XmlParser parser = new XmlParser(text);
      List<Node> nodes = parser.parseDocument();
      Element root =
          nodes.stream()
              .filter(Element.class::isInstance)
              .map(Element.class::cast)
              .findFirst()
              .orElseThrow(() -> new XmlSyntaxException("document has no root element"));
      return new XmlDocument(text, nodes, root);
    }

    /**
     * Returns the source text.
     *
     * @return the text the document was parsed from
     */
    String text() {
      return text;
    }

    /**
     * Returns the root element.
     *
     * @return the document element
     */
    Element root() {
      return root;
    }

    /**
     * Returns the top-level nodes.
     *
     * @return prolog nodes, the root element and trailing nodes
     */
    List<Node> nodes() {
      return nodes;
    }

    /**
     * Converts an offset into a line number.
     *
     * @param offset character offset
     * @return 1-based line number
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

    /**
     * Returns the line separator of the document.
     *
     * @return {@code "\r\n"} if the document contains one, otherwise {@code "\n"}
     */
    String lineSeparator() {
      return text.contains("\r\n") ? "\r\n" : "\n";
    }

    /**
     * Returns the indentation of the line a node starts on.
     *
     * @param node any node of this document
     * @return the leading spaces and tabs of that line
     */
    String indentOf(Node node) {
      int lineStart = text.lastIndexOf('\n', node.start() - 1) + 1;
      int end = lineStart;
      while (end < text.length() && (text.charAt(end) == ' ' || text.charAt(end) == '\t')) {
        end++;
      }
      return text.substring(lineStart, end);
    }

    /**
     * Detects the indentation step of the document.
     *
     * @return the extra indentation of a root child compared to the root, two spaces if unknown
     */
    String indentUnit() {
      String rootIndent = indentOf(root);
      for (Element child : root.elements()) {
        String childIndent = indentOf(child);
        boolean ownLine =
            text.lastIndexOf('\n', child.start() - 1) + 1 + childIndent.length() == child.start();
        if (ownLine
            && childIndent.length() > rootIndent.length()
            && childIndent.startsWith(rootIndent)) {
          return childIndent.substring(rootIndent.length());
        }
      }
      return "  ";
    }
  }

  /** Recursive descent parser producing the lossless tree; reports errors with line numbers. */
  static final class XmlParser {
    private final String text;
    private int pos;

    /**
     * Creates a parser.
     *
     * @param text the complete document
     */
    XmlParser(String text) {
      this.text = text;
    }

    /**
     * Parses the whole text.
     *
     * @return the top-level nodes
     * @throws XmlSyntaxException if the text is not well-formed
     */
    List<Node> parseDocument() {
      List<Node> nodes = new ArrayList<>();
      while (pos < text.length()) {
        nodes.add(parseNode());
      }
      return nodes;
    }

    private Node parseNode() {
      if (text.startsWith("<!--", pos)) {
        return new Comment(pos, skipPast("-->", "comment"));
      }
      if (text.startsWith("<![CDATA[", pos)) {
        int start = pos;
        int end = skipPast("]]>", "CDATA section");
        return new Text(start, end, text.substring(start + 9, end - 3));
      }
      if (text.startsWith("<?", pos)) {
        return new Markup(pos, skipPast("?>", "processing instruction"));
      }
      if (text.startsWith("<!", pos)) {
        return new Markup(pos, skipDoctype());
      }
      if (text.startsWith("<", pos)) {
        return parseElement();
      }
      int start = pos;
      int next = text.indexOf('<', pos);
      pos = next < 0 ? text.length() : next;
      return new Text(start, pos, decodeEntities(text.substring(start, pos)));
    }

    private int skipPast(String terminator, String what) {
      int index = text.indexOf(terminator, pos);
      if (index < 0) {
        throw error("unterminated " + what);
      }
      pos = index + terminator.length();
      return pos;
    }

    private int skipDoctype() {
      int depth = 0;
      while (pos < text.length()) {
        char c = text.charAt(pos++);
        if (c == '[') {
          depth++;
        } else if (c == ']') {
          depth--;
        } else if (c == '>' && depth <= 0) {
          return pos;
        }
      }
      throw error("unterminated DOCTYPE");
    }

    private Element parseElement() {
      int start = pos;
      pos++;
      String name = readName();
      List<Attribute> attributes = new ArrayList<>();
      if (parseAttributes(attributes)) {
        return new Element(start, pos, name, attributes, List.of(), pos, pos);
      }
      int openEnd = pos;
      List<Node> children = parseChildren(name);
      int closeStart = pos;
      parseEndTag(name);
      return new Element(start, pos, name, attributes, children, openEnd, closeStart);
    }

    /** Parses the attributes and the end of the start tag; returns true for {@code <a/>}. */
    private boolean parseAttributes(List<Attribute> attributes) {
      while (true) {
        skipWhitespace();
        if (text.startsWith("/>", pos)) {
          pos += 2;
          return true;
        }
        if (text.startsWith(">", pos)) {
          pos++;
          return false;
        }
        attributes.add(parseAttribute());
      }
    }

    private List<Node> parseChildren(String name) {
      List<Node> children = new ArrayList<>();
      while (!text.startsWith("</", pos)) {
        if (pos >= text.length()) {
          throw error("element <" + name + "> is never closed");
        }
        children.add(parseNode());
      }
      return children;
    }

    private void parseEndTag(String name) {
      pos += 2;
      String closeName = readName();
      if (!closeName.equals(name)) {
        throw error("expected </" + name + "> but found </" + closeName + ">");
      }
      skipWhitespace();
      expect('>');
    }

    private Attribute parseAttribute() {
      int attributeStart = pos;
      while (attributeStart > 0 && Character.isWhitespace(text.charAt(attributeStart - 1))) {
        attributeStart--;
      }
      String name = readName();
      char quote = parseEqualsAndQuote(name);
      int valueStart = pos;
      int valueEnd = text.indexOf(quote, pos);
      if (valueEnd < 0) {
        throw error("unterminated value of attribute " + name);
      }
      pos = valueEnd + 1;
      String value = decodeEntities(text.substring(valueStart, valueEnd));
      return new Attribute(name, value, attributeStart, valueStart, valueEnd, pos);
    }

    private char parseEqualsAndQuote(String attributeName) {
      skipWhitespace();
      expect('=');
      skipWhitespace();
      if (pos >= text.length() || (text.charAt(pos) != '"' && text.charAt(pos) != '\'')) {
        throw error("attribute " + attributeName + " needs a quoted value");
      }
      return text.charAt(pos++);
    }

    private String readName() {
      int start = pos;
      while (pos < text.length() && isNameChar(text.charAt(pos))) {
        pos++;
      }
      if (pos == start) {
        throw error("expected a name");
      }
      return text.substring(start, pos);
    }

    private static boolean isNameChar(char c) {
      return Character.isLetterOrDigit(c) || c == '_' || c == '-' || c == '.' || c == ':';
    }

    private void skipWhitespace() {
      while (pos < text.length() && Character.isWhitespace(text.charAt(pos))) {
        pos++;
      }
    }

    private void expect(char expected) {
      if (pos >= text.length() || text.charAt(pos) != expected) {
        throw error("expected '" + expected + "'");
      }
      pos++;
    }

    private XmlSyntaxException error(String message) {
      int line = 1;
      int lineStart = 0;
      int limit = Math.min(pos, text.length());
      for (int i = 0; i < limit; i++) {
        if (text.charAt(i) == '\n') {
          line++;
          lineStart = i + 1;
        }
      }
      return new XmlSyntaxException(
          "line " + line + ", column " + (limit - lineStart + 1) + ": " + message);
    }

    private static final Pattern ENTITY = Pattern.compile("&(#x[0-9A-Fa-f]+|#[0-9]+|[A-Za-z]+);");

    private static final Map<String, String> NAMED_ENTITIES =
        Map.of("lt", "<", "gt", ">", "amp", "&", "quot", "\"", "apos", "'");

    /**
     * Resolves the predefined and numeric entity references of XML.
     *
     * @param raw text as written in the document
     * @return decoded text; unknown entity references are kept verbatim
     */
    static String decodeEntities(String raw) {
      if (raw.indexOf('&') < 0) {
        return raw;
      }
      Matcher matcher = ENTITY.matcher(raw);
      StringBuilder result = new StringBuilder();
      while (matcher.find()) {
        matcher.appendReplacement(
            result, Matcher.quoteReplacement(decodeEntity(matcher.group(1), matcher.group())));
      }
      matcher.appendTail(result);
      return result.toString();
    }

    private static String decodeEntity(String name, String verbatim) {
      if (name.startsWith("#x")) {
        return new String(Character.toChars(Integer.parseInt(name.substring(2), 16)));
      }
      if (name.startsWith("#")) {
        return new String(Character.toChars(Integer.parseInt(name.substring(1))));
      }
      return NAMED_ENTITIES.getOrDefault(name, verbatim);
    }
  }

  /**
   * A small XML fragment to insert into a document; rendered with the document's own indentation
   * and line separator so that inserted text looks like the surrounding text.
   *
   * @param name element name, or empty for a comment
   * @param text text content of a leaf element, or the comment text
   * @param children child fragments; a fragment with children ignores {@code text}
   */
  record Snippet(String name, String text, List<Snippet> children) {

    /**
     * Creates an element that only contains text.
     *
     * @param name element name
     * @param text unescaped text content
     * @return the fragment
     */
    static Snippet leaf(String name, String text) {
      return new Snippet(name, text, List.of());
    }

    /**
     * Creates an element that contains other elements.
     *
     * @param name element name
     * @param children child fragments, in order
     * @return the fragment
     */
    static Snippet node(String name, Snippet... children) {
      return new Snippet(name, "", List.of(children));
    }

    /**
     * Creates an element that contains other elements.
     *
     * @param name element name
     * @param children child fragments, in order
     * @return the fragment
     */
    static Snippet node(String name, List<Snippet> children) {
      return new Snippet(name, "", List.copyOf(children));
    }

    /**
     * Creates a comment.
     *
     * @param text comment text without the delimiters
     * @return the fragment
     */
    static Snippet comment(String text) {
      return new Snippet("", text, List.of());
    }

    /**
     * Renders the fragment.
     *
     * @param indent indentation of the line the fragment starts on (not emitted for line one)
     * @param unit one indentation step
     * @param eol line separator
     * @return XML text without leading indentation and without trailing line separator
     */
    String render(String indent, String unit, String eol) {
      if (name.isEmpty()) {
        return "<!-- " + text + " -->";
      }
      if (children.isEmpty()) {
        return text.isEmpty()
            ? "<" + name + "/>"
            : "<" + name + ">" + escape(text) + "</" + name + ">";
      }
      StringBuilder result = new StringBuilder("<" + name + ">");
      for (Snippet child : children) {
        result
            .append(eol)
            .append(indent)
            .append(unit)
            .append(child.render(indent + unit, unit, eol));
      }
      return result.append(eol).append(indent).append("</").append(name).append(">").toString();
    }

    /**
     * Escapes text for use as element content or attribute value.
     *
     * @param raw unescaped text
     * @return text with {@code &}, {@code <}, {@code >} and {@code "} escaped
     */
    static String escape(String raw) {
      return raw.replace("&", "&amp;")
          .replace("<", "&lt;")
          .replace(">", "&gt;")
          .replace("\"", "&quot;");
    }
  }

  /**
   * An XML file of the project plus factory methods for format preserving edits.
   *
   * <p>All methods are pure: they return {@link Edit}s and never modify anything.
   */
  static class XmlFile {
    private final String path;
    private final XmlDocument document;

    /**
     * Creates the file view.
     *
     * @param path project relative path
     * @param document the parsed content
     */
    XmlFile(String path, XmlDocument document) {
      this.path = path;
      this.document = document;
    }

    /**
     * Returns the file path.
     *
     * @return project relative path with {@code /} separators
     */
    String path() {
      return path;
    }

    /**
     * Returns the parsed document.
     *
     * @return the syntax tree
     */
    XmlDocument document() {
      return document;
    }

    /**
     * Returns the root element.
     *
     * @return the document element
     */
    Element root() {
      return document.root();
    }

    /**
     * Returns the line a node starts on.
     *
     * @param node a node of this file
     * @return 1-based line number
     */
    int line(Node node) {
      return document.lineOf(node.start());
    }

    /**
     * Replaces the content of an element with text.
     *
     * @param element the element to change
     * @param value unescaped new text
     * @return the edit
     */
    Edit setText(Element element, String value) {
      String escaped = Snippet.escape(value);
      if (element.selfClosing()) {
        String open = document.text().substring(element.start(), element.end() - 2).stripTrailing();
        return new Edit(
            path,
            element.start(),
            element.end(),
            open + ">" + escaped + "</" + element.name() + ">");
      }
      return new Edit(path, element.openEnd(), element.closeStart(), escaped);
    }

    /**
     * Renames an element, keeping attributes and content.
     *
     * @param element the element to rename
     * @param newName the new tag name
     * @return one edit for the start tag and, unless self-closing, one for the end tag
     */
    List<Edit> rename(Element element, String newName) {
      List<Edit> edits = new ArrayList<>();
      int nameStart = element.start() + 1;
      edits.add(new Edit(path, nameStart, nameStart + element.name().length(), newName));
      if (!element.selfClosing()) {
        int closeName = element.closeStart() + 2;
        edits.add(new Edit(path, closeName, closeName + element.name().length(), newName));
      }
      return edits;
    }

    /**
     * Removes an element.
     *
     * <p>If the element is alone on its lines, the whole lines are removed, and a blank line that
     * would be left dangling (after the parent's start tag, or doubling another blank line) is
     * removed with it. Otherwise only the element itself is removed.
     *
     * @param element the element to remove
     * @return the edit
     */
    Edit remove(Element element) {
      String text = document.text();
      int start = element.start();
      while (start > 0 && isBlank(text.charAt(start - 1))) {
        start--;
      }
      int end = element.end();
      while (end < text.length() && isBlank(text.charAt(end))) {
        end++;
      }
      boolean startsLine = start == 0 || text.charAt(start - 1) == '\n';
      boolean endsLine =
          end == text.length() || text.charAt(end) == '\n' || text.startsWith("\r\n", end);
      if (!startsLine || !endsLine) {
        return new Edit(path, element.start(), element.end(), "");
      }
      end = afterLineBreak(text, end);
      boolean firstChild = element.parent().map(p -> p.elements().get(0) == element).orElse(false);
      boolean blankBefore = firstChild || blankLineEndsAt(text, start);
      if (blankBefore && blankLineStartsAt(text, end)) {
        end = afterLineBreak(text, lineEnd(text, end));
      }
      return new Edit(path, start, end, "");
    }

    private static boolean isBlank(char c) {
      return c == ' ' || c == '\t';
    }

    private static int lineEnd(String text, int from) {
      int index = from;
      while (index < text.length() && text.charAt(index) != '\n' && text.charAt(index) != '\r') {
        index++;
      }
      return index;
    }

    private static int afterLineBreak(String text, int index) {
      if (text.startsWith("\r\n", index)) {
        return index + 2;
      }
      return index < text.length() && text.charAt(index) == '\n' ? index + 1 : index;
    }

    private static boolean blankLineStartsAt(String text, int lineStart) {
      if (lineStart >= text.length()) {
        return false;
      }
      int end = lineEnd(text, lineStart);
      return end < text.length() && text.substring(lineStart, end).isBlank();
    }

    private static boolean blankLineEndsAt(String text, int lineStart) {
      if (lineStart < 2) {
        return false;
      }
      int previousEnd = lineStart - 1;
      if (previousEnd > 0 && text.charAt(previousEnd - 1) == '\r') {
        previousEnd--;
      }
      int previousStart = text.lastIndexOf('\n', previousEnd - 1) + 1;
      return text.substring(previousStart, previousEnd).isBlank();
    }

    /**
     * Removes an attribute including the whitespace in front of it.
     *
     * @param attribute the attribute to remove
     * @return the edit
     */
    Edit removeAttribute(Attribute attribute) {
      return new Edit(path, attribute.start(), attribute.end(), "");
    }

    /**
     * Sets an attribute, adding it after the existing attributes if it is missing.
     *
     * @param element the element to change
     * @param name attribute name
     * @param value unescaped attribute value
     * @return the edit
     */
    Edit setAttribute(Element element, String name, String value) {
      Optional<Attribute> existing = element.attribute(name);
      if (existing.isPresent()) {
        return new Edit(
            path, existing.get().valueStart(), existing.get().valueEnd(), Snippet.escape(value));
      }
      List<Attribute> attributes = element.attributes();
      int at =
          attributes.isEmpty()
              ? element.start() + 1 + element.name().length()
              : attributes.get(attributes.size() - 1).end();
      return new Edit(path, at, at, " " + name + "=\"" + Snippet.escape(value) + "\"");
    }

    /**
     * Adds a fragment as the last child of an element.
     *
     * @param parent the element that receives the child
     * @param snippet the fragment to add
     * @return the edit
     */
    Edit appendChild(Element parent, Snippet snippet) {
      return appendChildren(parent, List.of(snippet));
    }

    /**
     * Adds several fragments as the last children of an element.
     *
     * @param parent the element that receives the children
     * @param snippets the fragments to add, in order; at least one
     * @return the edit
     */
    Edit appendChildren(Element parent, List<Snippet> snippets) {
      String unit = document.indentUnit();
      String childIndent = childIndent(parent);
      String separator = document.lineSeparator() + childIndent;
      String rendered =
          snippets.stream()
              .map(s -> s.render(childIndent, unit, document.lineSeparator()))
              .collect(Collectors.joining(separator));
      return appendRendered(parent, rendered);
    }

    /**
     * Copies existing nodes of this file to the end of an element, keeping their exact source.
     *
     * @param parent the element that receives the copies
     * @param nodes the nodes to copy, in order; at least one
     * @return the edit
     */
    Edit appendSources(Element parent, List<? extends Node> nodes) {
      String separator = document.lineSeparator() + childIndent(parent);
      return appendRendered(
          parent, nodes.stream().map(this::source).collect(Collectors.joining(separator)));
    }

    private String childIndent(Element parent) {
      List<Element> siblings = parent.elements();
      return siblings.isEmpty()
          ? document.indentOf(parent) + document.indentUnit()
          : document.indentOf(siblings.get(0));
    }

    private Edit appendRendered(Element parent, String rendered) {
      String eol = document.lineSeparator();
      String parentIndent = document.indentOf(parent);
      String childIndent = childIndent(parent);
      if (parent.selfClosing()) {
        String open =
            document.text().substring(parent.start(), parent.end() - 2).stripTrailing() + ">";
        String replacement =
            open + eol + childIndent + rendered + eol + parentIndent + "</" + parent.name() + ">";
        return new Edit(path, parent.start(), parent.end(), replacement);
      }
      Optional<Node> last = lastStructuralChild(parent);
      if (last.isPresent()) {
        return new Edit(path, last.get().end(), last.get().end(), eol + childIndent + rendered);
      }
      String content = eol + childIndent + rendered + eol + parentIndent;
      return new Edit(path, parent.openEnd(), parent.closeStart(), content);
    }

    private static Optional<Node> lastStructuralChild(Element parent) {
      Node last = null;
      for (Node child : parent.children()) {
        boolean blankText = child instanceof Text text && text.value().isBlank();
        if (!blankText) {
          last = child;
        }
      }
      return Optional.ofNullable(last);
    }

    /**
     * Adds a fragment directly after an existing element, on a new line with the same indentation.
     *
     * @param sibling the element after which to insert
     * @param snippet the fragment to add
     * @return the edit
     */
    Edit insertAfter(Element sibling, Snippet snippet) {
      String indent = document.indentOf(sibling);
      String rendered = snippet.render(indent, document.indentUnit(), document.lineSeparator());
      return new Edit(
          path, sibling.end(), sibling.end(), document.lineSeparator() + indent + rendered);
    }

    /**
     * Adds a fragment directly before an existing element, on its own line.
     *
     * @param sibling the element before which to insert
     * @param snippet the fragment to add
     * @return the edit
     */
    Edit insertBefore(Element sibling, Snippet snippet) {
      String indent = document.indentOf(sibling);
      String rendered = snippet.render(indent, document.indentUnit(), document.lineSeparator());
      return new Edit(
          path, sibling.start(), sibling.start(), rendered + document.lineSeparator() + indent);
    }

    /**
     * Adds a child after the last existing child with one of the given names, or as the first child
     * if none of them exists. Used to put new elements where readers expect them.
     *
     * @param parent the element that receives the child
     * @param predecessors names of elements the new child should follow, in any order
     * @param snippet the fragment to add
     * @return the edit
     */
    Edit insertChildAfter(Element parent, Set<String> predecessors, Snippet snippet) {
      Element anchor = null;
      for (Element child : parent.elements()) {
        if (predecessors.contains(child.name())) {
          anchor = child;
        }
      }
      if (anchor != null) {
        return insertAfter(anchor, snippet);
      }
      List<Element> siblings = parent.elements();
      return siblings.isEmpty()
          ? appendChild(parent, snippet)
          : insertBefore(siblings.get(0), snippet);
    }

    /**
     * Replaces an element with a fragment.
     *
     * @param element the element to replace
     * @param snippet the replacement
     * @return the edit
     */
    Edit replace(Element element, Snippet snippet) {
      String indent = document.indentOf(element);
      String rendered = snippet.render(indent, document.indentUnit(), document.lineSeparator());
      return new Edit(path, element.start(), element.end(), rendered);
    }

    /**
     * Returns the source text of a node.
     *
     * @param node a node of this file
     * @return the exact characters the node covers
     */
    String source(Node node) {
      return document.text().substring(node.start(), node.end());
    }
  }

  // Section 4: Project model

  /** Pure helpers for project relative paths that always use {@code /} as separator. */
  static final class ProjectPaths {
    private ProjectPaths() {}

    /**
     * Resolves a relative path against a directory and normalises the result.
     *
     * @param directory project relative directory, empty for the project directory itself
     * @param relative path relative to {@code directory}; back slashes are accepted
     * @return the normalised path; it starts with {@code ../} if it leaves the project directory
     */
    static String resolve(String directory, String relative) {
      Deque<String> segments = new ArrayDeque<>();
      int escapes = 0;
      String joined = directory.isEmpty() ? relative : directory + "/" + relative;
      for (String segment : joined.replace('\\', '/').split("/")) {
        if (segment.isEmpty() || segment.equals(".")) {
          continue;
        }
        if (!segment.equals("..")) {
          segments.addLast(segment);
        } else if (segments.isEmpty()) {
          escapes++;
        } else {
          segments.removeLast();
        }
      }
      return "../".repeat(escapes) + String.join("/", segments);
    }

    /**
     * Returns the directory part of a path.
     *
     * @param path project relative file path
     * @return the containing directory, empty for a file in the project directory
     */
    static String directory(String path) {
      int slash = path.lastIndexOf('/');
      return slash < 0 ? "" : path.substring(0, slash);
    }

    /**
     * Returns the last segment of a path.
     *
     * @param path project relative path
     * @return the file or directory name
     */
    static String name(String path) {
      return path.substring(path.lastIndexOf('/') + 1);
    }

    /**
     * Computes the relative path from one directory to a file.
     *
     * @param fromDirectory project relative directory to start from
     * @param toFile project relative file to reach
     * @return a path using {@code ..} segments where needed
     */
    static String relativize(String fromDirectory, String toFile) {
      List<String> from = fromDirectory.isEmpty() ? List.of() : List.of(fromDirectory.split("/"));
      List<String> to = List.of(toFile.split("/"));
      int common = 0;
      while (common < from.size()
          && common < to.size() - 1
          && from.get(common).equals(to.get(common))) {
        common++;
      }
      String up = "../".repeat(from.size() - common);
      return up + String.join("/", to.subList(common, to.size()));
    }

    /**
     * Tells whether a path leaves the project directory.
     *
     * @param path normalised project relative path
     * @return true if the path starts with a {@code ..} segment
     */
    static boolean isOutside(String path) {
      return path.equals("..") || path.startsWith("../");
    }
  }

  /** Where a POM was read from; only {@link #PROJECT} POMs may be edited. */
  enum Origin {
    /** A POM inside the project directory that this run migrates. */
    PROJECT,
    /** A POM on disk outside the project directory, reached through {@code relativePath}. */
    OUTSIDE,
    /** A POM from the local repository. */
    REPOSITORY
  }

  /** The section of a POM a plugin is declared in. */
  enum PluginSection {
    /** {@code build/plugins}: the plugin takes part in the build. */
    BUILD,
    /** {@code build/pluginManagement/plugins}: defaults for the plugin, if it is used. */
    MANAGEMENT,
    /** {@code reporting/plugins}: the plugin produces a site report. */
    REPORTING
  }

  /**
   * A {@code <plugin>} declaration.
   *
   * @param element the {@code <plugin>} element
   * @param groupId the group id, defaulted to {@code org.apache.maven.plugins}
   * @param artifactId the artifact id, empty if missing
   * @param section where the plugin is declared
   * @param inProfile whether the declaration is inside a profile
   */
  record PluginDeclaration(
      Element element,
      String groupId,
      String artifactId,
      PluginSection section,
      boolean inProfile) {

    /**
     * Returns the plugin key.
     *
     * @return {@code groupId:artifactId}
     */
    String key() {
      return groupId + ":" + artifactId;
    }

    /**
     * Returns the version element of the declaration.
     *
     * @return the {@code <version>} child if present
     */
    Optional<Element> version() {
      return element.child("version");
    }
  }

  /** A POM file with convenient, read-only access to the parts of the model the rules need. */
  static final class Pom extends XmlFile {
    private final Origin origin;

    /**
     * Creates a POM view.
     *
     * @param path path used in messages and edits
     * @param document the parsed content
     * @param origin where the POM comes from
     */
    Pom(String path, XmlDocument document, Origin origin) {
      super(path, document);
      this.origin = origin;
    }

    /**
     * Parses a POM.
     *
     * @param path path used in messages and edits
     * @param text POM content
     * @param origin where the POM comes from
     * @return the POM
     * @throws MigrationException if the text is not well-formed XML or not a {@code <project>}
     */
    static Pom parse(String path, String text, Origin origin) {
      try {
        XmlDocument document = XmlDocument.parse(text);
        if (!document.root().name().equals("project")) {
          throw new MigrationException(
              path + ": root element is <" + document.root().name() + ">, expected <project>.");
        }
        return new Pom(path, document, origin);
      } catch (XmlSyntaxException e) {
        throw new MigrationException(path + ": not well-formed XML (" + e.getMessage() + ").", e);
      }
    }

    /**
     * Returns where the POM was read from.
     *
     * @return the origin
     */
    Origin origin() {
      return origin;
    }

    /**
     * Returns the directory of the POM.
     *
     * @return project relative directory, empty for the project directory
     */
    String directory() {
      return ProjectPaths.directory(path());
    }

    /**
     * Returns the {@code <parent>} element.
     *
     * @return the element if the POM has a parent
     */
    Optional<Element> parentElement() {
      return root().child("parent");
    }

    /**
     * Returns the artifact id.
     *
     * @return the text of {@code <artifactId>}, empty if missing
     */
    String artifactId() {
      return root().childText("artifactId").orElse("");
    }

    /**
     * Returns the packaging.
     *
     * @return the text of {@code <packaging>}, {@code jar} if missing
     */
    String packaging() {
      return root().childText("packaging").filter(p -> !p.isEmpty()).orElse("jar");
    }

    /**
     * Returns the model version the POM declares.
     *
     * @return the version from {@code <modelVersion>}, else from the namespace, else 4.0.0
     */
    String modelVersion() {
      Optional<String> declared = root().childText("modelVersion").filter(v -> !v.isEmpty());
      if (declared.isPresent()) {
        return declared.get();
      }
      return root()
          .attribute("xmlns")
          .map(Attribute::value)
          .filter(ns -> ns.startsWith(POM_NAMESPACE_PREFIX))
          .map(ns -> ns.substring(POM_NAMESPACE_PREFIX.length()))
          .orElse(LEGACY_MODEL_VERSION);
    }

    /**
     * Returns the properties declared at the top level of the POM.
     *
     * @return property name to raw (uninterpolated) value; profile properties are not included
     */
    Map<String, String> properties() {
      Map<String, String> result = new LinkedHashMap<>();
      root()
          .child("properties")
          .ifPresent(p -> p.elements().forEach(e -> result.put(e.name(), e.text())));
      return result;
    }

    /**
     * Returns the names of the properties any profile of this POM sets.
     *
     * @return property names
     */
    Set<String> profileProperties() {
      Set<String> result = new HashSet<>();
      for (Element profile : profiles()) {
        profile.child("properties").ifPresent(p -> p.elements().forEach(e -> result.add(e.name())));
      }
      return result;
    }

    /**
     * Returns the profiles.
     *
     * @return the {@code <profile>} elements
     */
    List<Element> profiles() {
      return root().child("profiles").map(p -> p.elements("profile")).orElse(List.of());
    }

    /**
     * Returns every element that can hold dependencies, a build and modules: the project itself and
     * each profile.
     *
     * @return the root element followed by the profile elements
     */
    List<Element> modelBases() {
      List<Element> result = new ArrayList<>();
      result.add(root());
      result.addAll(profiles());
      return result;
    }

    /**
     * Returns all plugin declarations of the POM, including those in profiles.
     *
     * @return plugin declarations in document order
     */
    List<PluginDeclaration> plugins() {
      List<PluginDeclaration> result = new ArrayList<>();
      for (Element base : modelBases()) {
        boolean inProfile = base != root();
        addPlugins(result, base.find("build", "plugins"), PluginSection.BUILD, inProfile);
        addPlugins(
            result,
            base.find("build", "pluginManagement", "plugins"),
            PluginSection.MANAGEMENT,
            inProfile);
        addPlugins(result, base.find("reporting", "plugins"), PluginSection.REPORTING, inProfile);
      }
      return result;
    }

    private static void addPlugins(
        List<PluginDeclaration> target,
        Optional<Element> container,
        PluginSection section,
        boolean inProfile) {
      for (Element plugin : container.map(c -> c.elements("plugin")).orElse(List.of())) {
        String groupId =
            plugin.childText("groupId").filter(g -> !g.isEmpty()).orElse(DEFAULT_PLUGIN_GROUP);
        String artifactId = plugin.childText("artifactId").orElse("");
        target.add(new PluginDeclaration(plugin, groupId, artifactId, section, inProfile));
      }
    }

    /**
     * Returns every {@code <dependencies>} list of the model: project and profile dependencies, and
     * the lists inside {@code <dependencyManagement>}.
     *
     * @return the {@code <dependencies>} elements
     */
    List<Element> dependencyLists() {
      List<Element> result = new ArrayList<>();
      for (Element base : modelBases()) {
        base.child("dependencies").ifPresent(result::add);
        base.find("dependencyManagement", "dependencies").ifPresent(result::add);
      }
      return result;
    }

    /**
     * Returns the entries that list subprojects, under either name and including profiles.
     *
     * @return {@code <module>} and {@code <subproject>} elements
     */
    List<Element> moduleEntries() {
      List<Element> result = new ArrayList<>();
      for (Element base : modelBases()) {
        base.child("modules").ifPresent(m -> result.addAll(m.elements("module")));
        base.child("subprojects").ifPresent(m -> result.addAll(m.elements("subproject")));
      }
      return result;
    }
  }

  /** How the parent of a POM is found. */
  enum ParentKind {
    /** The POM has no {@code <parent>}. */
    NONE,
    /** The parent is one of the POMs this run migrates. */
    IN_PROJECT,
    /** The parent is a file outside the project directory. */
    OUTSIDE,
    /** The parent was found in the local repository. */
    REPOSITORY,
    /** The parent could not be found offline; everything inherited from it is unknown. */
    UNRESOLVED
  }

  /**
   * The resolved parent of a POM.
   *
   * @param kind how the parent was found
   * @param pom the parent POM, empty for {@link ParentKind#NONE} and {@link ParentKind#UNRESOLVED}
   * @param viaRelativePath whether the file at {@code relativePath} (explicit or the default {@code
   *     ../pom.xml}) is this parent, which is what Maven's parent inference relies on
   */
  record ParentLink(ParentKind kind, Optional<Pom> pom, boolean viaRelativePath) {
    /** The link of a POM without parent. */
    static final ParentLink NONE = new ParentLink(ParentKind.NONE, Optional.empty(), false);

    /** The link of a POM whose parent could not be found. */
    static final ParentLink UNRESOLVED =
        new ParentLink(ParentKind.UNRESOLVED, Optional.empty(), false);
  }

  /**
   * Read-only facts about everything that is not an editable file of the project.
   *
   * <p>Rules get these facts only through this interface, so they stay testable without a file
   * system: tests pass an in-memory implementation.
   */
  interface Surroundings {
    /**
     * Reads a file by a path relative to the project directory; the path may leave the project
     * directory. Used for parent POMs referenced through {@code relativePath}.
     *
     * @param path normalised path relative to the project directory
     * @return the file content, empty if it does not exist or cannot be read
     */
    Optional<String> readFile(String path);

    /**
     * Reads a POM from the local repository.
     *
     * @param groupId group id
     * @param artifactId artifact id
     * @param version literal version
     * @return the POM content, empty if the local repository does not contain it
     */
    Optional<String> repositoryPom(String groupId, String artifactId, String version);

    /**
     * Determines the Java version an artifact in the local repository needs at run time.
     *
     * @param groupId group id
     * @param artifactId artifact id
     * @param version literal version
     * @return the feature version (8, 11, 17, ...), empty if the artifact is not available
     */
    OptionalInt requiredJava(String groupId, String artifactId, String version);

    /**
     * Lists the lower-case file extensions found below a directory of the project.
     *
     * @param directory project relative directory
     * @return extensions without the dot; empty if the directory does not exist
     */
    Set<String> fileExtensionsBelow(String directory);

    /**
     * Returns files that are out of scope for editing but may pin a Maven or Java version, such as
     * CI workflows and Dockerfiles.
     *
     * @return project relative path to content
     */
    Map<String, String> contextFiles();

    /**
     * Returns the {@code pom.xml} files that exist in the project directory but are not part of the
     * build (test fixtures, archetype templates, build output).
     *
     * @return project relative paths
     */
    Set<String> unmanagedPoms();

    /**
     * Returns the names of the direct subdirectories of a project directory that contain a {@code
     * pom.xml}; this is what Maven 4 subproject discovery sees.
     *
     * @param directory project relative directory
     * @return directory names
     */
    Set<String> subdirectoriesWithPom(String directory);
  }

  /** Surroundings that know nothing; the base for tests and for projects without context. */
  static class NoSurroundings implements Surroundings {
    @Override
    public Optional<String> readFile(String path) {
      return Optional.empty();
    }

    @Override
    public Optional<String> repositoryPom(String groupId, String artifactId, String version) {
      return Optional.empty();
    }

    @Override
    public OptionalInt requiredJava(String groupId, String artifactId, String version) {
      return OptionalInt.empty();
    }

    @Override
    public Set<String> fileExtensionsBelow(String directory) {
      return Set.of();
    }

    @Override
    public Map<String, String> contextFiles() {
      return Map.of();
    }

    @Override
    public Set<String> unmanagedPoms() {
      return Set.of();
    }

    @Override
    public Set<String> subdirectoriesWithPom(String directory) {
      return Set.of();
    }
  }

  /**
   * Immutable snapshot of a project: the editable files, the parsed POMs and their relations.
   *
   * <p>A changed project is a new instance ({@link #with(List)}); rules can therefore never see
   * half-applied changes, and the original snapshot stays available for the diff.
   */
  static final class Project {
    private static final String ROOT_POM = "pom.xml";
    private static final Pattern EXPRESSION = Pattern.compile("\\$\\{([^${}]+)}");
    private static final int MAX_DEPTH = 32;

    private final Map<String, TextFile> files;
    private final Surroundings surroundings;
    private final Map<String, Pom> poms;
    private final Map<String, ParentLink> parents = new HashMap<>();
    private final Map<String, Optional<Pom>> externalPoms = new HashMap<>();
    private final Map<String, Object> derived = new HashMap<>();

    private Project(
        Map<String, TextFile> files, Surroundings surroundings, Map<String, Pom> reusable) {
      this.files = Collections.unmodifiableMap(new TreeMap<>(files));
      this.surroundings = surroundings;
      Map<String, Pom> parsed = new TreeMap<>();
      for (TextFile file : this.files.values()) {
        if (ProjectPaths.name(file.path()).equals(ROOT_POM)) {
          Pom reused = reusable.get(file.path());
          boolean unchanged = reused != null && reused.document().text().equals(file.text());
          parsed.put(
              file.path(),
              unchanged ? reused : Pom.parse(file.path(), file.text(), Origin.PROJECT));
        }
      }
      this.poms = Collections.unmodifiableMap(parsed);
    }

    /**
     * Creates a project snapshot.
     *
     * @param files the editable files; every file named {@code pom.xml} is parsed as a POM
     * @param surroundings read-only facts about everything else
     * @return the project
     * @throws MigrationException if a POM is not well-formed
     */
    static Project of(Collection<TextFile> files, Surroundings surroundings) {
      Map<String, TextFile> byPath = new TreeMap<>();
      files.forEach(f -> byPath.put(f.path(), f));
      return new Project(byPath, surroundings, Map.of());
    }

    /**
     * Returns a new snapshot with changes applied.
     *
     * @param changes non-conflicting changes
     * @return the changed project; this instance is not modified
     */
    Project with(List<Change> changes) {
      Map<String, TextFile> updated = new TreeMap<>(files);
      Map<String, List<Edit>> editsByFile = new LinkedHashMap<>();
      for (Change change : changes) {
        if (change instanceof Edit edit) {
          editsByFile.computeIfAbsent(edit.file(), f -> new ArrayList<>()).add(edit);
        } else if (change instanceof NewFile created) {
          updated.put(
              created.file(),
              new TextFile(created.file(), created.content(), StandardCharsets.UTF_8, Bom.NONE));
        }
      }
      for (Map.Entry<String, List<Edit>> entry : editsByFile.entrySet()) {
        TextFile file = updated.get(entry.getKey());
        if (file == null) {
          throw new IllegalStateException("Edit for unknown file " + entry.getKey());
        }
        updated.put(file.path(), file.withText(Edits.apply(file.text(), entry.getValue())));
      }
      return new Project(updated, surroundings, poms);
    }

    /**
     * Returns the editable files.
     *
     * @return files by project relative path, sorted by path
     */
    Map<String, TextFile> files() {
      return files;
    }

    /**
     * Returns an editable file.
     *
     * @param path project relative path
     * @return the file if the project has it
     */
    Optional<TextFile> file(String path) {
      return Optional.ofNullable(files.get(path));
    }

    /**
     * Returns the facts about everything outside the editable files.
     *
     * @return the surroundings
     */
    Surroundings surroundings() {
      return surroundings;
    }

    /**
     * Returns the POMs this run migrates.
     *
     * @return POMs sorted by path
     */
    Collection<Pom> poms() {
      return poms.values();
    }

    /**
     * Returns a POM of the project.
     *
     * @param path project relative path
     * @return the POM if it exists
     */
    Optional<Pom> pom(String path) {
      return Optional.ofNullable(poms.get(path));
    }

    /**
     * Returns the POM in the project directory itself.
     *
     * @return {@code pom.xml} if it exists
     */
    Optional<Pom> rootPom() {
      return pom(ROOT_POM);
    }

    /**
     * Parses an editable XML file that is not a POM, such as {@code .mvn/extensions.xml}.
     *
     * @param path project relative path
     * @return the parsed file, empty if the file is missing
     * @throws MigrationException if the file is not well-formed
     */
    Optional<XmlFile> xml(String path) {
      return file(path).map(Project::parseXml);
    }

    private static XmlFile parseXml(TextFile file) {
      try {
        return new XmlFile(file.path(), XmlDocument.parse(file.text()));
      } catch (XmlSyntaxException e) {
        throw new MigrationException(
            file.path() + ": not well-formed XML (" + e.getMessage() + ").", e);
      }
    }

    // ---- modules ------------------------------------------------------------------------------

    /**
     * Resolves a module entry to the POM it refers to.
     *
     * @param pom the POM that lists the module
     * @param entry text of a {@code <module>} or {@code <subproject>} element
     * @return the POM if the entry points to one of the project's POMs
     */
    Optional<Pom> moduleTarget(Pom pom, String entry) {
      String target = ProjectPaths.resolve(pom.directory(), entry);
      Optional<Pom> asFile = pom(target);
      return asFile.isPresent()
          ? asFile
          : pom(target.isEmpty() ? ROOT_POM : target + "/" + ROOT_POM);
    }

    /**
     * Returns the POMs a POM aggregates, including modules listed in profiles.
     *
     * @param pom an aggregator POM
     * @return the POMs of its modules that exist in the project
     */
    List<Pom> modulesOf(Pom pom) {
      return derive("modules:" + pom.path(), () -> resolveModules(pom));
    }

    private List<Pom> resolveModules(Pom pom) {
      List<Pom> result = new ArrayList<>();
      for (Element entry : pom.moduleEntries()) {
        moduleTarget(pom, entry.text()).ifPresent(result::add);
      }
      return result;
    }

    /**
     * Computes a fact about this snapshot once and remembers it.
     *
     * <p>The snapshot is immutable, so every derived fact is too; rules use this to avoid
     * recomputing project-wide facts for every POM.
     *
     * @param key unique name of the fact
     * @param computation computes the fact; must depend on this snapshot only
     * @param <T> type of the fact
     * @return the fact
     */
    @SuppressWarnings("unchecked")
    <T> T derive(String key, java.util.function.Supplier<T> computation) {
      if (!derived.containsKey(key)) {
        derived.put(key, computation.get());
      }
      return (T) derived.get(key);
    }

    /**
     * Returns the top-most aggregator a POM is built by.
     *
     * @param pom any POM of the project
     * @return the reactor root; the POM itself if nothing aggregates it
     */
    Pom reactorRoot(Pom pom) {
      Map<String, Pom> aggregators = derive("aggregators", this::aggregators);
      Pom current = pom;
      Set<String> seen = new HashSet<>();
      while (seen.add(current.path()) && aggregators.containsKey(current.path())) {
        current = aggregators.get(current.path());
      }
      return current;
    }

    private Map<String, Pom> aggregators() {
      Map<String, Pom> result = new HashMap<>();
      for (Pom aggregator : poms.values()) {
        for (Pom module : modulesOf(aggregator)) {
          if (module != aggregator) {
            result.putIfAbsent(module.path(), aggregator);
          }
        }
      }
      return result;
    }

    // ---- parents ------------------------------------------------------------------------------

    /**
     * Resolves the parent of a POM the way Maven 4 does: first the file at {@code relativePath},
     * then a project POM with the declared coordinates, then the local repository.
     *
     * @param pom any POM, including outside and repository POMs
     * @return the resolved parent
     */
    ParentLink parentOf(Pom pom) {
      String key = pom.origin() + ":" + pom.path();
      ParentLink known = parents.get(key);
      if (known != null) {
        return known;
      }
      parents.put(key, ParentLink.UNRESOLVED);
      ParentLink link = resolveParent(pom);
      parents.put(key, link);
      return link;
    }

    private ParentLink resolveParent(Pom pom) {
      Optional<Element> parent = pom.parentElement();
      if (parent.isEmpty()) {
        return ParentLink.NONE;
      }
      Optional<String> groupId = parent.get().childText("groupId").filter(s -> !s.isEmpty());
      Optional<String> artifactId = parent.get().childText("artifactId").filter(s -> !s.isEmpty());
      Optional<String> version = parent.get().childText("version").filter(s -> !s.isEmpty());
      Optional<String> relativePath = parent.get().childText("relativePath");
      boolean lookOnDisk =
          pom.origin() != Origin.REPOSITORY && !relativePath.map(String::isEmpty).orElse(false);
      if (lookOnDisk) {
        Optional<Pom> candidate =
            pomAt(ProjectPaths.resolve(pom.directory(), relativePath.orElse("..")));
        if (candidate.isPresent() && matches(candidate.get(), groupId, artifactId, version)) {
          ParentKind kind =
              candidate.get().origin() == Origin.PROJECT
                  ? ParentKind.IN_PROJECT
                  : ParentKind.OUTSIDE;
          return new ParentLink(kind, candidate, true);
        }
      }
      if (groupId.isEmpty() || artifactId.isEmpty()) {
        return ParentLink.UNRESOLVED;
      }
      for (Pom candidate : poms.values()) {
        if (candidate != pom && matches(candidate, groupId, artifactId, version)) {
          return new ParentLink(ParentKind.IN_PROJECT, Optional.of(candidate), false);
        }
      }
      Optional<Pom> fromRepository =
          version
              .filter(v -> !v.contains("${"))
              .flatMap(v -> repositoryPom(groupId.get(), artifactId.get(), v));
      return fromRepository
          .map(p -> new ParentLink(ParentKind.REPOSITORY, Optional.of(p), false))
          .orElse(ParentLink.UNRESOLVED);
    }

    /**
     * Finds the POM a path refers to, where the path may name a POM file or its directory.
     *
     * @param path normalised path relative to the project directory, may leave the project
     * @return the POM at that location, inside or outside the project
     */
    Optional<Pom> pomAt(String path) {
      List<String> candidates =
          path.endsWith(".xml")
              ? List.of(path, path + "/" + ROOT_POM)
              : List.of(path.isEmpty() ? ROOT_POM : path + "/" + ROOT_POM, path);
      for (String candidate : candidates) {
        Optional<Pom> inProject = pom(candidate);
        if (inProject.isPresent()) {
          return inProject;
        }
        if (ProjectPaths.isOutside(candidate)) {
          Optional<Pom> outside =
              externalPoms.computeIfAbsent("file:" + candidate, k -> readExternal(candidate));
          if (outside.isPresent()) {
            return outside;
          }
        }
      }
      return Optional.empty();
    }

    private Optional<Pom> readExternal(String path) {
      return surroundings
          .readFile(path)
          .flatMap(text -> parseLeniently(path, text, Origin.OUTSIDE));
    }

    private Optional<Pom> repositoryPom(String groupId, String artifactId, String version) {
      String label = groupId + ":" + artifactId + ":" + version;
      return externalPoms.computeIfAbsent(
          "repo:" + label,
          k ->
              surroundings
                  .repositoryPom(groupId, artifactId, version)
                  .flatMap(t -> parseLeniently(label, t, Origin.REPOSITORY)));
    }

    private static Optional<Pom> parseLeniently(String path, String text, Origin origin) {
      try {
        return Optional.of(Pom.parse(path, text, origin));
      } catch (MigrationException e) {
        return Optional.empty();
      }
    }

    private boolean matches(
        Pom candidate,
        Optional<String> groupId,
        Optional<String> artifactId,
        Optional<String> version) {
      boolean groupMatches = groupId.isEmpty() || groupId.equals(groupId(candidate));
      boolean artifactMatches =
          artifactId.isEmpty() || artifactId.get().equals(candidate.artifactId());
      boolean versionMatches =
          version.isEmpty() || version.get().contains("${") || version.equals(version(candidate));
      return groupMatches && artifactMatches && versionMatches;
    }

    /**
     * Returns the parent chain of a POM.
     *
     * @param pom any POM
     * @return the resolvable ancestors, nearest first; may include outside and repository POMs
     */
    List<Pom> ancestors(Pom pom) {
      return derive("ancestors:" + pom.origin() + ":" + pom.path(), () -> resolveAncestors(pom));
    }

    private List<Pom> resolveAncestors(Pom pom) {
      List<Pom> result = new ArrayList<>();
      Optional<Pom> current = parentOf(pom).pom();
      while (current.isPresent() && result.size() < MAX_DEPTH && !result.contains(current.get())) {
        result.add(current.get());
        current = parentOf(current.get()).pom();
      }
      return result;
    }

    /**
     * Tells whether the complete parent chain of a POM could be read.
     *
     * @param pom any POM
     * @return false if the POM or one of its ancestors has a parent that could not be found
     */
    boolean ancestryKnown(Pom pom) {
      List<Pom> chain = new ArrayList<>(List.of(pom));
      chain.addAll(ancestors(pom));
      return chain.stream().noneMatch(p -> parentOf(p).kind() == ParentKind.UNRESOLVED);
    }

    /**
     * Returns the project POMs that directly inherit from a POM.
     *
     * @param pom a potential parent
     * @return its children among the project's POMs
     */
    List<Pom> childrenOf(Pom pom) {
      return poms.values().stream()
          .filter(p -> parentOf(p).pom().filter(parent -> parent == pom).isPresent())
          .toList();
    }

    /**
     * Returns the project POMs that inherit from a POM directly or indirectly.
     *
     * @param pom a potential ancestor
     * @return its descendants among the project's POMs
     */
    List<Pom> descendantsOf(Pom pom) {
      return poms.values().stream().filter(p -> p != pom && ancestors(p).contains(pom)).toList();
    }

    // ---- coordinates and properties -----------------------------------------------------------

    /**
     * Returns the raw group id of a POM.
     *
     * @param pom any POM
     * @return its own {@code <groupId>}, else the one it inherits; empty if unknown
     */
    Optional<String> groupId(Pom pom) {
      return coordinate(pom, "groupId", 0);
    }

    /**
     * Returns the raw version of a POM.
     *
     * @param pom any POM
     * @return its own {@code <version>}, else the one it inherits, uninterpolated; empty if unknown
     */
    Optional<String> version(Pom pom) {
      return coordinate(pom, "version", 0);
    }

    private Optional<String> coordinate(Pom pom, String name, int depth) {
      Optional<String> own = pom.root().childText(name).filter(s -> !s.isEmpty());
      if (own.isPresent() || depth > MAX_DEPTH) {
        return own;
      }
      Optional<String> declared =
          pom.parentElement().flatMap(p -> p.childText(name)).filter(s -> !s.isEmpty());
      if (declared.isPresent()) {
        return declared;
      }
      return parentOf(pom).pom().flatMap(parent -> coordinate(parent, name, depth + 1));
    }

    /**
     * Returns the user properties the project sets for every build in {@code .mvn/maven.config}.
     *
     * @return property name to value for each {@code -Dname=value} line
     */
    Map<String, String> userProperties() {
      return derive("userProperties", this::readUserProperties);
    }

    private Map<String, String> readUserProperties() {
      Map<String, String> result = new LinkedHashMap<>();
      List<String> lines =
          file(".mvn/maven.config").map(f -> f.text().lines().toList()).orElse(List.of());
      for (String line : lines) {
        String trimmed = line.trim();
        int equals = trimmed.indexOf('=');
        if (trimmed.startsWith("-D") && equals > 2) {
          result.put(trimmed.substring(2, equals), trimmed.substring(equals + 1));
        }
      }
      return result;
    }

    /**
     * Looks up the raw value of a property as seen by a POM.
     *
     * @param pom the POM in whose context the property is evaluated
     * @param name property name without <code>${}</code>
     * @return the uninterpolated value; empty if the property is unknown, or if a profile in the
     *     POM's hierarchy also sets it (its value then depends on the active profiles)
     */
    Optional<String> property(Pom pom, String name) {
      String userValue = userProperties().get(name);
      if (userValue != null) {
        return Optional.of(userValue);
      }
      List<Pom> chain = new ArrayList<>(List.of(pom));
      chain.addAll(ancestors(pom));
      if (chain.stream().anyMatch(p -> p.profileProperties().contains(name))) {
        return Optional.empty();
      }
      for (Pom candidate : chain) {
        String value = candidate.properties().get(name);
        if (value != null) {
          return Optional.of(value);
        }
      }
      return builtInProperty(pom, name);
    }

    private Optional<String> builtInProperty(Pom pom, String name) {
      return switch (name) {
        case "project.version", "pom.version", "version" -> version(pom);
        case "project.groupId", "pom.groupId", "groupId" -> groupId(pom);
        case "project.artifactId", "pom.artifactId", "artifactId" -> Optional.of(pom.artifactId());
        case "project.parent.version" -> parentOf(pom).pom().flatMap(this::version);
        case "project.parent.groupId" -> parentOf(pom).pom().flatMap(this::groupId);
        default -> Optional.empty();
      };
    }

    /**
     * Finds the project POM that defines a property a POM sees.
     *
     * @param pom the POM that uses the property
     * @param name property name
     * @return the nearest editable POM (the POM itself or an ancestor) that declares the property
     */
    Optional<Pom> propertyOwner(Pom pom, String name) {
      List<Pom> chain = new ArrayList<>(List.of(pom));
      chain.addAll(ancestors(pom));
      for (Pom candidate : chain) {
        if (candidate.properties().containsKey(name)) {
          return candidate.origin() == Origin.PROJECT ? Optional.of(candidate) : Optional.empty();
        }
      }
      return Optional.empty();
    }

    /**
     * Replaces <code>${...}</code> expressions in a value.
     *
     * @param pom the POM in whose context the value is evaluated
     * @param raw value as written in the POM
     * @return the fully interpolated value; empty if any expression cannot be resolved offline
     */
    Optional<String> interpolate(Pom pom, String raw) {
      String current = raw;
      for (int round = 0; round < MAX_DEPTH && current.contains("${"); round++) {
        Matcher matcher = EXPRESSION.matcher(current);
        StringBuilder next = new StringBuilder();
        while (matcher.find()) {
          Optional<String> value = property(pom, matcher.group(1));
          if (value.isEmpty()) {
            return Optional.empty();
          }
          matcher.appendReplacement(next, Matcher.quoteReplacement(value.get()));
        }
        matcher.appendTail(next);
        current = next.toString();
      }
      return current.contains("${") ? Optional.empty() : Optional.of(current);
    }

    /**
     * Returns the interpolated version of a POM.
     *
     * @param pom any POM
     * @return the version with expressions resolved; empty if unknown
     */
    Optional<String> resolvedVersion(Pom pom) {
      return version(pom).flatMap(v -> interpolate(pom, v));
    }

    /**
     * Finds the project POM that produces an artifact.
     *
     * @param groupId raw group id
     * @param artifactId artifact id
     * @return the POM with these coordinates
     */
    Optional<Pom> pomFor(String groupId, String artifactId) {
      return poms.values().stream()
          .filter(p ->
              p.artifactId().equals(artifactId) && groupId(p).filter(groupId::equals).isPresent())
          .findFirst();
    }
  }

  // Section 5: Rule API and engine

  /** Why a rule exists; shown in the change log and used to group the documentation. */
  enum RuleKind {
    /** Without this change the project fails or warns under the target Maven version. */
    REQUIRED,
    /** Replaces a Maven 3 construct with the Maven 4 feature that supersedes it. */
    MODERNIZATION,
    /** Removes something Maven 4 has made unnecessary. */
    CLEANUP,
    /** Only reports; the problem needs a human decision or lies outside the editable files. */
    ADVISORY
  }

  /**
   * The self-description every rule carries.
   *
   * @param id stable identifier used in the change log, in {@code --skip} and in REPORT.md
   * @param kind why the rule exists
   * @param enabledByDefault false for rules that only run with {@code --enable <id>}
   * @param title one line describing what the rule does
   * @param rationale why the change is needed and why it is safe
   * @param sources where the rule comes from; see SOURCES.md for access dates
   */
  record RuleInfo(
      String id,
      RuleKind kind,
      boolean enabledByDefault,
      String title,
      String rationale,
      List<String> sources) {

    /**
     * Describes a rule that runs by default.
     *
     * @param id stable identifier
     * @param kind why the rule exists
     * @param title one line describing what the rule does
     * @param rationale why the change is needed and why it is safe
     * @param sources where the rule comes from
     * @return the description
     */
    static RuleInfo of(
        String id, RuleKind kind, String title, String rationale, String... sources) {
      return new RuleInfo(id, kind, true, title, rationale, List.of(sources));
    }

    /**
     * Returns a copy that only runs when explicitly enabled.
     *
     * @return the opt-in variant of this description
     */
    RuleInfo optIn() {
      return new RuleInfo(id, kind, false, title, rationale, sources);
    }
  }

  /**
   * One occurrence a rule found.
   *
   * @param file project relative path of the affected file
   * @param line 1-based line, 0 if the finding concerns the whole file
   * @param message what was found and, for fixable findings, what the fix does
   * @param fixable whether {@link Rule#apply} can fix it; otherwise it is a manual follow-up
   * @param elements XML elements the fix needs, valid only for the snapshot they were found in
   * @param data additional values the fix needs
   */
  record Finding(
      String file,
      int line,
      String message,
      boolean fixable,
      List<Element> elements,
      Map<String, String> data) {

    /**
     * Creates a finding the rule can fix.
     *
     * @param file the XML file the element belongs to
     * @param element the element the fix starts from
     * @param message what the fix does
     * @return the finding
     */
    static Finding fix(XmlFile file, Element element, String message) {
      return new Finding(
          file.path(), file.line(element), message, true, List.of(element), Map.of());
    }

    /**
     * Creates a finding that needs manual attention.
     *
     * @param file the XML file the element belongs to
     * @param element the element concerned
     * @param message what is wrong and what to do about it
     * @return the finding
     */
    static Finding note(XmlFile file, Element element, String message) {
      return new Finding(
          file.path(), file.line(element), message, false, List.of(element), Map.of());
    }

    /**
     * Creates a fixable finding for a file that is not XML.
     *
     * @param file project relative path
     * @param line 1-based line, 0 for the whole file
     * @param message what the fix does
     * @return the finding
     */
    static Finding fixAt(String file, int line, String message) {
      return new Finding(file, line, message, true, List.of(), Map.of());
    }

    /**
     * Creates a manual follow-up for a file that is not XML or not editable.
     *
     * @param file project relative path
     * @param line 1-based line, 0 for the whole file
     * @param message what is wrong and what to do about it
     * @return the finding
     */
    static Finding noteAt(String file, int line, String message) {
      return new Finding(file, line, message, false, List.of(), Map.of());
    }

    /**
     * Returns a copy with an additional value for the fix.
     *
     * @param key name of the value
     * @param value the value
     * @return the extended finding
     */
    Finding with(String key, String value) {
      Map<String, String> extended = new LinkedHashMap<>(data);
      extended.put(key, value);
      return new Finding(
          file, line, message, fixable, elements, Collections.unmodifiableMap(extended));
    }

    /**
     * Returns the element the finding is about.
     *
     * @return the first element
     * @throws IllegalStateException if the finding has no element
     */
    Element element() {
      if (elements.isEmpty()) {
        throw new IllegalStateException("Finding has no element: " + message);
      }
      return elements.get(0);
    }

    /**
     * Returns a value stored with {@link #with}.
     *
     * @param key name of the value
     * @return the value
     * @throws IllegalStateException if the value is missing
     */
    String value(String key) {
      String value = data.get(key);
      if (value == null) {
        throw new IllegalStateException("Finding has no value '" + key + "': " + message);
      }
      return value;
    }
  }

  /**
   * One migration step.
   *
   * <p>A rule is pure: it looks at an immutable {@link Project} and returns findings and changes.
   * It must be idempotent: after its changes are applied, {@link #detect} must no longer report the
   * fixed occurrences as fixable. The engine enforces this by re-running the rule.
   */
  interface Rule {
    /**
     * Describes the rule.
     *
     * @return id, kind, title, rationale and sources
     */
    RuleInfo info();

    /**
     * Finds everything in the project this rule is about.
     *
     * @param project the current snapshot
     * @return fixable findings and manual follow-ups; empty if the rule does not apply
     */
    List<Finding> detect(Project project);

    /**
     * Computes the changes that fix one finding.
     *
     * @param project the snapshot the finding was detected in
     * @param finding a fixable finding returned by {@link #detect} for this snapshot
     * @return the changes; they must not conflict with each other
     */
    List<Change> apply(Project project, Finding finding);

    /**
     * Tells whether an effective POM difference found by {@code --verify} is an intended
     * consequence of this rule.
     *
     * @param difference a difference between the effective POMs before and after
     * @return true if this rule explains it
     */
    default boolean explains(Difference difference) {
      return false;
    }
  }

  /** Base class for the common case of a rule that inspects each POM on its own. */
  abstract static class PomRule implements Rule {
    @Override
    public final List<Finding> detect(Project project) {
      List<Finding> findings = new ArrayList<>();
      for (Pom pom : project.poms()) {
        detect(project, pom, findings);
      }
      return findings;
    }

    /**
     * Finds the occurrences in one POM.
     *
     * @param project the current snapshot, for questions that span POMs
     * @param pom the POM to inspect
     * @param findings receives the findings
     */
    abstract void detect(Project project, Pom pom, List<Finding> findings);

    @Override
    public final List<Change> apply(Project project, Finding finding) {
      Pom pom =
          project
              .pom(finding.file())
              .orElseThrow(() -> new IllegalStateException("No POM " + finding.file()));
      return fix(project, pom, finding);
    }

    /**
     * Computes the changes for one finding.
     *
     * @param project the snapshot the finding was detected in
     * @param pom the POM named by the finding
     * @param finding the finding to fix
     * @return the changes
     */
    abstract List<Change> fix(Project project, Pom pom, Finding finding);
  }

  /**
   * One line of the change log or of the follow-up list.
   *
   * @param ruleId id of the rule that produced the entry
   * @param kind kind of that rule
   * @param file project relative path
   * @param line 1-based line in the file as it was when the rule ran, 0 if not applicable
   * @param message what changed, or what has to be done manually
   */
  record LogEntry(String ruleId, RuleKind kind, String file, int line, String message) {}

  /**
   * Outcome of running the rules.
   *
   * @param before the project as loaded
   * @param after the migrated project
   * @param changes every applied change, in the order it was applied
   * @param followUps problems that were detected but need manual work
   * @param java the Java requirement of the migrated project
   */
  record MigrationResult(
      Project before,
      Project after,
      List<LogEntry> changes,
      List<LogEntry> followUps,
      JavaRequirement java) {

    /**
     * Returns the files whose content differs between before and after, including new files.
     *
     * @return project relative paths, sorted
     */
    List<String> changedFiles() {
      List<String> result = new ArrayList<>();
      for (TextFile file : after.files().values()) {
        Optional<TextFile> original = before.file(file.path());
        if (original.isEmpty() || !original.get().text().equals(file.text())) {
          result.add(file.path());
        }
      }
      return result;
    }

    /**
     * Returns the ids of the rules that changed something.
     *
     * @return rule ids
     */
    Set<String> appliedRules() {
      return changes.stream()
          .map(LogEntry::ruleId)
          .collect(Collectors.toCollection(LinkedHashSet::new));
    }
  }

  /**
   * The generic engine. It knows nothing about Maven: it runs each rule until the rule finds
   * nothing more to fix, and repeats the whole rule list until a full pass changes nothing. The
   * result is therefore a fixed point, which is what makes a second run of the script a no-op.
   */
  static final class Engine {
    private static final int MAX_PASSES = 8;
    private static final int MAX_ROUNDS = 10_000;

    private Engine() {}

    /**
     * Runs the rules on a project.
     *
     * @param before the project as loaded
     * @param rules the rules, in execution order
     * @return the migrated project with change log and follow-ups
     * @throws IllegalStateException if a rule violates its contract (does not converge)
     */
    static MigrationResult run(Project before, List<Rule> rules) {
      Project current = before;
      List<LogEntry> changes = new ArrayList<>();
      boolean stable = false;
      for (int pass = 0; pass < MAX_PASSES && !stable; pass++) {
        int logged = changes.size();
        for (Rule rule : rules) {
          current = applyRule(rule, current, changes);
        }
        stable = changes.size() == logged;
      }
      if (!stable) {
        throw new IllegalStateException(
            "Rules keep changing the project after " + MAX_PASSES + " passes.");
      }
      return new MigrationResult(
          before, current, changes, followUps(current, rules), JavaRequirement.of(current));
    }

    private static Project applyRule(Rule rule, Project project, List<LogEntry> log) {
      Project current = project;
      for (int round = 0; round < MAX_ROUNDS; round++) {
        List<Finding> fixable = rule.detect(current).stream().filter(Finding::fixable).toList();
        if (fixable.isEmpty()) {
          return current;
        }
        List<Change> accepted = new ArrayList<>();
        for (Finding finding : fixable) {
          List<Change> changes = rule.apply(current, finding);
          if (changes.isEmpty()) {
            throw new IllegalStateException(
                rule.info().id() + ": fixable finding without changes: " + finding.message());
          }
          if (changes.stream().noneMatch(c -> conflicts(c, accepted))) {
            accepted.addAll(changes);
            log.add(entry(rule, finding));
          }
        }
        current = current.with(accepted);
      }
      throw new IllegalStateException(rule.info().id() + ": rule does not converge.");
    }

    private static boolean conflicts(Change change, List<Change> accepted) {
      for (Change other : accepted) {
        boolean bothEdits = change instanceof Edit && other instanceof Edit;
        if (bothEdits
            ? ((Edit) change).conflictsWith((Edit) other)
            : change.file().equals(other.file())) {
          return true;
        }
      }
      return false;
    }

    private static List<LogEntry> followUps(Project project, List<Rule> rules) {
      Set<LogEntry> result = new LinkedHashSet<>();
      for (Rule rule : rules) {
        for (Finding finding : rule.detect(project)) {
          if (!finding.fixable()) {
            result.add(entry(rule, finding));
          }
        }
      }
      return List.copyOf(result);
    }

    private static LogEntry entry(Rule rule, Finding finding) {
      return new LogEntry(
          rule.info().id(), rule.info().kind(), finding.file(), finding.line(), finding.message());
    }
  }

  // Section 6: Shared Maven knowledge

  /** Version comparison following Maven's rules closely enough for plugin and tool versions. */
  static final class Versions {
    private static final Pattern TOKEN = Pattern.compile("[0-9]+|[a-z]+");
    private static final Map<String, Integer> QUALIFIER_RANK =
        Map.ofEntries(
            Map.entry("alpha", 1),
            Map.entry("a", 1),
            Map.entry("beta", 2),
            Map.entry("b", 2),
            Map.entry("milestone", 3),
            Map.entry("m", 3),
            Map.entry("rc", 4),
            Map.entry("cr", 4),
            Map.entry("snapshot", 5),
            Map.entry("", 6),
            Map.entry("ga", 6),
            Map.entry("final", 6),
            Map.entry("release", 6),
            Map.entry("sp", 7));
    private static final int UNKNOWN_QUALIFIER_RANK = 8;

    private Versions() {}

    /**
     * Compares two versions.
     *
     * <p>Numbers compare numerically, qualifiers in Maven's order (alpha, beta, milestone, rc,
     * snapshot, release, sp), a missing segment equals {@code 0} or the release qualifier.
     *
     * @param left a version
     * @param right another version
     * @return negative, zero or positive as {@code left} is older, equal or newer
     */
    static int compare(String left, String right) {
      List<String> a = tokens(left);
      List<String> b = tokens(right);
      for (int i = 0; i < Math.max(a.size(), b.size()); i++) {
        int result = compareTokens(i < a.size() ? a.get(i) : "", i < b.size() ? b.get(i) : "");
        if (result != 0) {
          return result;
        }
      }
      return 0;
    }

    private static List<String> tokens(String version) {
      List<String> result = new ArrayList<>();
      Matcher matcher = TOKEN.matcher(version.toLowerCase(Locale.ROOT));
      while (matcher.find()) {
        result.add(matcher.group());
      }
      return result;
    }

    private static int compareTokens(String left, String right) {
      boolean leftNumber = isNumber(left);
      boolean rightNumber = isNumber(right);
      if (leftNumber && rightNumber) {
        return compareNumbers(left, right);
      }
      if (leftNumber) {
        return right.isEmpty() ? compareNumbers(left, "0") : 1;
      }
      if (rightNumber) {
        return left.isEmpty() ? compareNumbers("0", right) : -1;
      }
      int leftRank = QUALIFIER_RANK.getOrDefault(left, UNKNOWN_QUALIFIER_RANK);
      int rightRank = QUALIFIER_RANK.getOrDefault(right, UNKNOWN_QUALIFIER_RANK);
      if (leftRank != rightRank) {
        return Integer.compare(leftRank, rightRank);
      }
      return leftRank == UNKNOWN_QUALIFIER_RANK ? left.compareTo(right) : 0;
    }

    private static boolean isNumber(String token) {
      return !token.isEmpty() && Character.isDigit(token.charAt(0));
    }

    private static int compareNumbers(String left, String right) {
      String a = left.replaceFirst("^0+(?=.)", "");
      String b = right.replaceFirst("^0+(?=.)", "");
      return a.length() != b.length() ? Integer.compare(a.length(), b.length()) : a.compareTo(b);
    }

    /**
     * Converts a Java version in any common spelling to its feature number.
     *
     * @param version for example {@code 1.8}, {@code 8}, {@code 11.0.2} or {@code 17}
     * @return the feature version (8, 11, 17, ...), empty if the text is not a Java version
     */
    static OptionalInt javaFeature(String version) {
      Matcher matcher = Pattern.compile("^(?:1\\.)?([0-9]+)").matcher(version.trim());
      if (!matcher.find()) {
        return OptionalInt.empty();
      }
      return OptionalInt.of(Integer.parseInt(matcher.group(1)));
    }
  }

  /**
   * Maven version requirement such as {@code 3.6.3}, {@code [3.6,4)} or {@code [1.8,)}, as used by
   * the Enforcer rules.
   *
   * @param intervals the alternatives; a plain version {@code X} is the interval {@code [X,)}
   * @param plain whether the requirement was written as a plain version
   */
  record VersionRequirement(List<Interval> intervals, boolean plain) {

    /**
     * One interval of a requirement.
     *
     * @param lower lower bound, empty if unbounded
     * @param lowerInclusive whether the lower bound itself is allowed
     * @param upper upper bound, empty if unbounded
     * @param upperInclusive whether the upper bound itself is allowed
     */
    record Interval(
        Optional<String> lower,
        boolean lowerInclusive,
        Optional<String> upper,
        boolean upperInclusive) {}

    private static final Pattern INTERVAL =
        Pattern.compile("([\\[(])\\s*([^,\\[\\]()]*?)\\s*(?:,\\s*([^,\\[\\]()]*?)\\s*)?([\\])])");

    /**
     * Parses a requirement.
     *
     * @param spec the text as written in the POM
     * @return the requirement, empty if the text is neither a version nor a list of intervals
     */
    static Optional<VersionRequirement> parse(String spec) {
      String trimmed = spec.trim();
      if (trimmed.isEmpty() || trimmed.contains("${")) {
        return Optional.empty();
      }
      if (!trimmed.startsWith("[") && !trimmed.startsWith("(")) {
        Interval open = new Interval(Optional.of(trimmed), true, Optional.empty(), false);
        return Optional.of(new VersionRequirement(List.of(open), true));
      }
      List<Interval> intervals = new ArrayList<>();
      Matcher matcher = INTERVAL.matcher(trimmed);
      int consumed = 0;
      while (matcher.find()) {
        if (!trimmed.substring(consumed, matcher.start()).replace(",", "").isBlank()) {
          return Optional.empty();
        }
        consumed = matcher.end();
        boolean single = matcher.group(3) == null;
        Optional<String> lower = Optional.of(matcher.group(2)).filter(s -> !s.isEmpty());
        Optional<String> upper =
            single ? lower : Optional.of(matcher.group(3)).filter(s -> !s.isEmpty());
        intervals.add(
            new Interval(lower, matcher.group(1).equals("["), upper, matcher.group(4).equals("]")));
      }
      boolean complete = !intervals.isEmpty() && trimmed.substring(consumed).isBlank();
      return complete ? Optional.of(new VersionRequirement(intervals, false)) : Optional.empty();
    }

    /**
     * Tells whether a version satisfies the requirement.
     *
     * @param version the version to test
     * @param normalize maps a bound to a comparable form (identity, or Java feature version)
     * @return true if one of the intervals contains the version
     */
    boolean allows(String version, Function<String, String> normalize) {
      for (Interval interval : intervals) {
        int low =
            interval.lower().map(b -> Versions.compare(version, normalize.apply(b))).orElse(1);
        int high =
            interval.upper().map(b -> Versions.compare(normalize.apply(b), version)).orElse(1);
        boolean aboveLower = low > 0 || (low == 0 && interval.lowerInclusive());
        boolean belowUpper = high > 0 || (high == 0 && interval.upperInclusive());
        if (aboveLower && belowUpper) {
          return true;
        }
      }
      return false;
    }

    /**
     * Raises the lower bound of the requirement so that nothing below {@code minimum} is allowed.
     *
     * @param minimum the new lower bound
     * @param normalize maps a bound to a comparable form (identity, or Java feature version)
     * @return the new requirement text in the style of the original, empty if the requirement
     *     already excludes everything below {@code minimum}
     */
    Optional<String> raisedTo(String minimum, Function<String, String> normalize) {
      boolean alreadyStrict =
          intervals.stream()
              .allMatch(i ->
                  i.lower().isPresent()
                      && Versions.compare(normalize.apply(i.lower().get()), minimum) >= 0);
      if (alreadyStrict) {
        return Optional.empty();
      }
      if (plain) {
        return Optional.of(minimum);
      }
      Interval last = intervals.get(intervals.size() - 1);
      String release = minimum.replaceFirst("-.*$", "");
      boolean keepUpper =
          intervals.size() == 1
              && last.upper().isPresent()
              && Versions.compare(normalize.apply(last.upper().get()), release) > 0;
      String upper = keepUpper ? last.upper().get() + (last.upperInclusive() ? "]" : ")") : ")";
      return Optional.of("[" + minimum + "," + upper);
    }
  }

  /** When a {@link PluginFix} applies. */
  enum FixTrigger {
    /** Every version below the minimum fails or misbehaves with the target Maven version. */
    BELOW_MINIMUM,
    /** Only {@code 4.0.0-alpha/beta} pre-releases are affected; older stable versions work. */
    PRE_RELEASE_ONLY,
    /** Versions below the minimum fail only when the Error Prone compiler plug-in is used. */
    ERROR_PRONE_ONLY
  }

  /**
   * A plugin (or plugin dependency) version that is necessary for the target Maven version.
   *
   * @param groupId plugin group id
   * @param artifactId plugin artifact id
   * @param minimum lowest stable version that works
   * @param preRelease lowest {@code 4.0.0-*} pre-release that works, empty if none does; projects
   *     on a pre-release stay on that line, others are moved to {@code minimum}
   * @param trigger when the fix applies
   * @param requiredJava Java version the {@code minimum} version needs, read from its descriptor
   * @param reason why older versions do not work
   */
  record PluginFix(
      String groupId,
      String artifactId,
      String minimum,
      Optional<String> preRelease,
      FixTrigger trigger,
      int requiredJava,
      String reason) {

    /**
     * Returns the plugin key.
     *
     * @return {@code groupId:artifactId}
     */
    String key() {
      return groupId + ":" + artifactId;
    }

    /**
     * Decides which version a declaration has to move to.
     *
     * @param current the interpolated version currently used
     * @param usesErrorProne whether the declaration configures the Error Prone compiler plug-in
     * @return the version to use instead, empty if {@code current} is fine
     */
    Optional<String> replacementFor(String current, boolean usesErrorProne) {
      boolean mavenFourPreRelease =
          groupId.equals(DEFAULT_PLUGIN_GROUP) && current.startsWith("4.0.0-");
      if (mavenFourPreRelease) {
        if (preRelease.isEmpty()) {
          return Optional.of(minimum);
        }
        return Versions.compare(current, preRelease.get()) < 0 ? preRelease : Optional.empty();
      }
      boolean applies =
          trigger == FixTrigger.BELOW_MINIMUM
              || (trigger == FixTrigger.ERROR_PRONE_ONLY && usesErrorProne);
      return applies && Versions.compare(current, minimum) < 0
          ? Optional.of(minimum)
          : Optional.empty();
    }
  }

  /**
   * The plugin compatibility table.
   *
   * <p>Source of every entry: {@code PluginUpgradeStrategy.PLUGIN_UPGRADES} in the Maven 4.0.0-rc-7
   * upgrade tool (mvnup), which lists the lowest versions the Maven team found to work. The trigger
   * column narrows mvnup's table where its own reason text or an experiment with Maven 4.0.0-rc-7
   * shows that older stable versions still work (see REPORT.md, "Plugin version choices"). The Java
   * column was read from each artifact's plugin descriptor on Maven Central.
   */
  static final class PluginFixes {
    private static final String GENERIC =
        "older versions use Maven 3 internals that Maven 4 changed";
    private static final String PRE_RELEASE =
        "4.0.0 pre-releases were built against a Maven 4 API that changed before rc-7";

    /** Fixes for plugins. */
    static final List<PluginFix> PLUGINS =
        List.of(
            fix(
                DEFAULT_PLUGIN_GROUP,
                "maven-compiler-plugin",
                "3.11.0",
                "4.0.0-beta-4",
                FixTrigger.ERROR_PRONE_ONLY,
                8,
                "versions before 3.11.0 cannot load the Error Prone plug-in under Maven 4 class"
                    + " loading"),
            fix(
                "org.codehaus.mojo",
                "exec-maven-plugin",
                "3.5.0",
                "",
                FixTrigger.BELOW_MINIMUM,
                8,
                GENERIC),
            fix(
                DEFAULT_PLUGIN_GROUP,
                "maven-enforcer-plugin",
                "3.5.0",
                "",
                FixTrigger.BELOW_MINIMUM,
                8,
                GENERIC),
            fix(
                "org.codehaus.mojo",
                "flatten-maven-plugin",
                "1.2.7",
                "",
                FixTrigger.BELOW_MINIMUM,
                8,
                GENERIC),
            fix(
                DEFAULT_PLUGIN_GROUP,
                "maven-shade-plugin",
                "3.5.0",
                "",
                FixTrigger.BELOW_MINIMUM,
                8,
                GENERIC),
            fix(
                DEFAULT_PLUGIN_GROUP,
                "maven-remote-resources-plugin",
                "3.0.0",
                "",
                FixTrigger.BELOW_MINIMUM,
                8,
                GENERIC),
            fix(
                DEFAULT_PLUGIN_GROUP,
                "maven-surefire-plugin",
                "3.5.2",
                "",
                FixTrigger.BELOW_MINIMUM,
                8,
                GENERIC),
            fix(
                DEFAULT_PLUGIN_GROUP,
                "maven-failsafe-plugin",
                "3.5.2",
                "",
                FixTrigger.BELOW_MINIMUM,
                8,
                GENERIC),
            fix(
                DEFAULT_PLUGIN_GROUP,
                "maven-surefire-report-plugin",
                "3.5.2",
                "",
                FixTrigger.BELOW_MINIMUM,
                8,
                GENERIC),
            fix(
                "net.alchim31.maven",
                "scala-maven-plugin",
                "4.9.5",
                "",
                FixTrigger.BELOW_MINIMUM,
                8,
                "versions before 4.9.5 modify lists that the Maven 4 API returns as immutable"),
            fix(
                DEFAULT_PLUGIN_GROUP,
                "maven-resources-plugin",
                "3.3.1",
                "",
                FixTrigger.PRE_RELEASE_ONLY,
                8,
                PRE_RELEASE),
            fix(
                DEFAULT_PLUGIN_GROUP,
                "maven-jar-plugin",
                "3.4.1",
                "4.0.0-beta-1",
                FixTrigger.PRE_RELEASE_ONLY,
                8,
                PRE_RELEASE),
            fix(
                DEFAULT_PLUGIN_GROUP,
                "maven-install-plugin",
                "3.1.4",
                "4.0.0-beta-2",
                FixTrigger.PRE_RELEASE_ONLY,
                8,
                PRE_RELEASE),
            fix(
                DEFAULT_PLUGIN_GROUP,
                "maven-deploy-plugin",
                "3.1.4",
                "4.0.0-beta-2",
                FixTrigger.PRE_RELEASE_ONLY,
                8,
                PRE_RELEASE),
            fix(
                DEFAULT_PLUGIN_GROUP,
                "maven-clean-plugin",
                "3.5.0",
                "4.0.0-beta-2",
                FixTrigger.PRE_RELEASE_ONLY,
                8,
                PRE_RELEASE),
            fix(
                "org.codehaus.mojo",
                "jaxb2-maven-plugin",
                "3.2.0",
                "",
                FixTrigger.BELOW_MINIMUM,
                11,
                "versions before 3.2.0 depend on jaxb-parent 3.0.0, whose POM is invalid XML that"
                    + " Maven 4 rejects"),
            fix(
                "io.quarkus",
                "quarkus-maven-plugin",
                "3.26.0",
                "",
                FixTrigger.BELOW_MINIMUM,
                17,
                "older versions use resolver (Aether) APIs that changed in Maven 4"),
            fix(
                "io.quarkus.platform",
                "quarkus-maven-plugin",
                "3.26.0",
                "",
                FixTrigger.BELOW_MINIMUM,
                17,
                "older versions use resolver (Aether) APIs that changed in Maven 4"),
            fix(
                "org.codehaus.gmavenplus",
                "gmavenplus-plugin",
                "4.2.0",
                "",
                FixTrigger.BELOW_MINIMUM,
                8,
                "versions before 4.2.0 modify lists that the Maven 4 API returns as immutable"),
            fix(
                DEFAULT_PLUGIN_GROUP,
                "maven-war-plugin",
                "3.4.0",
                "",
                FixTrigger.BELOW_MINIMUM,
                8,
                "older versions reflect on java.util.Properties through XStream, which JDK 17"
                    + " forbids"),
            fix(
                DEFAULT_PLUGIN_GROUP,
                "maven-ear-plugin",
                "3.4.0",
                "",
                FixTrigger.BELOW_MINIMUM,
                8,
                "older versions use plexus-archiver reflection that JDK 17 forbids"),
            fix(
                "org.apache.felix",
                "maven-bundle-plugin",
                "5.1.1",
                "",
                FixTrigger.BELOW_MINIMUM,
                8,
                "older versions bundle bndlib before 5.1.0, which fails on JDK 17 (FELIX-6259)"),
            fix(
                "biz.aQute.bnd",
                "bnd-maven-plugin",
                "5.1.0",
                "",
                FixTrigger.BELOW_MINIMUM,
                8,
                "versions before 5.1.0 fail on JDK 17 (FELIX-6259)"),
            fix(
                DEFAULT_PLUGIN_GROUP,
                "maven-checkstyle-plugin",
                "3.6.0",
                "",
                FixTrigger.BELOW_MINIMUM,
                8,
                GENERIC));

    /** Fixes for artifacts used as plugin dependencies. */
    static final List<PluginFix> PLUGIN_DEPENDENCIES =
        List.of(
            fix(
                "org.codehaus.mojo",
                "extra-enforcer-rules",
                "1.4",
                "",
                FixTrigger.BELOW_MINIMUM,
                8,
                "versions before 1.4 use a DependencyGraphBuilder API that Maven 4 removed"));

    private PluginFixes() {}

    private static PluginFix fix(
        String groupId,
        String artifactId,
        String minimum,
        String preRelease,
        FixTrigger trigger,
        int java,
        String reason) {
      Optional<String> pre = Optional.of(preRelease).filter(s -> !s.isEmpty());
      return new PluginFix(groupId, artifactId, minimum, pre, trigger, java, reason);
    }

    /**
     * Looks up the fix for a plugin.
     *
     * @param key {@code groupId:artifactId}
     * @return the fix if the plugin is in the table
     */
    static Optional<PluginFix> forPlugin(String key) {
      return PLUGINS.stream().filter(f -> f.key().equals(key)).findFirst();
    }

    /**
     * Looks up the fix for a plugin dependency.
     *
     * @param key {@code groupId:artifactId}
     * @return the fix if the artifact is in the table
     */
    static Optional<PluginFix> forDependency(String key) {
      return PLUGIN_DEPENDENCIES.stream().filter(f -> f.key().equals(key)).findFirst();
    }
  }

  /** Helpers for questions about the plugins a POM uses. */
  static final class Plugins {
    private Plugins() {}

    /**
     * Determines the version of a plugin a POM ends up with, as far as it can be known offline.
     *
     * <p>Order: the POM's own {@code build/plugins}, then {@code pluginManagement} and {@code
     * build/plugins} of the POM and its ancestors (nearest first), then Maven's default binding.
     * Profile declarations are ignored because they are not always active.
     *
     * @param project the project
     * @param pom the POM that uses the plugin
     * @param key {@code groupId:artifactId}
     * @return the interpolated version; empty if it is not declared anywhere readable
     */
    static Optional<String> effectiveVersion(Project project, Pom pom, String key) {
      List<Pom> chain = new ArrayList<>(List.of(pom));
      chain.addAll(project.ancestors(pom));
      for (PluginSection section : List.of(PluginSection.BUILD, PluginSection.MANAGEMENT)) {
        for (Pom candidate : section == PluginSection.BUILD ? List.of(pom) : chain) {
          Optional<String> version =
              declaredVersion(candidate, key, section).flatMap(v -> project.interpolate(pom, v));
          if (version.isPresent()) {
            return version;
          }
        }
      }
      for (Pom candidate : chain) {
        Optional<String> version =
            declaredVersion(candidate, key, PluginSection.BUILD)
                .flatMap(v -> project.interpolate(pom, v));
        if (version.isPresent()) {
          return version;
        }
      }
      return defaultVersion(key);
    }

    /**
     * Returns the version a POM declares for a plugin outside of profiles.
     *
     * @param pom the POM to look in
     * @param key {@code groupId:artifactId}
     * @param section the section to look in
     * @return the raw version text
     */
    static Optional<String> declaredVersion(Pom pom, String key, PluginSection section) {
      return pom.plugins().stream()
          .filter(d -> d.key().equals(key) && d.section() == section && !d.inProfile())
          .map(d -> d.version().map(Element::text).orElse(""))
          .filter(v -> !v.isEmpty())
          .findFirst();
    }

    /**
     * Returns the version Maven binds by default.
     *
     * @param key {@code groupId:artifactId}
     * @return the default version for lifecycle plugins, empty for all other plugins
     */
    static Optional<String> defaultVersion(String key) {
      String prefix = DEFAULT_PLUGIN_GROUP + ":";
      return key.startsWith(prefix)
          ? Optional.ofNullable(MAVEN_DEFAULT_PLUGIN_VERSIONS.get(key.substring(prefix.length())))
          : Optional.empty();
    }

    /**
     * Returns the plugins Maven binds to the lifecycle of a packaging without any declaration.
     *
     * @param packaging the packaging of a POM
     * @return plugin keys
     */
    static Set<String> lifecyclePlugins(String packaging) {
      Set<String> names =
          new LinkedHashSet<>(
              List.of("maven-clean-plugin", "maven-install-plugin", "maven-deploy-plugin"));
      if (!packaging.equals("pom") && !packaging.equals("bom")) {
        names.addAll(
            List.of("maven-resources-plugin", "maven-compiler-plugin", "maven-surefire-plugin"));
        names.add(
            switch (packaging) {
              case "war" -> "maven-war-plugin";
              case "ear" -> "maven-ear-plugin";
              case "ejb" -> "maven-ejb-plugin";
              case "rar" -> "maven-rar-plugin";
              default -> "maven-jar-plugin";
            });
      }
      return names.stream()
          .map(n -> DEFAULT_PLUGIN_GROUP + ":" + n)
          .collect(Collectors.toCollection(LinkedHashSet::new));
    }
  }

  /**
   * One reason for the minimum build JDK.
   *
   * @param java the Java version required
   * @param subject what requires it, for example a plugin with its version
   * @param evidence how the requirement was determined
   */
  record JavaContribution(int java, String subject, String evidence) {}

  /**
   * The minimum JDK needed to run the build of the migrated project.
   *
   * @param minimum the highest requirement of Maven itself and of every plugin and extension
   *     version whose requirement could be determined
   * @param contributions the requirements above Java 8, highest first
   * @param unknown plugins and extensions whose requirement could not be determined offline
   */
  record JavaRequirement(int minimum, List<JavaContribution> contributions, List<String> unknown) {

    /**
     * Determines the requirement of a project.
     *
     * <p>Sources, in this order: the verified Java column of {@link PluginFixes} for versions this
     * script selects, then the plugin descriptor ({@code requiredJavaVersion}) or class file
     * version of the artifact in the local repository.
     *
     * @param project the (migrated) project
     * @return the requirement
     */
    static JavaRequirement of(Project project) {
      return project.derive("javaRequirement", () -> compute(project));
    }

    private static JavaRequirement compute(Project project) {
      List<JavaContribution> contributions = new ArrayList<>();
      contributions.add(
          new JavaContribution(
              MAVEN_MIN_JAVA, "Apache Maven " + TARGET_MAVEN_VERSION, "Maven release history"));
      Set<String> unknown = new TreeSet<>();
      for (String gav : usedArtifacts(project)) {
        String[] parts = gav.split(":");
        OptionalInt java = knownJava(project, parts[0], parts[1], parts[2]);
        if (java.isEmpty()) {
          unknown.add(gav);
        } else if (java.getAsInt() > 8) {
          contributions.add(
              new JavaContribution(java.getAsInt(), gav, "plugin descriptor / class file version"));
        }
      }
      contributions.sort(
          Comparator.comparingInt(JavaContribution::java)
              .reversed()
              .thenComparing(JavaContribution::subject));
      int minimum =
          contributions.stream().mapToInt(JavaContribution::java).max().orElse(MAVEN_MIN_JAVA);
      return new JavaRequirement(minimum, List.copyOf(contributions), List.copyOf(unknown));
    }

    private static OptionalInt knownJava(
        Project project, String groupId, String artifactId, String version) {
      Optional<PluginFix> fix =
          PluginFixes.forPlugin(groupId + ":" + artifactId)
              .filter(f -> f.minimum().equals(version));
      if (fix.isPresent()) {
        return OptionalInt.of(fix.get().requiredJava());
      }
      return project.surroundings().requiredJava(groupId, artifactId, version);
    }

    private static Set<String> usedArtifacts(Project project) {
      Set<String> result = new TreeSet<>();
      for (Pom pom : project.poms()) {
        for (PluginDeclaration plugin : pom.plugins()) {
          Optional<String> version =
              plugin
                  .version()
                  .map(Element::text)
                  .filter(v -> !v.isEmpty())
                  .flatMap(v -> project.interpolate(pom, v));
          if (version.isEmpty()) {
            version = Plugins.effectiveVersion(project, pom, plugin.key());
          }
          version.ifPresent(v -> result.add(plugin.key() + ":" + v));
        }
        for (Element base : pom.modelBases()) {
          base.find("build", "extensions")
              .ifPresent(e -> addExtensions(result, e.elements("extension")));
        }
      }
      project
          .xml(".mvn/extensions.xml")
          .ifPresent(x -> addExtensions(result, x.root().elements("extension")));
      return result;
    }

    private static void addExtensions(Set<String> target, List<Element> extensions) {
      for (Element extension : extensions) {
        String version = extension.childText("version").orElse("");
        if (!version.isEmpty() && !version.contains("${")) {
          target.add(
              extension.childText("groupId").orElse("")
                  + ":"
                  + extension.childText("artifactId").orElse("")
                  + ":"
                  + version);
        }
      }
    }

    /**
     * Returns the lowest {@code --release} / {@code -source} level that a JDK can still compile.
     *
     * <p>Source: JEP 182 and the javac release notes: JDK 9 dropped 5, JDK 12 dropped 6, JDK 20
     * dropped 7.
     *
     * @param jdk JDK feature version
     * @return the lowest supported level
     */
    static int lowestCompilerLevel(int jdk) {
      if (jdk >= 20) {
        return 8;
      }
      if (jdk >= 12) {
        return 7;
      }
      return jdk >= 9 ? 6 : 1;
    }
  }

  // Section 7: RULES
  //
  // One class per migration step. Each class is self-contained: its RuleInfo says what it does,
  // why that is safe and where the knowledge comes from; detect() finds occurrences; apply() or
  // fix() turns one occurrence into edits. To add a rule, copy a small one (CombineAttributesRule
  // is a good template) and register it in RuleRegistry.all().

  /** Small helpers shared by several rules; all pure. */
  static final class Poms {
    /** Elements after which a new {@code <build>} element is conventionally placed. */
    static final Set<String> BEFORE_BUILD =
        Set.of(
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
            "pluginRepositories");

    private static final Pattern SINGLE_PROPERTY = Pattern.compile("^\\$\\{([^${}]+)}$");

    private Poms() {}

    /**
     * The place where a value is really defined: the element itself, or the property it refers to.
     *
     * @param pom the POM that contains {@code element}
     * @param element the element to edit to change the value
     * @param value the literal value currently in effect
     */
    record ValueSite(Pom pom, Element element, String value) {}

    /**
     * Follows a value that is a single property reference to the property's definition.
     *
     * @param project the project
     * @param pom the POM that contains the element
     * @param element an element whose text is a literal or <code>${property}</code>
     * @return the element to edit and the literal value; empty if the value cannot be determined or
     *     is defined outside the editable POMs
     */
    static Optional<ValueSite> valueSite(Project project, Pom pom, Element element) {
      String raw = element.text();
      Matcher matcher = SINGLE_PROPERTY.matcher(raw);
      if (matcher.matches()) {
        String name = matcher.group(1);
        Optional<Pom> owner = project.propertyOwner(pom, name);
        Optional<Element> definition = owner.flatMap(o -> o.root().find("properties", name));
        boolean literal =
            definition.map(d -> !d.text().contains("${") && !d.text().isEmpty()).orElse(false);
        boolean profileDependent = pom.profileProperties().contains(name);
        if (literal && !profileDependent) {
          return Optional.of(new ValueSite(owner.get(), definition.get(), definition.get().text()));
        }
      }
      return project
          .interpolate(pom, raw)
          .filter(v -> !v.isEmpty())
          .map(v -> new ValueSite(pom, element, v));
    }

    /**
     * Returns the {@code <configuration>} elements of a plugin: its own and those of its
     * executions.
     *
     * @param plugin a {@code <plugin>} element
     * @return the configuration elements
     */
    static List<Element> configurations(Element plugin) {
      List<Element> result = new ArrayList<>();
      plugin.child("configuration").ifPresent(result::add);
      for (Element execution :
          plugin.child("executions").map(e -> e.elements("execution")).orElse(List.of())) {
        execution.child("configuration").ifPresent(result::add);
      }
      return result;
    }

    /**
     * Returns the declarations of one plugin in a POM.
     *
     * @param pom the POM to search
     * @param key {@code groupId:artifactId}
     * @return all declarations, in every section and profile
     */
    static List<PluginDeclaration> declarations(Pom pom, String key) {
      return pom.plugins().stream().filter(d -> d.key().equals(key)).toList();
    }

    /**
     * Returns every repository definition of a POM.
     *
     * @param pom the POM to search
     * @return {@code repository}, {@code pluginRepository} and distribution repository elements
     */
    static List<Element> repositories(Pom pom) {
      List<Element> result = new ArrayList<>();
      for (Element base : pom.modelBases()) {
        base.child("repositories").ifPresent(r -> result.addAll(r.elements("repository")));
        base.child("pluginRepositories")
            .ifPresent(r -> result.addAll(r.elements("pluginRepository")));
        base.find("distributionManagement", "repository").ifPresent(result::add);
        base.find("distributionManagement", "snapshotRepository").ifPresent(result::add);
      }
      return result;
    }

    /**
     * Adds a fragment below a path of elements, creating the missing elements of the path.
     *
     * @param file the file to edit
     * @param base the element the path starts from
     * @param path names of nested container elements, outermost first
     * @param snippet the fragment to add inside the innermost container
     * @return the edit
     */
    static Edit appendAt(XmlFile file, Element base, List<String> path, Snippet snippet) {
      Element current = base;
      for (int i = 0; i < path.size(); i++) {
        Optional<Element> next = current.child(path.get(i));
        if (next.isEmpty()) {
          Snippet wrapped = snippet;
          for (int j = path.size() - 1; j >= i; j--) {
            wrapped = Snippet.node(path.get(j), wrapped);
          }
          return insertContainer(file, current, path.get(i), wrapped);
        }
        current = next.get();
      }
      return file.appendChild(current, snippet);
    }

    private static Edit insertContainer(
        XmlFile file, Element parent, String name, Snippet wrapped) {
      if (name.equals("build")) {
        return file.insertChildAfter(parent, BEFORE_BUILD, wrapped);
      }
      Optional<Element> plugins = parent.child("plugins");
      if (name.equals("pluginManagement") && plugins.isPresent()) {
        return file.insertBefore(plugins.get(), wrapped);
      }
      return file.appendChild(parent, wrapped);
    }

    /**
     * Removes an element and every enclosing container that would be left empty.
     *
     * @param file the file to edit
     * @param element the element to remove
     * @param containers names of parents that may be removed when they become empty
     * @return the edit
     */
    static Edit removeWithEmptyContainers(XmlFile file, Element element, Set<String> containers) {
      Element target = element;
      while (true) {
        Element current = target;
        Optional<Element> parent = current.parent();
        boolean onlyChild =
            parent.isPresent()
                && containers.contains(parent.get().name())
                && parent.get().children().stream().allMatch(n -> isSameOrBlank(n, current));
        if (!onlyChild) {
          return file.remove(target);
        }
        target = parent.get();
      }
    }

    private static boolean isSameOrBlank(Node node, Element target) {
      return node == target || (node instanceof Text text && text.value().isBlank());
    }

    /**
     * Creates a fixable finding that replaces a range of characters.
     *
     * @param file project relative path
     * @param line 1-based line of the range
     * @param message what the fix does
     * @param start first replaced offset
     * @param end offset after the last replaced character
     * @param replacement the new text
     * @return the finding; turn it into a change with {@link #textEdit}
     */
    static Finding textFinding(
        String file, int line, String message, int start, int end, String replacement) {
      return Finding.fixAt(file, line, message)
          .with("start", Integer.toString(start))
          .with("end", Integer.toString(end))
          .with("replacement", replacement);
    }

    /**
     * Converts a finding created by {@link #textFinding} into its edit.
     *
     * @param finding the finding
     * @return the edit
     */
    static List<Change> textEdit(Finding finding) {
      int start = Integer.parseInt(finding.value("start"));
      int end = Integer.parseInt(finding.value("end"));
      return List.of(new Edit(finding.file(), start, end, finding.value("replacement")));
    }

    /**
     * Counts the lines before an offset.
     *
     * @param text a text
     * @param offset an offset into the text
     * @return the 1-based line number of the offset
     */
    static int lineAt(String text, int offset) {
      return (int) text.substring(0, offset).chars().filter(c -> c == '\n').count() + 1;
    }
  }

  /**
   * Rewrites expressions that Maven 4 no longer interpolates or has deprecated.
   *
   * <p>Verified with Maven 4.0.0-rc-7: <code>${pom.version}</code> stays uninterpolated in the
   * effective POM, whereas Maven 3.9 resolves it with a deprecation warning.
   */
  static final class DeprecatedExpressionsRule extends PomRule {
    private static final Pattern DEPRECATED =
        Pattern.compile("\\$\\{(pom\\.[^${}]+|version|groupId|artifactId)}");

    @Override
    public RuleInfo info() {
      return RuleInfo.of(
          "deprecated-expressions",
          RuleKind.REQUIRED,
          "Replace ${pom.*}, ${version}, ${groupId} and ${artifactId} with ${project.*}",
          "Maven 4 removed the ${pom.*} aliases (the text is left uninterpolated) and deprecates"
              + " the bare forms. ${project.*} has the same value in Maven 3 and 4, so the"
              + " effective POM does not change.",
          "https://maven.apache.org/whatsnewinmaven4.html (Application maintenance)",
          "mvnup CompatibilityFixStrategy.fixDeprecatedPropertyExpressions",
          "Experiment: effective POM of Maven 3.9.16 vs 4.0.0-rc-7");
    }

    @Override
    void detect(Project project, Pom pom, List<Finding> findings) {
      Set<String> shadowed = new HashSet<>(pom.properties().keySet());
      project.ancestors(pom).forEach(a -> shadowed.addAll(a.properties().keySet()));
      pom.root()
          .descendants()
          .forEach(element -> {
            for (Attribute attribute : element.attributes()) {
              scan(pom, element, attribute.valueStart(), attribute.valueEnd(), shadowed, findings);
            }
            for (Node child : element.children()) {
              if (child instanceof Text) {
                scan(pom, element, child.start(), child.end(), shadowed, findings);
              }
            }
          });
    }

    private static void scan(
        Pom pom,
        Element element,
        int start,
        int end,
        Set<String> shadowed,
        List<Finding> findings) {
      Matcher matcher = DEPRECATED.matcher(pom.document().text()).region(start, end);
      while (matcher.find()) {
        String name = matcher.group(1);
        if (shadowed.contains(name)) {
          continue;
        }
        String replacement =
            "${project." + (name.startsWith("pom.") ? name.substring(4) : name) + "}";
        String message =
            "Replaced " + matcher.group() + " with " + replacement + " in <" + element.name() + ">";
        findings.add(
            Poms.textFinding(
                pom.path(),
                pom.document().lineOf(matcher.start()),
                message,
                matcher.start(),
                matcher.end(),
                replacement));
      }
    }

    @Override
    List<Change> fix(Project project, Pom pom, Finding finding) {
      return Poms.textEdit(finding);
    }
  }

  /**
   * Removes {@code combine.children} / {@code combine.self} attributes with values Maven 4 rejects.
   *
   * <p>Verified with Maven 4.0.0-rc-7: "Unsupported value 'override' for combine.children
   * attribute" is a build error.
   */
  static final class CombineAttributesRule extends PomRule {
    private static final Map<String, Set<String>> VALID =
        Map.of(
            "combine.children",
            Set.of("append", "merge"),
            "combine.self",
            Set.of("override", "merge", "remove"));

    @Override
    public RuleInfo info() {
      return RuleInfo.of(
          "combine-attributes",
          RuleKind.REQUIRED,
          "Remove combine.children / combine.self attributes with unsupported values",
          "Maven 4 fails on values other than append/merge (combine.children) and"
              + " override/merge/remove (combine.self). Maven 3 silently ignored such values, i.e."
              + " used the default merge, so removing the attribute keeps the Maven 3 behaviour.",
          "https://issues.apache.org/jira/browse/MNG-8513",
          "mvnup CompatibilityFixStrategy.fixUnsupportedCombineChildrenAttributes",
          "Experiment with Maven 4.0.0-rc-7");
    }

    @Override
    void detect(Project project, Pom pom, List<Finding> findings) {
      pom.root()
          .descendants()
          .forEach(element -> {
            for (Attribute attribute : element.attributes()) {
              Set<String> valid = VALID.get(attribute.name());
              if (valid != null && !valid.contains(attribute.value())) {
                String message =
                    "Removed "
                        + attribute.name()
                        + "=\""
                        + attribute.value()
                        + "\" from <"
                        + element.name()
                        + ">";
                findings.add(
                    Finding.fix(pom, element, message).with("attribute", attribute.name()));
              }
            }
          });
    }

    @Override
    List<Change> fix(Project project, Pom pom, Finding finding) {
      Attribute attribute = finding.element().attribute(finding.value("attribute")).orElseThrow();
      return List.of(pom.removeAttribute(attribute));
    }
  }

  /**
   * Removes duplicate dependency declarations, which are a build error in Maven 4.
   *
   * <p>Maven 3 only warned and used the last declaration at the position of the first one (see
   * {@code DefaultModelNormalizer.mergeDuplicates}); the fix reproduces exactly that.
   */
  static final class DuplicateDependenciesRule extends PomRule {
    @Override
    public RuleInfo info() {
      return RuleInfo.of(
          "duplicate-dependencies",
          RuleKind.REQUIRED,
          "Remove duplicate dependency declarations",
          "'dependencies.dependency.(groupId:artifactId:type:classifier) must be unique' is a"
              + " warning in Maven 3 and an error in Maven 4. Maven 3 kept the last declaration in"
              + " the place of the first; the fix leaves exactly that declaration, so the effective"
              + " POM does not change.",
          "Maven 4.0.0-rc-7 DefaultModelValidator (validate20UniqueDependencies)",
          "https://github.com/apache/maven/blob/maven-3.9.x/maven-model-builder/src/main/java/org/apache/maven/model/normalization/DefaultModelNormalizer.java",
          "Experiment with Maven 4.0.0-rc-7");
    }

    @Override
    void detect(Project project, Pom pom, List<Finding> findings) {
      for (Element list : pom.dependencyLists()) {
        Map<String, List<Element>> byKey = new LinkedHashMap<>();
        list.elements("dependency")
            .forEach(d -> byKey.computeIfAbsent(key(d), k -> new ArrayList<>()).add(d));
        for (Map.Entry<String, List<Element>> group : byKey.entrySet()) {
          if (group.getValue().size() > 1) {
            String message =
                "Removed "
                    + (group.getValue().size() - 1)
                    + " duplicate declaration(s) of dependency "
                    + group.getKey()
                    + "; kept the last one, which is the one Maven 3 used";
            findings.add(Finding.fix(pom, group.getValue().get(0), message));
          }
        }
      }
    }

    private static String key(Element dependency) {
      String type = dependency.childText("type").filter(t -> !t.isEmpty()).orElse("jar");
      String classifier = dependency.childText("classifier").map(c -> ":" + c).orElse("");
      return dependency.childText("groupId").orElse("")
          + ":"
          + dependency.childText("artifactId").orElse("")
          + ":"
          + type
          + classifier;
    }

    @Override
    List<Change> fix(Project project, Pom pom, Finding finding) {
      Element first = finding.element();
      List<Element> group =
          first.parent().orElseThrow().elements("dependency").stream()
              .filter(d -> key(d).equals(key(first)))
              .toList();
      Element last = group.get(group.size() - 1);
      List<Change> changes = new ArrayList<>();
      if (!pom.source(first).equals(pom.source(last))) {
        changes.add(new Edit(pom.path(), first.start(), first.end(), pom.source(last)));
      }
      group.stream().skip(1).forEach(duplicate -> changes.add(pom.remove(duplicate)));
      return changes;
    }
  }

  /**
   * Merges or removes duplicate plugin declarations, which are a build error in Maven 4.
   *
   * <p>Only the cases that cannot change behaviour are fixed automatically: identical declarations,
   * and declarations whose child elements do not overlap. Everything else is reported, because
   * merging overlapping configuration needs a human decision.
   */
  static final class DuplicatePluginsRule extends PomRule {
    private static final Set<String> IDENTITY = Set.of("groupId", "artifactId");

    @Override
    public RuleInfo info() {
      return RuleInfo.of(
          "duplicate-plugins",
          RuleKind.REQUIRED,
          "Merge duplicate plugin declarations",
          "'build.plugins.plugin.(groupId:artifactId) must be unique' is a warning in Maven 3 and"
              + " an error in Maven 4. Maven 3 merged the declarations; the fix does the same"
              + " textually when the declarations are identical or do not overlap, and reports the"
              + " rest.",
          "https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html (Duplicate plugin"
              + " declaration)",
          "Maven 4.0.0-rc-7 DefaultModelValidator (validate20RawPlugins)",
          "Experiment with Maven 4.0.0-rc-7");
    }

    @Override
    void detect(Project project, Pom pom, List<Finding> findings) {
      Map<String, Element> firstByContainerAndKey = new HashMap<>();
      for (PluginDeclaration declaration : pom.plugins()) {
        Element plugin = declaration.element();
        String key = plugin.parent().orElseThrow().start() + "/" + declaration.key();
        Element first = firstByContainerAndKey.putIfAbsent(key, plugin);
        if (first == null) {
          continue;
        }
        if (identical(pom, first, plugin) || mergeable(first, plugin)) {
          String message =
              "Merged duplicate declaration of plugin " + declaration.key() + " into the first one";
          findings.add(
              new Finding(
                  pom.path(), pom.line(plugin), message, true, List.of(first, plugin), Map.of()));
        } else {
          String message =
              "Plugin "
                  + declaration.key()
                  + " is declared twice with overlapping content (first at line "
                  + pom.line(first)
                  + "); Maven 4 fails on this. Merge the two declarations by hand.";
          findings.add(Finding.note(pom, plugin, message));
        }
      }
    }

    private static boolean identical(Pom pom, Element first, Element second) {
      return pom.source(first)
          .replaceAll("\\s+", "")
          .equals(pom.source(second).replaceAll("\\s+", ""));
    }

    private static boolean mergeable(Element first, Element second) {
      Set<String> existing =
          first.elements().stream().map(Element::name).collect(Collectors.toSet());
      return transferable(first, second).stream().noneMatch(e -> existing.contains(e.name()))
          && sameOrMissing(first, second, "version");
    }

    private static boolean sameOrMissing(Element first, Element second, String name) {
      Optional<String> a = first.childText(name);
      Optional<String> b = second.childText(name);
      return a.isEmpty() || b.isEmpty() || a.equals(b);
    }

    private static List<Element> transferable(Element first, Element second) {
      return second.elements().stream()
          .filter(e -> !IDENTITY.contains(e.name()))
          .filter(e -> !(e.name().equals("version") && first.child("version").isPresent()))
          .toList();
    }

    @Override
    List<Change> fix(Project project, Pom pom, Finding finding) {
      Element first = finding.elements().get(0);
      Element second = finding.elements().get(1);
      List<Change> changes = new ArrayList<>();
      List<Element> moved = identical(pom, first, second) ? List.of() : transferable(first, second);
      if (!moved.isEmpty()) {
        changes.add(pom.appendSources(first, moved));
      }
      changes.add(pom.remove(second));
      return changes;
    }
  }

  /**
   * Makes {@code <relativePath>} point at the parent it claims to point at.
   *
   * <p>Maven 4.0.0-rc-7 treats an explicit {@code relativePath} that leads to no POM, or to a POM
   * with other coordinates, as fatal, and warns when the default {@code ../pom.xml} is a different
   * artifact ({@code DefaultModelBuilder.wrongParentRelativePath / mismatchRelativePathAndGA}).
   */
  static final class ParentRelativePathRule extends PomRule {
    @Override
    public RuleInfo info() {
      return RuleInfo.of(
          "parent-relative-path",
          RuleKind.REQUIRED,
          "Correct parent relativePath entries that do not lead to the declared parent",
          "Maven 3 fell back to the reactor or the repository when relativePath was wrong; Maven 4"
              + " fails for an explicit wrong path and warns for a wrong default. Pointing the path"
              + " at the real parent, or writing <relativePath/> for a parent that only exists in a"
              + " repository, resolves the same parent as before.",
          "Maven 4.0.0-rc-7 DefaultModelBuilder (readParentLocally, mismatchRelativePathAndGA)",
          "mvnup CompatibilityFixStrategy.fixIncorrectParentRelativePaths",
          "https://issues.apache.org/jira/browse/MNG-5146");
    }

    @Override
    void detect(Project project, Pom pom, List<Finding> findings) {
      Optional<Element> parent = pom.parentElement();
      if (parent.isEmpty() || parent.get().childText("artifactId").orElse("").isEmpty()) {
        return;
      }
      ParentLink link = project.parentOf(pom);
      Optional<String> declared = parent.get().childText("relativePath");
      if (link.viaRelativePath() || declared.map(String::isEmpty).orElse(false)) {
        return;
      }
      if (link.kind() == ParentKind.IN_PROJECT) {
        String correct = ProjectPaths.relativize(pom.directory(), link.pom().orElseThrow().path());
        String message =
            "Set parent relativePath to "
                + correct
                + " (was: "
                + declared.orElse("default ../pom.xml")
                + ")";
        findings.add(Finding.fix(pom, parent.get(), message).with("path", correct));
      } else if (declared.isPresent()
          || project.pomAt(ProjectPaths.resolve(pom.directory(), "..")).isPresent()) {
        String message =
            "Set <relativePath/> because the parent is not at "
                + declared.orElse("the default ../pom.xml")
                + "; it is resolved from the repository as before";
        findings.add(Finding.fix(pom, parent.get(), message).with("path", ""));
      }
    }

    @Override
    List<Change> fix(Project project, Pom pom, Finding finding) {
      Element parent = finding.element();
      Snippet snippet = Snippet.leaf("relativePath", finding.value("path"));
      Optional<Element> existing = parent.child("relativePath");
      if (existing.isPresent()) {
        return List.of(pom.replace(existing.get(), snippet));
      }
      return List.of(
          pom.insertChildAfter(parent, Set.of("groupId", "artifactId", "version"), snippet));
    }
  }

  /**
   * Fixes expressions in repository URLs.
   *
   * <p>Maven 4 interpolates repository URLs early and validates the result; <code>${basedir}</code>
   * is not among the supported directory expressions, <code>${project.basedir}</code> is.
   */
  static final class RepositoryUrlExpressionsRule extends PomRule {
    private static final Pattern EXPRESSION = Pattern.compile("\\$\\{([^${}]+)}");
    private static final Set<String> SUPPORTED =
        Set.of(
            "project.basedir",
            "project.basedir.uri",
            "project.rootDirectory",
            "project.rootDirectory.uri",
            "basedir");

    @Override
    public RuleInfo info() {
      return RuleInfo.of(
          "repository-url-expressions",
          RuleKind.REQUIRED,
          "Use ${project.basedir} in repository URLs and report expressions Maven 4 cannot resolve",
          "Maven 4 resolves repository URLs before the full model is built. ${project.basedir} has"
              + " the same value as ${basedir}. Other expressions must be defined in the POM"
              + " hierarchy or passed as user properties; those that are not are reported.",
          "https://issues.apache.org/jira/browse/MNG-8465",
          "Maven 4.0.0-rc-5 release notes (#11140)",
          "mvnup CompatibilityFixStrategy.fixUnsupportedRepositoryExpressions");
    }

    @Override
    void detect(Project project, Pom pom, List<Finding> findings) {
      for (Element repository : Poms.repositories(pom)) {
        Optional<Element> url = repository.child("url");
        if (url.isEmpty()) {
          continue;
        }
        String text = url.get().text();
        if (text.contains("${basedir}")) {
          String fixed = text.replace("${basedir}", "${project.basedir}");
          findings.add(
              Finding.fix(pom, url.get(), "Replaced ${basedir} in repository URL: " + fixed)
                  .with("url", fixed));
        }
        Matcher matcher = EXPRESSION.matcher(text);
        while (matcher.find()) {
          String name = matcher.group(1);
          if (!SUPPORTED.contains(name) && project.property(pom, name).isEmpty()) {
            String message =
                "Repository URL uses ${"
                    + name
                    + "}, which is not defined in the POM hierarchy. Maven 4 validates"
                    + " repository URLs early: make sure the property is always passed (-D"
                    + name
                    + "=...) or define it.";
            findings.add(Finding.note(pom, url.get(), message));
          }
        }
      }
    }

    @Override
    List<Change> fix(Project project, Pom pom, Finding finding) {
      return List.of(pom.setText(finding.element(), finding.value("url")));
    }

    @Override
    public boolean explains(Difference difference) {
      return difference.category().endsWith("epository") && difference.after().contains("file:");
    }
  }

  /**
   * Switches repository URLs from HTTP to HTTPS.
   *
   * <p>Since Maven 3.8.1 the built-in mirror {@code maven-default-http-blocker} blocks every
   * external {@code http://} repository, so such a URL cannot have worked without a mirror.
   */
  static final class HttpsRepositoriesRule extends PomRule {
    private static final String CENTRAL = "https://repo.maven.apache.org/maven2";
    private static final Map<String, String> WELL_KNOWN =
        Map.of(
            "http://repo1.maven.org/maven2", CENTRAL,
            "http://repo.maven.apache.org/maven2", CENTRAL,
            "http://central.maven.org/maven2", CENTRAL);
    private static final Pattern LOCAL =
        Pattern.compile("^http://(localhost|127\\.0\\.0\\.1|\\[::1])([:/].*)?$");

    @Override
    public RuleInfo info() {
      return RuleInfo.of(
          "https-repositories",
          RuleKind.REQUIRED,
          "Use https:// for repository URLs",
          "Maven blocks external http:// repositories (maven-default-http-blocker, since 3.8.1,"
              + " unchanged in Maven 4). An http URL therefore only worked through a mirror, which"
              + " is independent of the URL in the POM. Retired Maven Central host names are mapped"
              + " to the canonical URL. localhost is not blocked and is left alone.",
          "https://maven.apache.org/docs/3.8.1/release-notes.html",
          "mvnup RepositoryHttpsUpgradeStrategy");
    }

    @Override
    void detect(Project project, Pom pom, List<Finding> findings) {
      for (Element repository : Poms.repositories(pom)) {
        Optional<Element> url = repository.child("url");
        String text = url.map(Element::text).orElse("");
        if (text.startsWith("http://") && !LOCAL.matcher(text).matches()) {
          String fixed = secure(text);
          findings.add(
              Finding.fix(pom, url.get(), "Changed repository URL " + text + " to " + fixed)
                  .with("url", fixed));
        }
      }
    }

    private static String secure(String url) {
      String withoutSlash = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
      String mapped = WELL_KNOWN.get(withoutSlash);
      if (mapped != null) {
        return url.endsWith("/") ? mapped + "/" : mapped;
      }
      return "https://" + url.substring("http://".length());
    }

    @Override
    List<Change> fix(Project project, Pom pom, Finding finding) {
      return List.of(pom.setText(finding.element(), finding.value("url")));
    }

    @Override
    public boolean explains(Difference difference) {
      return difference.category().endsWith("epository")
          && difference.before().contains("http://")
          && difference.after().contains("https://");
    }
  }

  /**
   * Shared logic of the two Enforcer rules: find the version requirement and where it is defined.
   */
  abstract static class EnforcerRequirementRule implements Rule {
    private static final String ENFORCER = DEFAULT_PLUGIN_GROUP + ":maven-enforcer-plugin";

    /**
     * Returns the name of the Enforcer rule element this rule maintains.
     *
     * @return for example {@code requireMavenVersion}
     */
    abstract String enforcerRule();

    /**
     * Returns the lowest version the requirement must demand.
     *
     * @param project the project
     * @return the minimum
     */
    abstract String minimum(Project project);

    /**
     * Maps a bound of the requirement to a form comparable with {@link #minimum}.
     *
     * @param bound a bound as written in the POM
     * @return the comparable form
     */
    abstract String normalize(String bound);

    @Override
    public final List<Finding> detect(Project project) {
      List<Finding> findings = new ArrayList<>();
      Set<String> seen = new HashSet<>();
      String minimum = minimum(project);
      for (Pom pom : project.poms()) {
        checkInherited(project, pom, minimum, findings);
        for (PluginDeclaration declaration : Poms.declarations(pom, ENFORCER)) {
          for (Element configuration : Poms.configurations(declaration.element())) {
            configuration
                .find("rules", enforcerRule(), "version")
                .ifPresent(v -> check(project, pom, v, minimum, seen, findings));
          }
        }
      }
      return findings;
    }

    private void check(
        Project project,
        Pom pom,
        Element version,
        String minimum,
        Set<String> seen,
        List<Finding> findings) {
      Optional<Poms.ValueSite> site = Poms.valueSite(project, pom, version);
      Optional<VersionRequirement> requirement =
          site.flatMap(s -> VersionRequirement.parse(s.value()));
      if (requirement.isEmpty()) {
        String message =
            enforcerRule()
                + " version '"
                + version.text()
                + "' could not be evaluated; make sure it allows "
                + minimum
                + ".";
        findings.add(Finding.note(pom, version, message));
        return;
      }
      Optional<String> raised = requirement.get().raisedTo(minimum, this::normalize);
      String key = site.get().pom().path() + "@" + site.get().element().start();
      if (raised.isPresent() && seen.add(key)) {
        String message =
            "Changed " + enforcerRule() + " from " + site.get().value() + " to " + raised.get();
        findings.add(
            Finding.fix(site.get().pom(), site.get().element(), message)
                .with("version", raised.get()));
      }
    }

    /** Reports a requirement in a parent outside the project that rejects the minimum. */
    private void checkInherited(Project project, Pom pom, String minimum, List<Finding> findings) {
      ParentKind kind = project.parentOf(pom).kind();
      if (kind != ParentKind.REPOSITORY && kind != ParentKind.OUTSIDE) {
        return;
      }
      for (Pom ancestor : project.ancestors(pom)) {
        for (PluginDeclaration declaration : Poms.declarations(ancestor, ENFORCER)) {
          for (Element configuration : Poms.configurations(declaration.element())) {
            Optional<String> inherited =
                configuration
                    .find("rules", enforcerRule(), "version")
                    .flatMap(v -> project.interpolate(pom, v.text()));
            boolean rejects =
                inherited
                    .flatMap(VersionRequirement::parse)
                    .map(r -> !r.allows(minimum, this::normalize))
                    .orElse(false);
            if (rejects) {
              String message =
                  "The parent POM "
                      + ancestor.path()
                      + " enforces "
                      + enforcerRule()
                      + " "
                      + inherited.get()
                      + ", which rejects "
                      + minimum
                      + ". Update the parent or override the rule in this POM.";
              findings.add(Finding.note(pom, pom.parentElement().orElseThrow(), message));
            }
          }
        }
      }
    }

    @Override
    public final List<Change> apply(Project project, Finding finding) {
      Pom pom = project.pom(finding.file()).orElseThrow();
      return List.of(pom.setText(finding.element(), finding.value("version")));
    }

    @Override
    public boolean explains(Difference difference) {
      return difference.category().equals("plugin") && difference.key().equals(ENFORCER);
    }
  }

  /** Makes an existing {@code requireMavenVersion} rule demand the target Maven version. */
  static final class EnforcerMavenVersionRule extends EnforcerRequirementRule {
    @Override
    public RuleInfo info() {
      return RuleInfo.of(
          "enforcer-maven-version",
          RuleKind.REQUIRED,
          "Raise an existing Enforcer requireMavenVersion to Maven " + TARGET_MAVEN_VERSION,
          "Ranges such as [3.6,4) reject Maven 4 and stop the build. After the migration the POMs"
              + " use model 4.1.0, which Maven 3 cannot read, so the requirement is set to the"
              + " target version instead of merely being widened. An upper bound above the target"
              + " version is kept.",
          "https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html (Install and use Maven"
              + " 4)",
          "mvnup EnforcerVersionRangeStrategy",
          "https://maven.apache.org/enforcer/enforcer-rules/requireMavenVersion.html");
    }

    @Override
    String enforcerRule() {
      return "requireMavenVersion";
    }

    @Override
    String minimum(Project project) {
      return TARGET_MAVEN_VERSION;
    }

    @Override
    String normalize(String bound) {
      return bound;
    }
  }

  /** Writes the minimum build JDK into an existing {@code requireJavaVersion} rule. */
  static final class EnforcerJavaVersionRule extends EnforcerRequirementRule {
    @Override
    public RuleInfo info() {
      return RuleInfo.of(
          "enforcer-java-version",
          RuleKind.REQUIRED,
          "Raise an existing Enforcer requireJavaVersion to the minimum build JDK",
          "requireJavaVersion checks the JDK that runs Maven. Maven 4 needs Java 17, and the"
              + " plugins the project uses may need more; a lower bound below that minimum would"
              + " promise something that cannot work. The compilation target (maven.compiler.*) is"
              + " not touched by this rule.",
          "https://maven.apache.org/whatsnewinmaven4.html (Required Java version)",
          "https://maven.apache.org/enforcer/enforcer-rules/requireJavaVersion.html");
    }

    @Override
    String enforcerRule() {
      return "requireJavaVersion";
    }

    @Override
    String minimum(Project project) {
      return Integer.toString(JavaRequirement.of(project).minimum());
    }

    @Override
    String normalize(String bound) {
      OptionalInt feature = Versions.javaFeature(bound);
      return feature.isPresent() ? Integer.toString(feature.getAsInt()) : bound;
    }
  }

  /**
   * Upgrades plugins only where the current version does not work with the target Maven version.
   *
   * <p>See {@link PluginFixes} for the table and its sources. Three situations are handled: a
   * version written in a project POM (literal or through a property), a version inherited from a
   * parent outside the project (overridden in the top-most project POM), and one plugin that was
   * replaced by a successor under different coordinates.
   */
  static final class PluginUpgradeRule implements Rule {
    private static final String SHADE = DEFAULT_PLUGIN_GROUP + ":maven-shade-plugin";
    private static final String SHADE_TRANSFORMERS = "org.apache.maven.plugins.shade.resource.";
    private static final String OLD_SCALA = "org.scala-tools:maven-scala-plugin";
    private static final PluginFix NEW_SCALA =
        PluginFixes.forPlugin("net.alchim31.maven:scala-maven-plugin").orElseThrow();
    private static final String ACTION = "action";

    @Override
    public RuleInfo info() {
      return RuleInfo.of(
          "plugin-upgrades",
          RuleKind.REQUIRED,
          "Upgrade plugins whose current version fails with Maven "
              + TARGET_MAVEN_VERSION
              + " (or JDK 17)",
          "Each plugin is moved to the lowest version known to work, never simply to the latest."
              + " Plugins that work are not touched. Versions defined by a property are changed at"
              + " the property unless it is shared with non-plugin artifacts. Versions inherited"
              + " from an external parent are overridden in the top-most project POM.",
          "mvnup PluginUpgradeStrategy.PLUGIN_UPGRADES (Maven 4.0.0-rc-7 source)",
          "https://maven.apache.org/docs/4.0.0-rc-3/release-notes.html",
          "Plugin descriptors on Maven Central (requiredJavaVersion)",
          "Experiments with Maven 4.0.0-rc-7 (see REPORT.md)");
    }

    @Override
    public List<Finding> detect(Project project) {
      List<Finding> findings = new ArrayList<>();
      Set<String> seen = new HashSet<>();
      for (Pom pom : project.poms()) {
        for (PluginDeclaration declaration : pom.plugins()) {
          if (declaration.key().equals(OLD_SCALA)) {
            String message =
                "Replaced "
                    + OLD_SCALA
                    + " with "
                    + NEW_SCALA.key()
                    + ":"
                    + NEW_SCALA.minimum()
                    + ": "
                    + NEW_SCALA.reason();
            findings.add(Finding.fix(pom, declaration.element(), message).with(ACTION, "migrate"));
            continue;
          }
          PluginFixes.forPlugin(declaration.key())
              .ifPresent(fix -> checkDeclared(project, pom, declaration, fix, seen, findings));
          for (Element dependency :
              declaration
                  .element()
                  .child("dependencies")
                  .map(d -> d.elements("dependency"))
                  .orElse(List.of())) {
            String key =
                dependency.childText("groupId").orElse("")
                    + ":"
                    + dependency.childText("artifactId").orElse("");
            PluginFixes.forDependency(key)
                .ifPresent(
                    fix -> checkVersion(project, pom, dependency, fix, false, seen, findings));
          }
        }
        checkInherited(project, pom, findings);
      }
      return findings;
    }

    private void checkDeclared(
        Project project,
        Pom pom,
        PluginDeclaration declaration,
        PluginFix fix,
        Set<String> seen,
        List<Finding> findings) {
      Element plugin = declaration.element();
      if (declaration.key().equals(SHADE) && usesCustomTransformers(project, pom)) {
        if (needsUpgrade(project, pom, plugin, fix)) {
          String message =
              "maven-shade-plugin is below "
                  + fix.minimum()
                  + " but uses custom ResourceTransformers, which may depend on libraries newer"
                  + " shade versions no longer bring along. Upgrade it by hand.";
          findings.add(Finding.note(pom, plugin, message));
        }
        return;
      }
      String source = pom.source(plugin).toLowerCase(Locale.ROOT);
      boolean errorProne = source.contains("errorprone") || source.contains("error_prone");
      checkVersion(project, pom, plugin, fix, errorProne, seen, findings);
    }

    private static boolean needsUpgrade(Project project, Pom pom, Element holder, PluginFix fix) {
      return holder
          .child("version")
          .flatMap(v -> Poms.valueSite(project, pom, v))
          .flatMap(site -> fix.replacementFor(site.value(), false))
          .isPresent();
    }

    private static boolean usesCustomTransformers(Project project, Pom pom) {
      List<Pom> family = new ArrayList<>(List.of(pom));
      family.addAll(project.ancestors(pom));
      return family.stream()
          .flatMap(p -> Poms.declarations(p, SHADE).stream())
          .flatMap(d -> d.element().descendants())
          .filter(e -> e.name().equals("transformer"))
          .anyMatch(e ->
              e.attribute("implementation")
                  .map(a -> !a.value().startsWith(SHADE_TRANSFORMERS))
                  .orElse(false));
    }

    private void checkVersion(
        Project project,
        Pom pom,
        Element holder,
        PluginFix fix,
        boolean errorProne,
        Set<String> seen,
        List<Finding> findings) {
      Optional<Element> version = holder.child("version").filter(v -> !v.text().isEmpty());
      if (version.isEmpty()) {
        return;
      }
      Optional<Poms.ValueSite> resolved = Poms.valueSite(project, pom, version.get());
      if (resolved.map(r -> r.value().matches(".*[\\[\\](),].*")).orElse(false)) {
        return;
      }
      if (resolved.isEmpty()) {
        if (fix.trigger() == FixTrigger.BELOW_MINIMUM) {
          String message =
              "Version "
                  + version.get().text()
                  + " of "
                  + fix.key()
                  + " cannot be resolved offline; Maven 4 needs at"
                  + " least "
                  + fix.minimum()
                  + " ("
                  + fix.reason()
                  + ").";
          findings.add(Finding.note(pom, version.get(), message));
        }
        return;
      }
      Optional<String> replacement = fix.replacementFor(resolved.get().value(), errorProne);
      if (replacement.isEmpty()) {
        return;
      }
      if (fix.artifactId().equals("quarkus-maven-plugin")
          && Versions.compare(resolved.get().value(), "3") < 0) {
        String message =
            "quarkus-maven-plugin "
                + resolved.get().value()
                + " does not work with Maven 4, and version "
                + fix.minimum()
                + " needs Quarkus 3. Migrate the application to Quarkus 3 first.";
        findings.add(Finding.note(pom, version.get(), message));
        return;
      }
      boolean viaProperty = resolved.get().element() != version.get();
      boolean shared = viaProperty && usedOutsidePlugins(project, resolved.get().element().name());
      Poms.ValueSite site =
          shared ? new Poms.ValueSite(pom, version.get(), resolved.get().value()) : resolved.get();
      if (seen.add(site.pom().path() + "@" + site.element().start())) {
        String where =
            site.element() == version.get() ? "" : " (property " + site.element().name() + ")";
        String message =
            "Changed "
                + fix.key()
                + " from "
                + site.value()
                + " to "
                + replacement.get()
                + where
                + ": "
                + fix.reason();
        findings.add(
            Finding.fix(site.pom(), site.element(), message)
                .with(ACTION, "set-version")
                .with("version", replacement.get()));
      }
    }

    private static boolean usedOutsidePlugins(Project project, String property) {
      String expression = "${" + property + "}";
      for (Pom pom : project.poms()) {
        boolean elsewhere =
            pom.root()
                .descendants()
                .filter(e -> e.elements().isEmpty() && e.text().contains(expression))
                .anyMatch(e -> !isPluginVersion(e));
        if (elsewhere) {
          return true;
        }
      }
      return false;
    }

    private static boolean isPluginVersion(Element element) {
      if (!element.name().equals("version")) {
        return false;
      }
      Optional<Element> holder = element.parent();
      boolean plugin = holder.map(h -> h.name().equals("plugin")).orElse(false);
      boolean pluginDependency =
          holder
              .flatMap(Element::parent)
              .flatMap(Element::parent)
              .map(h -> h.name().equals("plugin"))
              .orElse(false);
      return plugin || pluginDependency;
    }

    private void checkInherited(Project project, Pom pom, List<Finding> findings) {
      ParentLink link = project.parentOf(pom);
      if (link.kind() == ParentKind.UNRESOLVED) {
        String message =
            "The parent POM could not be read (not in the project, not in the local repository)."
                + " Plugin versions inherited from it were not checked; build the project once or"
                + " pass --local-repo, then run again.";
        findings.add(Finding.note(pom, pom.parentElement().orElseThrow(), message));
      }
      if (link.kind() != ParentKind.REPOSITORY && link.kind() != ParentKind.OUTSIDE) {
        return;
      }
      List<Pom> external = project.ancestors(pom);
      for (String key : usedPlugins(project, pom, external)) {
        Optional<PluginFix> fix = PluginFixes.forPlugin(key);
        boolean decidedLocally =
            Plugins.declaredVersion(pom, key, PluginSection.BUILD).isPresent()
                || Plugins.declaredVersion(pom, key, PluginSection.MANAGEMENT).isPresent();
        if (fix.isEmpty() || decidedLocally) {
          continue;
        }
        for (PluginSection section : List.of(PluginSection.BUILD, PluginSection.MANAGEMENT)) {
          Optional<String> inherited =
              external.stream()
                  .map(e -> Plugins.declaredVersion(e, key, section))
                  .flatMap(Optional::stream)
                  .findFirst()
                  .flatMap(v -> project.interpolate(pom, v));
          Optional<String> replacement = inherited.flatMap(v -> fix.get().replacementFor(v, false));
          if (replacement.isPresent()) {
            String message =
                "Overrode "
                    + key
                    + " "
                    + inherited.get()
                    + " inherited from the external parent with "
                    + replacement.get()
                    + ": "
                    + fix.get().reason();
            findings.add(
                Finding.fix(pom, pom.root(), message)
                    .with(ACTION, "override")
                    .with("key", key)
                    .with("version", replacement.get())
                    .with("section", section.name()));
            break;
          }
          if (inherited.isPresent()) {
            break;
          }
        }
      }
    }

    private static Set<String> usedPlugins(Project project, Pom top, List<Pom> external) {
      Set<String> used = new TreeSet<>();
      List<Pom> family = new ArrayList<>(List.of(top));
      family.addAll(project.descendantsOf(top));
      for (Pom member : family) {
        used.addAll(Plugins.lifecyclePlugins(member.packaging()));
        member.plugins().stream()
            .filter(d -> d.section() == PluginSection.BUILD)
            .forEach(d -> used.add(d.key()));
      }
      for (Pom ancestor : external) {
        ancestor.plugins().stream()
            .filter(d -> d.section() == PluginSection.BUILD && !d.inProfile())
            .forEach(d -> used.add(d.key()));
      }
      return used;
    }

    @Override
    public List<Change> apply(Project project, Finding finding) {
      Pom pom = project.pom(finding.file()).orElseThrow();
      return switch (finding.value(ACTION)) {
        case "migrate" -> migrate(pom, finding.element());
        case "override" -> override(pom, finding);
        default -> List.of(pom.setText(finding.element(), finding.value("version")));
      };
    }

    private static List<Change> migrate(Pom pom, Element plugin) {
      List<Change> changes = new ArrayList<>();
      String[] coordinates = NEW_SCALA.key().split(":");
      plugin.child("groupId").ifPresent(g -> changes.add(pom.setText(g, coordinates[0])));
      Element artifactId = plugin.child("artifactId").orElseThrow();
      Optional<Element> version = plugin.child("version");
      if (version.isPresent()) {
        changes.add(pom.setText(artifactId, coordinates[1]));
        changes.add(pom.setText(version.get(), NEW_SCALA.minimum()));
      } else {
        String eol = pom.document().lineSeparator() + pom.document().indentOf(artifactId);
        String text = coordinates[1] + "</artifactId>" + eol + "<version>" + NEW_SCALA.minimum();
        changes.add(new Edit(pom.path(), artifactId.openEnd(), artifactId.closeStart(), text));
      }
      return changes;
    }

    private static List<Change> override(Pom pom, Finding finding) {
      String[] coordinates = finding.value("key").split(":");
      PluginSection section = PluginSection.valueOf(finding.value("section"));
      Snippet version = Snippet.leaf("version", finding.value("version"));
      Optional<PluginDeclaration> existing =
          Poms.declarations(pom, finding.value("key")).stream()
              .filter(d -> d.section() == section && !d.inProfile())
              .findFirst();
      if (existing.isPresent()) {
        return List.of(
            pom.insertChildAfter(
                existing.get().element(), Set.of("groupId", "artifactId"), version));
      }
      Snippet plugin =
          Snippet.node(
              "plugin",
              Snippet.leaf("groupId", coordinates[0]),
              Snippet.leaf("artifactId", coordinates[1]),
              version);
      List<String> path =
          section == PluginSection.BUILD
              ? List.of("build", "plugins")
              : List.of("build", "pluginManagement", "plugins");
      return List.of(Poms.appendAt(pom, pom.root(), path, plugin));
    }

    @Override
    public boolean explains(Difference difference) {
      boolean pluginCategory =
          difference.category().equals("plugin") || difference.category().equals("managedPlugin");
      boolean moved =
          PluginFixes.forPlugin(difference.key())
              .map(f ->
                  difference.after().contains("version=" + f.minimum())
                      || difference.after().contains("version=" + f.preRelease().orElse("?")))
              .orElse(false);
      boolean extraRules = difference.after().contains("extra-enforcer-rules");
      return pluginCategory
          && (moved
              || extraRules
              || difference.key().equals(OLD_SCALA)
              || difference.key().equals(NEW_SCALA.key()));
    }
  }

  /**
   * Replaces core extensions that cannot be loaded by Maven 4.
   *
   * <p>Mirrors {@code AbstractUpgradeGoal.fixIncompatibleExtensions} of mvnup 4.0.0-rc-7.
   */
  static final class CoreExtensionsRule implements Rule {
    private static final String FILE = ".mvn/extensions.xml";
    private static final String CONFIG = ".mvn/maven.config";
    private static final String NISSE_FLAG = "-Dnisse.compat.osDetector";
    private static final String NISSE_VERSION = "0.4.4";
    private static final Set<String> DEVELOCITY =
        Set.of("develocity-maven-extension", "gradle-enterprise-maven-extension");

    @Override
    public RuleInfo info() {
      return RuleInfo.of(
          "core-extensions",
          RuleKind.REQUIRED,
          "Replace os-maven-plugin with Nisse and remove the Develocity extension in"
              + " .mvn/extensions.xml",
          "os-maven-plugin does not work as a Maven 4 core extension; the Maveniverse Nisse"
              + " extension provides the same os.detected.* properties when"
              + " -Dnisse.compat.osDetector is set, so POMs keep working unchanged. The Develocity"
              + " / Gradle Enterprise extension depends on the SLF4J SimpleLogger that Maven 4 no"
              + " longer ships; mvnup removes it, and so does this rule. Removing it disables build"
              + " scans until the vendor supports Maven 4, which is reported in the change log.",
          "mvnup AbstractUpgradeGoal.fixIncompatibleExtensions (Maven 4.0.0-rc-7 source)",
          "https://maven.apache.org/docs/4.0.0-rc-3/release-notes.html",
          "https://github.com/maveniverse/nisse");
    }

    @Override
    public List<Finding> detect(Project project) {
      List<Finding> findings = new ArrayList<>();
      Optional<XmlFile> file = project.xml(FILE);
      for (Element extension : file.map(f -> f.root().elements("extension")).orElse(List.of())) {
        String groupId = extension.childText("groupId").orElse("");
        String artifactId = extension.childText("artifactId").orElse("");
        if (groupId.equals("kr.motd.maven") && artifactId.equals("os-maven-plugin")) {
          String message =
              "Replaced kr.motd.maven:os-maven-plugin with eu.maveniverse.maven.nisse:extension:"
                  + NISSE_VERSION
                  + " and added "
                  + NISSE_FLAG
                  + " to "
                  + CONFIG;
          findings.add(Finding.fix(file.get(), extension, message).with("action", "nisse"));
        } else if (groupId.equals("com.gradle") && DEVELOCITY.contains(artifactId)) {
          String message =
              "Removed com.gradle:"
                  + artifactId
                  + " (cannot be loaded by Maven 4); build scans are disabled until"
                  + " a Maven 4 compatible version is added back";
          findings.add(Finding.fix(file.get(), extension, message).with("action", "remove"));
        }
      }
      for (Pom pom : project.poms()) {
        pom.root()
            .descendants()
            .filter(e ->
                e.name().equals("extension")
                    && e.childText("artifactId").orElse("").equals("os-maven-plugin"))
            .forEach(e ->
                findings.add(
                    Finding.note(
                        pom,
                        e,
                        "os-maven-plugin is used as a build extension. The Maven 4 release notes"
                            + " name Nisse (eu.maveniverse.maven.nisse:extension in"
                            + " .mvn/extensions.xml) as its replacement; verify that os.detected.*"
                            + " properties still resolve.")));
      }
      return findings;
    }

    @Override
    public List<Change> apply(Project project, Finding finding) {
      XmlFile file = project.xml(FILE).orElseThrow();
      Element extension = finding.element();
      if (finding.value("action").equals("remove")) {
        return List.of(file.remove(extension));
      }
      List<Change> changes = new ArrayList<>();
      changes.add(
          file.setText(extension.child("groupId").orElseThrow(), "eu.maveniverse.maven.nisse"));
      changes.add(file.setText(extension.child("artifactId").orElseThrow(), "extension"));
      extension.child("version").ifPresent(v -> changes.add(file.setText(v, NISSE_VERSION)));
      Optional<TextFile> config = project.file(CONFIG);
      if (config.isEmpty()) {
        changes.add(new NewFile(CONFIG, NISSE_FLAG + "\n"));
      } else if (!config.get().text().contains(NISSE_FLAG)) {
        String text = config.get().text();
        String eol = config.get().lineSeparator();
        String separator = text.isEmpty() || text.endsWith("\n") ? "" : eol;
        changes.add(new Edit(CONFIG, text.length(), text.length(), separator + NISSE_FLAG + eol));
      }
      return changes;
    }
  }

  /**
   * Excludes binary files from resource filtering.
   *
   * <p>mvnup adds a fixed list of extensions whenever filtering is enabled. This rule looks at the
   * files that are actually in the filtered directories and only excludes what is there.
   */
  static final class ResourceFilteringRule extends PomRule {
    private static final String RESOURCES = DEFAULT_PLUGIN_GROUP + ":maven-resources-plugin";
    private static final String EXTENSIONS = "nonFilteredFileExtensions";
    private static final Set<String> PLUGIN_DEFAULTS = Set.of("jpg", "jpeg", "gif", "bmp", "png");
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
            "tiff",
            "ico",
            "woff",
            "woff2",
            "ttf",
            "eot",
            "mp3",
            "mp4",
            "swf",
            "ser",
            "keystore",
            "jks",
            "p12",
            "pfx");

    @Override
    public RuleInfo info() {
      return RuleInfo.of(
          "resource-filtering-binaries",
          RuleKind.REQUIRED,
          "Exclude binary files that are present in filtered resource directories from filtering",
          "With Maven 4, filtered resources are decoded strictly; a binary file in a directory with"
              + " <filtering>true</filtering> fails with MalformedInputException where Maven 3"
              + " silently passed it through (and possibly corrupted it). Excluding the extension"
              + " copies the file unchanged.",
          "https://github.com/apache/maven/issues/12455",
          "mvnup ResourceFilteringStrategy",
          "https://maven.apache.org/plugins/maven-resources-plugin/examples/binaries-filtering.html");
    }

    @Override
    void detect(Project project, Pom pom, List<Finding> findings) {
      Set<String> present = new TreeSet<>();
      for (Element resource : filteredResources(pom)) {
        String fallback =
            resource.name().equals("resource") ? "src/main/resources" : "src/test/resources";
        String directory =
            resource
                .childText("directory")
                .filter(d -> !d.isEmpty())
                .orElse(fallback)
                .replace("${basedir}/", "")
                .replace("${project.basedir}/", "");
        if (!directory.contains("${")) {
          present.addAll(
              project
                  .surroundings()
                  .fileExtensionsBelow(ProjectPaths.resolve(pom.directory(), directory)));
        }
      }
      present.retainAll(BINARY);
      present.removeAll(configured(project, pom));
      if (!present.isEmpty()) {
        String message =
            "Excluded binary file types from resource filtering: " + String.join(", ", present);
        findings.add(
            Finding.fix(pom, pom.root(), message).with("extensions", String.join(",", present)));
      }
    }

    private static List<Element> filteredResources(Pom pom) {
      List<Element> result = new ArrayList<>();
      for (Element base : pom.modelBases()) {
        base.find("build", "resources").ifPresent(r -> result.addAll(r.elements("resource")));
        base.find("build", "testResources")
            .ifPresent(r -> result.addAll(r.elements("testResource")));
      }
      return result.stream()
          .filter(r -> r.childText("filtering").orElse("").equals("true"))
          .toList();
    }

    private static Set<String> configured(Project project, Pom pom) {
      Set<String> result = new HashSet<>(PLUGIN_DEFAULTS);
      List<Pom> chain = new ArrayList<>(List.of(pom));
      chain.addAll(project.ancestors(pom));
      chain.stream()
          .flatMap(p -> Poms.declarations(p, RESOURCES).stream())
          .flatMap(d -> d.element().descendants())
          .filter(e -> e.name().equals(EXTENSIONS))
          .flatMap(e -> e.elements().stream())
          .forEach(e -> result.add(e.text()));
      return result;
    }

    @Override
    List<Change> fix(Project project, Pom pom, Finding finding) {
      List<Snippet> entries =
          Arrays.stream(finding.value("extensions").split(","))
              .map(e -> Snippet.leaf("nonFilteredFileExtension", e))
              .toList();
      Optional<PluginDeclaration> plugin =
          Poms.declarations(pom, RESOURCES).stream()
              .filter(d -> d.section() == PluginSection.BUILD && !d.inProfile())
              .findFirst();
      if (plugin.isEmpty()) {
        Snippet declaration =
            Snippet.node(
                "plugin",
                Snippet.leaf("artifactId", "maven-resources-plugin"),
                Snippet.node("configuration", Snippet.node(EXTENSIONS, entries)));
        return List.of(Poms.appendAt(pom, pom.root(), List.of("build", "plugins"), declaration));
      }
      Optional<Element> list = plugin.get().element().find("configuration", EXTENSIONS);
      if (list.isPresent()) {
        return List.of(pom.appendChildren(list.get(), entries));
      }
      return List.of(
          Poms.appendAt(
              pom,
              plugin.get().element(),
              List.of("configuration"),
              Snippet.node(EXTENSIONS, entries)));
    }

    @Override
    public boolean explains(Difference difference) {
      return difference.category().equals("plugin")
          && difference.key().equals(RESOURCES)
          && difference.after().contains(EXTENSIONS);
    }
  }

  /**
   * Adds the standalone Nashorn engine to maven-antrun-plugin when a build script uses JavaScript.
   *
   * <p>The engine was removed from the JDK in Java 15; Maven 4 runs on Java 17 or newer.
   */
  static final class AntrunNashornRule extends PomRule {
    private static final String ANTRUN = DEFAULT_PLUGIN_GROUP + ":maven-antrun-plugin";
    private static final String NASHORN_VERSION = "15.7";

    @Override
    public RuleInfo info() {
      return RuleInfo.of(
          "antrun-nashorn",
          RuleKind.REQUIRED,
          "Add org.openjdk.nashorn:nashorn-core to maven-antrun-plugin when it runs JavaScript",
          "<script language=\"javascript\"> runs inside Maven's JVM. JDK 15 removed the built-in"
              + " Nashorn engine, so on the JDK 17 that Maven 4 needs the build fails with 'Unable"
              + " to create javax script engine'. The standalone Nashorn (Java 11+) registers"
              + " itself and restores the previous behaviour.",
          "https://github.com/apache/maven/issues/12988",
          "mvnup NashornCompatibilityStrategy",
          "https://openjdk.org/jeps/372");
    }

    @Override
    void detect(Project project, Pom pom, List<Finding> findings) {
      for (PluginDeclaration declaration : Poms.declarations(pom, ANTRUN)) {
        Element plugin = declaration.element();
        boolean javascript =
            plugin
                .descendants()
                .filter(e -> e.name().equals("script"))
                .anyMatch(e ->
                    e.attribute("language")
                        .map(a -> a.value().equalsIgnoreCase("javascript"))
                        .orElse(false));
        boolean hasEngine =
            plugin
                .descendants()
                .anyMatch(e -> e.name().equals("artifactId") && e.text().equals("nashorn-core"));
        if (javascript && !hasEngine) {
          String message =
              "Added org.openjdk.nashorn:nashorn-core:"
                  + NASHORN_VERSION
                  + " as dependency of maven-antrun-plugin";
          findings.add(Finding.fix(pom, plugin, message));
        }
      }
    }

    @Override
    List<Change> fix(Project project, Pom pom, Finding finding) {
      Element plugin = finding.element();
      Snippet dependency =
          Snippet.node(
              "dependency",
              Snippet.leaf("groupId", "org.openjdk.nashorn"),
              Snippet.leaf("artifactId", "nashorn-core"),
              Snippet.leaf("version", NASHORN_VERSION));
      Optional<Element> dependencies = plugin.child("dependencies");
      if (dependencies.isPresent()) {
        return List.of(pom.appendChild(dependencies.get(), dependency));
      }
      Set<String> before = Set.of("groupId", "artifactId", "version", "extensions", "executions");
      return List.of(
          pom.insertChildAfter(plugin, before, Snippet.node("dependencies", dependency)));
    }

    @Override
    public boolean explains(Difference difference) {
      return difference.category().equals("plugin")
          && difference.key().equals(ANTRUN)
          && difference.after().contains("nashorn-core");
    }
  }

  /**
   * Repairs {@code Automatic-Module-Name} manifest entries that are not legal Java module names.
   */
  static final class AutomaticModuleNameRule extends PomRule {
    private static final Pattern LEGAL =
        Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*");

    @Override
    public RuleInfo info() {
      return RuleInfo.of(
          "automatic-module-name",
          RuleKind.REQUIRED,
          "Replace dashes in Automatic-Module-Name manifest entries with dots",
          "maven-archiver 3.3.0+ (used by the jar plugin version Maven 4 binds by default) fails"
              + " the build on an Automatic-Module-Name that is not a legal module name. A name"
              + " with a dash was never usable on the module path (the JDK rejects it), so no"
              + " consumer can depend on the old value.",
          "https://github.com/apache/maven/issues/12984",
          "https://issues.apache.org/jira/browse/MSHARED-773",
          "mvnup ModuleNameFixStrategy");
    }

    @Override
    void detect(Project project, Pom pom, List<Finding> findings) {
      pom.root()
          .descendants()
          .filter(e -> e.name().equals("Automatic-Module-Name") && e.text().contains("-"))
          .forEach(e -> {
            String fixed = e.text().replace('-', '.');
            if (e.text().contains("${")) {
              findings.add(
                  Finding.note(
                      pom,
                      e,
                      "Automatic-Module-Name '"
                          + e.text()
                          + "' may expand to an illegal module name."));
            } else if (LEGAL.matcher(fixed).matches()) {
              findings.add(
                  Finding.fix(pom, e, "Changed Automatic-Module-Name " + e.text() + " to " + fixed)
                      .with("name", fixed));
            } else {
              findings.add(
                  Finding.note(
                      pom,
                      e,
                      "Automatic-Module-Name '" + e.text() + "' is not a legal module name."));
            }
          });
    }

    @Override
    List<Change> fix(Project project, Pom pom, Finding finding) {
      return List.of(pom.setText(finding.element(), finding.value("name")));
    }

    @Override
    public boolean explains(Difference difference) {
      return difference.after().contains("Automatic-Module-Name")
          || difference.before().contains("Automatic-Module-Name");
    }
  }

  /**
   * Raises compiler levels that the minimum build JDK can no longer compile.
   *
   * <p>The compilation target is otherwise left exactly as it is.
   */
  static final class CompilerLevelRule implements Rule {
    private static final String COMPILER = DEFAULT_PLUGIN_GROUP + ":maven-compiler-plugin";
    private static final Set<String> SETTINGS =
        Set.of("source", "target", "release", "testSource", "testTarget", "testRelease");

    @Override
    public RuleInfo info() {
      return RuleInfo.of(
          "compiler-level",
          RuleKind.REQUIRED,
          "Raise source/target/release levels the minimum build JDK cannot compile any more",
          "Maven 4 runs on JDK 17 or newer, and javac dropped level 6 in JDK 12 and level 7 in JDK"
              + " 20 (JEP 182). A level below what the minimum build JDK supports makes compilation"
              + " fail, so it is raised to the lowest level that JDK still supports. Every other"
              + " level stays untouched.",
          "https://openjdk.org/jeps/182",
          "https://maven.apache.org/whatsnewinmaven4.html (Required Java version)",
          "Maven 4.0.0-rc-7 JdkSourceLevelSupport");
    }

    @Override
    public List<Finding> detect(Project project) {
      int jdk = JavaRequirement.of(project).minimum();
      int lowest = JavaRequirement.lowestCompilerLevel(jdk);
      List<Finding> findings = new ArrayList<>();
      Set<String> seen = new HashSet<>();
      for (Pom pom : project.poms()) {
        for (Element setting : settings(pom)) {
          Optional<Poms.ValueSite> site = Poms.valueSite(project, pom, setting);
          OptionalInt level =
              site.map(s -> Versions.javaFeature(s.value())).orElse(OptionalInt.empty());
          if (level.isEmpty()
              || !seen.add(site.get().pom().path() + "@" + site.get().element().start())) {
            continue;
          }
          if (level.getAsInt() < lowest) {
            String value =
                site.get().value().startsWith("1.") ? "1." + lowest : Integer.toString(lowest);
            String message =
                "Raised compiler level <"
                    + setting.name()
                    + "> from "
                    + site.get().value()
                    + " to "
                    + value
                    + ": JDK "
                    + jdk
                    + " cannot compile for anything lower";
            findings.add(
                Finding.fix(site.get().pom(), site.get().element(), message).with("level", value));
          } else if (level.getAsInt() < 8) {
            String message =
                "Compiler level "
                    + site.get().value()
                    + " is only supported up to JDK 19. It was kept because the"
                    + " minimum build JDK "
                    + jdk
                    + " still compiles it; building with JDK 20+ needs level 8.";
            findings.add(Finding.note(site.get().pom(), site.get().element(), message));
          }
        }
      }
      return findings;
    }

    private static List<Element> settings(Pom pom) {
      List<Element> result = new ArrayList<>();
      for (Element base : pom.modelBases()) {
        for (Element property : base.child("properties").map(Element::elements).orElse(List.of())) {
          if (property.name().startsWith("maven.compiler.")
              && SETTINGS.contains(property.name().substring(15))) {
            result.add(property);
          }
        }
      }
      for (PluginDeclaration declaration : Poms.declarations(pom, COMPILER)) {
        for (Element configuration : Poms.configurations(declaration.element())) {
          configuration.elements().stream()
              .filter(e -> SETTINGS.contains(e.name()))
              .forEach(result::add);
        }
      }
      return result;
    }

    @Override
    public List<Change> apply(Project project, Finding finding) {
      Pom pom = project.pom(finding.file()).orElseThrow();
      return List.of(pom.setText(finding.element(), finding.value("level")));
    }

    @Override
    public boolean explains(Difference difference) {
      return difference.category().equals("plugin") && difference.key().equals(COMPILER);
    }
  }

  /**
   * Removes JVM options that JDK 17 refuses to start with.
   *
   * <p>Verified with Temurin 17.0.21: each option below ends with "Unrecognized VM option ... Could
   * not create the Java Virtual Machine" (or, for endorsed dirs, a fatal error).
   */
  static final class RemovedJvmOptionsRule implements Rule {
    private static final String JVM_CONFIG = ".mvn/jvm.config";
    private static final String TOOLCHAINS = DEFAULT_PLUGIN_GROUP + ":maven-toolchains-plugin";
    private static final String VALUE = "[^\\s<\"']+";
    private static final Pattern REMOVED =
        Pattern.compile(
            "(?<![\\w.-])("
                + String.join(
                    "|",
                    "-XX:(?:Max)?PermSize=" + VALUE,
                    "-XX:[+-]UseConcMarkSweepGC",
                    "-XX:[+-]?CMS\\w+(?:=" + VALUE + ")?",
                    "-XX:[+-]UseParNewGC",
                    "-XX:[+-]AggressiveOpts",
                    "-Djava\\.endorsed\\.dirs=" + VALUE)
                + ")[ \\t]*");

    @Override
    public RuleInfo info() {
      return RuleInfo.of(
          "removed-jvm-options",
          RuleKind.REQUIRED,
          "Remove JVM options that no longer exist in JDK 17 from .mvn/jvm.config and POMs",
          "Maven 4 needs JDK 17. On JDK 17 the JVM does not start with -XX:MaxPermSize,"
              + " -XX:PermSize, the CMS collector flags, -XX:+UseParNewGC, -XX:+AggressiveOpts or"
              + " -Djava.endorsed.dirs. In .mvn/jvm.config that stops Maven itself; in a POM"
              + " (surefire argLine and similar) it stops the forked JVM. The options had no effect"
              + " (PermSize since Java 8) or select a collector that no longer exists, so removing"
              + " them does not change results.",
          "https://openjdk.org/jeps/363",
          "https://openjdk.org/jeps/122",
          "Experiment with Temurin 17.0.21");
    }

    @Override
    public List<Finding> detect(Project project) {
      List<Finding> findings = new ArrayList<>();
      project
          .file(JVM_CONFIG)
          .ifPresent(f -> scan(f.path(), f.text(), 0, f.text().length(), findings));
      boolean toolchains =
          project.poms().stream().anyMatch(p -> !Poms.declarations(p, TOOLCHAINS).isEmpty());
      for (Pom pom : project.poms()) {
        List<Finding> inPom = new ArrayList<>();
        pom.root()
            .descendants()
            .flatMap(e -> e.children().stream())
            .filter(Text.class::isInstance)
            .forEach(t -> scan(pom.path(), pom.document().text(), t.start(), t.end(), inPom));
        for (Finding finding : inPom) {
          String note =
              finding.message().replace("Removed", "Found")
                  + "; the project uses toolchains, so check which JDK runs it";
          findings.add(toolchains ? Finding.noteAt(finding.file(), finding.line(), note) : finding);
        }
      }
      return findings;
    }

    private static void scan(String file, String text, int start, int end, List<Finding> findings) {
      Matcher matcher = REMOVED.matcher(text).region(start, end);
      while (matcher.find()) {
        boolean last =
            matcher.end() == end
                || text.charAt(matcher.end()) == '\n'
                || text.charAt(matcher.end()) == '\r';
        int from = matcher.start();
        while (last
            && from > start
            && (text.charAt(from - 1) == ' ' || text.charAt(from - 1) == '\t')) {
          from--;
        }
        String message = "Removed JVM option " + matcher.group(1) + " (not accepted by JDK 17)";
        findings.add(
            Poms.textFinding(
                file, Poms.lineAt(text, matcher.start()), message, from, matcher.end(), ""));
      }
    }

    @Override
    public List<Change> apply(Project project, Finding finding) {
      return Poms.textEdit(finding);
    }

    @Override
    public boolean explains(Difference difference) {
      return REMOVED.matcher(difference.before()).find();
    }
  }

  /**
   * Updates {@code .mvn/maven.config} and {@code .mvn/jvm.config} for the Maven 4 command line.
   *
   * <p>The option lists come from comparing {@code mvn --help} of Maven 3.9.16 and 4.0.0-rc-7.
   */
  static final class MavenConfigRule implements Rule {
    private static final List<String> FILES = List.of(".mvn/maven.config", ".mvn/jvm.config");
    private static final Set<String> REMOVED =
        Set.of(
            "-cpu",
            "--check-plugin-updates",
            "-npr",
            "--no-plugin-registry",
            "-npu",
            "--no-plugin-updates",
            "-up",
            "--update-plugins",
            "-llr",
            "--legacy-local-repository");
    private static final Map<String, String> RENAMED =
        Map.of(
            "-gs", "-is",
            "--global-settings", "--install-settings",
            "-gt", "-it",
            "--global-toolchains", "--install-toolchains");
    private static final Map<String, String> REPLACED_TEXT =
        Map.of(
            "-Dorg.slf4j.simpleLogger.",
            "-Dmaven.logger.",
            "org.apache.maven.cli.transfer.Slf4jMavenTransferListener",
            "org.apache.maven.cling.transfer.Slf4jMavenTransferListener");

    @Override
    public RuleInfo info() {
      return RuleInfo.of(
          "maven-config-options",
          RuleKind.REQUIRED,
          "Update command line options and logger properties in .mvn/maven.config and"
              + " .mvn/jvm.config",
          "Maven 4 no longer knows -cpu, -npr, -npu, -up (no-ops since Maven 3) and -llr, and fails"
              + " on unknown options. -gs/-gt are deprecated in favour of -is/-it (same meaning)."
              + " Logger settings moved from org.slf4j.simpleLogger.* to maven.logger.*, and the"
              + " transfer listener class moved to the org.apache.maven.cling package, so the"
              + " common 'hide download progress' setting silently stops working unless the name is"
              + " updated.",
          "mvn --help of Maven 3.9.16 and 4.0.0-rc-7 (compared)",
          "https://issues.apache.org/jira/browse/MNG-8503",
          "Maven 4.0.0-rc-7 CommonsCliOptions, MavenBaseLogger, Constants.MAVEN_LOGGER_PREFIX");
    }

    @Override
    public List<Finding> detect(Project project) {
      List<Finding> findings = new ArrayList<>();
      for (String path : FILES) {
        Optional<TextFile> file = project.file(path);
        if (file.isEmpty()) {
          continue;
        }
        String text = file.get().text();
        Matcher line = Pattern.compile("[^\\r\\n]*(\\r?\\n|$)").matcher(text);
        boolean isMavenConfig = path.endsWith("maven.config");
        while (line.find() && line.end() > line.start()) {
          String content = line.group().stripTrailing();
          Optional<String> rewritten = rewrite(content.trim(), isMavenConfig);
          if (rewritten.isPresent()) {
            int number = Poms.lineAt(text, line.start());
            findings.add(
                lineFinding(path, line.start(), line.end(), content, rewritten.get(), number));
          }
        }
      }
      return findings;
    }

    private static Finding lineFinding(
        String path, int start, int end, String content, String rewritten, int index) {
      if (rewritten.isEmpty()) {
        String message = "Removed option " + content.trim() + " (not supported by Maven 4)";
        return Poms.textFinding(path, index, message, start, end, "");
      }
      int contentEnd = start + content.length();
      int contentStart = contentEnd - content.stripLeading().length();
      String message = "Changed '" + content.trim() + "' to '" + rewritten + "'";
      return Poms.textFinding(path, index, message, contentStart, contentEnd, rewritten);
    }

    private static Optional<String> rewrite(String line, boolean mavenConfig) {
      if (mavenConfig && REMOVED.contains(line)) {
        return Optional.of("");
      }
      String result = line;
      if (mavenConfig) {
        for (Map.Entry<String, String> renamed : RENAMED.entrySet()) {
          String option = renamed.getKey();
          boolean matches =
              result.equals(option)
                  || result.startsWith(option + " ")
                  || result.startsWith(option + "=");
          if (matches) {
            result = renamed.getValue() + result.substring(option.length());
          }
        }
      }
      for (Map.Entry<String, String> replaced : REPLACED_TEXT.entrySet()) {
        result = result.replace(replaced.getKey(), replaced.getValue());
      }
      return result.equals(line) ? Optional.empty() : Optional.of(result);
    }

    @Override
    public List<Change> apply(Project project, Finding finding) {
      return Poms.textEdit(finding);
    }
  }

  /** Points the Maven Wrapper at the target Maven version. */
  static final class WrapperRule implements Rule {
    private static final String SUFFIX = ".mvn/wrapper/maven-wrapper.properties";
    private static final Pattern URL =
        Pattern.compile(
            "(?m)^(distributionUrl\\s*[=:]\\s*.*?/apache-maven/)([^/\\r\\n]+)"
                + "(/apache-maven-)([^/\\r\\n]+?)(-bin\\.(?:zip|tar\\.gz))[ \\t]*$");
    private static final Pattern ANY_URL =
        Pattern.compile("(?m)^distributionUrl\\s*[=:]\\s*(\\S+)");
    private static final Pattern CHECKSUM =
        Pattern.compile("(?m)^(distributionSha256Sum\\s*[=:]\\s*)([0-9a-fA-F]+)[ \\t]*$");

    @Override
    public RuleInfo info() {
      return RuleInfo.of(
          "wrapper-distribution",
          RuleKind.REQUIRED,
          "Set the Maven Wrapper distributionUrl (and checksum) to Maven " + TARGET_MAVEN_VERSION,
          "The wrapper decides which Maven builds the project. Only the version inside the URL is"
              + " replaced, so a company mirror stays in place. The mvnw scripts and wrapper jar"
              + " are left alone: experiments showed that every wrapper generation (Takari 0.5.6,"
              + " 3.1.0, 3.2.0, 3.3.4; jar and script-only types) starts Maven 4.0.0-rc-7 once the"
              + " URL is changed.",
          "https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html (Install and use Maven"
              + " 4)",
          "https://maven.apache.org/tools/wrapper/",
          "Experiments with wrapper 0.5.6, 3.1.0, 3.2.0 and 3.3.4 against Maven 4.0.0-rc-7");
    }

    @Override
    public List<Finding> detect(Project project) {
      List<Finding> findings = new ArrayList<>();
      for (TextFile file : project.files().values()) {
        if (!file.path().endsWith(SUFFIX)) {
          continue;
        }
        String text = file.text();
        Matcher url = URL.matcher(text);
        if (!url.find()) {
          Matcher any = ANY_URL.matcher(text);
          if (any.find() && !any.group(1).contains(TARGET_MAVEN_VERSION)) {
            String message =
                "distributionUrl "
                    + any.group(1)
                    + " is not a standard apache-maven URL; point it at Maven "
                    + TARGET_MAVEN_VERSION
                    + " by hand.";
            findings.add(Finding.noteAt(file.path(), Poms.lineAt(text, any.start()), message));
          }
          continue;
        }
        if (!url.group(2).equals(TARGET_MAVEN_VERSION)
            || !url.group(4).equals(TARGET_MAVEN_VERSION)) {
          String replacement =
              url.group(1)
                  + TARGET_MAVEN_VERSION
                  + url.group(3)
                  + TARGET_MAVEN_VERSION
                  + url.group(5);
          String message =
              "Changed wrapper distribution from Maven "
                  + url.group(4)
                  + " to "
                  + TARGET_MAVEN_VERSION;
          findings.add(
              Poms.textFinding(
                  file.path(),
                  Poms.lineAt(text, url.start()),
                  message,
                  url.start(),
                  url.end(),
                  replacement));
        }
        String expected = TARGET_DISTRIBUTION_SHA256.get(url.group(5));
        Matcher checksum = CHECKSUM.matcher(text);
        if (checksum.find() && !checksum.group(2).equalsIgnoreCase(expected)) {
          String message =
              "Updated distributionSha256Sum for the Maven "
                  + TARGET_MAVEN_VERSION
                  + " distribution";
          findings.add(
              Poms.textFinding(
                  file.path(),
                  Poms.lineAt(text, checksum.start()),
                  message,
                  checksum.start(2),
                  checksum.end(2),
                  expected));
        }
      }
      return findings;
    }

    @Override
    public List<Change> apply(Project project, Finding finding) {
      return Poms.textEdit(finding);
    }
  }

  /**
   * Upgrades POMs from model version 4.0.0 to 4.1.0.
   *
   * <p>This is the gate for all Maven 4 only POM features; the modernisation rules after it only
   * act on POMs that are already 4.1.0.
   */
  static final class ModelVersionRule extends PomRule {
    @Override
    public RuleInfo info() {
      return RuleInfo.of(
          "model-version",
          RuleKind.MODERNIZATION,
          "Upgrade the POM to model version 4.1.0 (namespace, schema location, no <modelVersion>)",
          "Model 4.1.0 is required for subprojects, the root attribute, inference, <sources> and"
              + " bom packaging. Maven 4 derives the model version from the namespace, so"
              + " <modelVersion> is removed; a POM without namespace gets one, because Maven 4"
              + " rejects model 4.1.0 without it. Consumers are not affected: Maven 4 publishes a"
              + " 4.0.0 consumer POM.",
          "https://maven.apache.org/whatsnewinmaven4.html (Model version 4.1.0)",
          "https://maven.apache.org/xsd/maven-4.1.0.xsd",
          "mvnup ModelUpgradeStrategy and InferenceStrategy.applyModelVersionInference",
          "Maven 4.0.0-rc-7 DefaultModelBuilder (model version from namespace)");
    }

    @Override
    void detect(Project project, Pom pom, List<Finding> findings) {
      if (pom.modelVersion().equals(LEGACY_MODEL_VERSION)) {
        findings.add(
            Finding.fix(
                pom, pom.root(), "Upgraded POM model version 4.0.0 to " + TARGET_MODEL_VERSION));
      }
    }

    @Override
    List<Change> fix(Project project, Pom pom, Finding finding) {
      Element root = pom.root();
      List<Change> changes = new ArrayList<>();
      changes.add(pom.setAttribute(root, "xmlns", POM_NAMESPACE_PREFIX + TARGET_MODEL_VERSION));
      root.attribute("xsi:schemaLocation")
          .ifPresent(a ->
              changes.add(pom.setAttribute(root, "xsi:schemaLocation", TARGET_SCHEMA_LOCATION)));
      root.child("modelVersion").ifPresent(v -> changes.add(pom.remove(v)));
      return changes;
    }
  }

  /** Marks the POM in the project directory as the root of the build. */
  static final class RootAttributeRule implements Rule {
    @Override
    public RuleInfo info() {
      return RuleInfo.of(
          "root-attribute",
          RuleKind.MODERNIZATION,
          "Add root=\"true\" to the root POM (or to each independent root if there are several)",
          "Maven 4 needs to know the root directory (for ${project.rootDirectory}, for loading the"
              + " whole reactor when building a subproject, and it warns when it cannot find it)."
              + " The root attribute of model 4.1.0 declares it in the POM itself instead of"
              + " relying on a .mvn directory. Verified: with the attribute and no .mvn directory,"
              + " Maven 4.0.0-rc-7 prints no root directory warning.",
          "https://maven.apache.org/whatsnewinmaven4.html (Declaring the root directory)",
          "https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html (Define project's root"
              + " directory)",
          "Experiment with Maven 4.0.0-rc-7");
    }

    @Override
    public List<Finding> detect(Project project) {
      List<Finding> findings = new ArrayList<>();
      for (Pom pom : roots(project)) {
        boolean pending = pom.modelVersion().equals(LEGACY_MODEL_VERSION);
        if (!pending && pom.root().attribute("root").isEmpty()) {
          findings.add(check(project, pom));
        }
      }
      return findings;
    }

    /**
     * Returns the POMs that sit at the top of a directory tree of the project: the POM in the
     * project directory, or, if there is none, every POM without another POM above it that is not
     * aggregated by another POM.
     */
    private static List<Pom> roots(Project project) {
      if (project.rootPom().isPresent()) {
        return List.of(project.rootPom().get());
      }
      return project.poms().stream()
          .filter(p -> project.reactorRoot(p) == p)
          .filter(p -> project.poms().stream().noneMatch(o -> o != p && isBelow(p, o)))
          .toList();
    }

    private static boolean isBelow(Pom pom, Pom other) {
      return other.directory().isEmpty() || pom.directory().startsWith(other.directory() + "/");
    }

    private static Finding check(Project project, Pom pom) {
      if (project.parentOf(pom).kind() == ParentKind.OUTSIDE) {
        String message =
            "The parent POM lies in a directory above the project directory, so this POM is not the"
                + " root of the build. Add root=\"true\" to the real root POM (or keep a .mvn"
                + " directory there).";
        return Finding.note(pom, pom.root(), message);
      }
      List<Pom> related = new ArrayList<>(project.modulesOf(pom));
      related.addAll(project.childrenOf(pom));
      project.parentOf(pom).pom().filter(p -> p.origin() == Origin.PROJECT).ifPresent(related::add);
      if (related.stream().anyMatch(r -> r != pom && !isBelow(r, pom))) {
        String message =
            "This build spans sibling directories, so no single POM directory is its root. Create"
                + " an (empty) .mvn directory in the common parent directory to mark the root for"
                + " Maven 4.";
        return Finding.note(pom, pom.root(), message);
      }
      return Finding.fix(pom, pom.root(), "Added root=\"true\" to the root POM");
    }

    @Override
    public List<Change> apply(Project project, Finding finding) {
      Pom pom = project.pom(finding.file()).orElseThrow();
      return List.of(pom.setAttribute(pom.root(), "root", "true"));
    }
  }

  /** Renames {@code <modules>} to {@code <subprojects>}. */
  static final class SubprojectsRule extends PomRule {
    @Override
    public RuleInfo info() {
      return RuleInfo.of(
          "subprojects",
          RuleKind.MODERNIZATION,
          "Rename <modules>/<module> to <subprojects>/<subproject>",
          "Model 4.1.0 deprecates <modules> (Maven 4 warns: 'deprecated modules element, use"
              + " subprojects instead'). The new elements have the same content and meaning, also"
              + " inside profiles.",
          "https://maven.apache.org/whatsnewinmaven4.html (Modules are now subprojects)",
          "Maven 4.0.0-rc-7 DefaultModelValidator",
          "mvnup ModelUpgradeStrategy.convertModulesToSubprojects");
    }

    @Override
    void detect(Project project, Pom pom, List<Finding> findings) {
      if (pom.modelVersion().equals(LEGACY_MODEL_VERSION)) {
        return;
      }
      for (Element base : pom.modelBases()) {
        base.child("modules")
            .ifPresent(
                m -> findings.add(Finding.fix(pom, m, "Renamed <modules> to <subprojects>")));
      }
    }

    @Override
    List<Change> fix(Project project, Pom pom, Finding finding) {
      Element modules = finding.element();
      List<Change> changes = new ArrayList<>(pom.rename(modules, "subprojects"));
      modules.elements("module").forEach(m -> changes.addAll(pom.rename(m, "subproject")));
      return changes;
    }
  }

  /** Replaces the deprecated {@code pre-*} / {@code post-*} phase aliases. */
  static final class LifecyclePhasesRule extends PomRule {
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
      return RuleInfo.of(
          "lifecycle-phases",
          RuleKind.MODERNIZATION,
          "Bind executions to before:/after: phases instead of the deprecated pre-/post- aliases",
          "In Maven 4 every phase has before: and after: phases; pre-clean, post-clean,"
              + " pre-integration-test, post-integration-test, pre-site and post-site only remain"
              + " as deprecated aliases of them. The alias and its replacement are the same phase,"
              + " so the build plan does not change. (Maven 4 itself runs after:<phase> whenever"
              + " <phase> runs; that is a Maven 4 behaviour change, not one of this rule.)",
          "https://maven.apache.org/whatsnewinmaven4.html (Before- and after-phases)",
          "https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html (Replace plugin"
              + " bindings)",
          "mvnup ModelUpgradeStrategy.upgradeDeprecatedPhases");
    }

    @Override
    void detect(Project project, Pom pom, List<Finding> findings) {
      for (PluginDeclaration declaration : pom.plugins()) {
        for (Element execution :
            declaration
                .element()
                .child("executions")
                .map(e -> e.elements("execution"))
                .orElse(List.of())) {
          Optional<Element> phase = execution.child("phase");
          String replacement = phase.map(p -> PHASES.get(p.text())).orElse(null);
          if (replacement != null) {
            String message = "Changed phase " + phase.get().text() + " to " + replacement;
            findings.add(Finding.fix(pom, phase.get(), message).with("phase", replacement));
          }
        }
      }
    }

    @Override
    List<Change> fix(Project project, Pom pom, Finding finding) {
      return List.of(pom.setText(finding.element(), finding.value("phase")));
    }

    @Override
    public boolean explains(Difference difference) {
      return difference.category().equals("plugin")
          && PHASES.values().stream().anyMatch(p -> difference.after().contains("phase=" + p));
    }
  }

  /**
   * Converts {@code <sourceDirectory>}, {@code <testSourceDirectory>}, {@code <resources>} and
   * {@code <testResources>} into the {@code <sources>} element of model 4.1.0.
   *
   * <p>The conversion is only done where it provably keeps the build identical. Experiments with
   * Maven 4.0.0-rc-7 showed two traps: {@code <sources>} of parent and child are merged (legacy
   * {@code <resources>} of a child replace the parent's), and declaring any resource in {@code
   * <sources>} switches off the legacy resources of that scope, including the default directory.
   * Therefore a POM is converted only if no other POM in its inheritance line configures sources,
   * and every legacy entry is carried over, the default directories included.
   */
  static final class SourceRootsRule extends PomRule {
    private static final List<String> LEGACY =
        List.of("sourceDirectory", "testSourceDirectory", "resources", "testResources");
    private static final Set<String> RESOURCE_CHILDREN =
        Set.of("directory", "filtering", "includes", "excludes", "targetPath");

    @Override
    public RuleInfo info() {
      return RuleInfo.of(
          "source-roots",
          RuleKind.MODERNIZATION,
          "Declare source and resource directories with <sources> instead of the deprecated"
              + " elements",
          "Model 4.1.0 deprecates sourceDirectory, testSourceDirectory, resources and testResources"
              + " in favour of <sources>. Maven 4 core translates <sources> into the source roots"
              + " and resources that Maven 3 style plugins read, so the compiler and resources"
              + " plugins behave as before. targetVersion is deliberately not used: only"
              + " maven-compiler-plugin 4.x reads it (see REPORT.md).",
          "https://maven.apache.org/whatsnewinmaven4.html (New way to declare source directories)",
          "https://issues.apache.org/jira/browse/MNG-8395",
          "Maven 4.0.0-rc-7 DefaultProjectBuilder and SourceHandlingContext",
          "Experiments with Maven 4.0.0-rc-7 (inheritance and default directories)");
    }

    @Override
    void detect(Project project, Pom pom, List<Finding> findings) {
      List<Element> legacy = legacy(pom);
      if (legacy.isEmpty() || pom.modelVersion().equals(LEGACY_MODEL_VERSION)) {
        return;
      }
      Optional<String> obstacle = obstacle(project, pom);
      if (obstacle.isPresent()) {
        String message =
            "Kept <"
                + legacy.get(0).name()
                + "> and related elements instead of converting to <sources>: "
                + obstacle.get();
        findings.add(Finding.note(pom, legacy.get(0), message));
      } else {
        findings.add(
            Finding.fix(
                pom, legacy.get(0), "Converted source and resource directories to <sources>"));
      }
    }

    private static List<Element> legacy(Pom pom) {
      Optional<Element> build = pom.root().child("build");
      return LEGACY.stream()
          .map(n -> build.flatMap(b -> b.child(n)))
          .flatMap(Optional::stream)
          .toList();
    }

    private static boolean configuresSources(Pom pom) {
      boolean inProfile =
          pom.profiles().stream()
              .anyMatch(p ->
                  p.find("build", "resources").isPresent()
                      || p.find("build", "testResources").isPresent());
      return !legacy(pom).isEmpty() || inProfile || pom.root().find("build", "sources").isPresent();
    }

    private static Optional<String> obstacle(Project project, Pom pom) {
      if (pom.root().find("build", "sources").isPresent()
          || pom.profiles().stream()
              .anyMatch(p ->
                  p.find("build", "resources").isPresent()
                      || p.find("build", "testResources").isPresent())) {
        return Optional.of("the POM mixes them with <sources> or with profile resources.");
      }
      if (!project.ancestryKnown(pom)) {
        return Optional.of(
            "the parent POM could not be read, so inherited source settings are unknown.");
      }
      boolean relatives =
          Stream.concat(project.ancestors(pom).stream(), project.descendantsOf(pom).stream())
              .anyMatch(SourceRootsRule::configuresSources);
      if (relatives) {
        return Optional.of(
            "a parent or child POM also configures sources, and <sources> are merged across POMs"
                + " where the old elements replaced each other.");
      }
      for (Element resource : resources(pom)) {
        boolean plain =
            resource.elements().stream().allMatch(e -> RESOURCE_CHILDREN.contains(e.name()));
        String filtering = resource.childText("filtering").orElse("false");
        if (!plain || !(filtering.equals("true") || filtering.equals("false"))) {
          return Optional.of("a resource uses settings that have no <source> equivalent.");
        }
      }
      return Optional.empty();
    }

    private static List<Element> resources(Pom pom) {
      List<Element> result = new ArrayList<>();
      pom.root().find("build", "resources").ifPresent(r -> result.addAll(r.elements("resource")));
      pom.root()
          .find("build", "testResources")
          .ifPresent(r -> result.addAll(r.elements("testResource")));
      return result;
    }

    @Override
    List<Change> fix(Project project, Pom pom, Finding finding) {
      List<Element> legacy = legacy(pom);
      List<Snippet> sources = new ArrayList<>();
      for (Element element : legacy) {
        switch (element.name()) {
          case "sourceDirectory" ->
              sources.add(Snippet.node("source", Snippet.leaf("directory", element.text())));
          case "testSourceDirectory" ->
              sources.add(
                  Snippet.node(
                      "source",
                      Snippet.leaf("scope", "test"),
                      Snippet.leaf("directory", element.text())));
          case "resources" ->
              element.elements("resource").forEach(r -> sources.add(resource(r, false)));
          default -> element.elements("testResource").forEach(r -> sources.add(resource(r, true)));
        }
      }
      List<Change> changes = new ArrayList<>();
      changes.add(pom.replace(legacy.get(0), Snippet.node("sources", sources)));
      legacy.stream().skip(1).forEach(e -> changes.add(pom.remove(e)));
      return changes;
    }

    private static Snippet resource(Element resource, boolean test) {
      List<Snippet> parts = new ArrayList<>();
      if (test) {
        parts.add(Snippet.leaf("scope", "test"));
      }
      parts.add(Snippet.leaf("lang", "resources"));
      String fallback = test ? "src/test/resources" : "src/main/resources";
      parts.add(
          Snippet.leaf(
              "directory",
              resource.childText("directory").filter(d -> !d.isEmpty()).orElse(fallback)));
      if (resource.childText("filtering").orElse("").equals("true")) {
        parts.add(Snippet.leaf("stringFiltering", "true"));
      }
      for (String list : List.of("includes", "excludes")) {
        String item = list.substring(0, list.length() - 1);
        List<Snippet> patterns =
            resource.child(list).map(l -> l.elements(item)).orElse(List.of()).stream()
                .map(p -> Snippet.leaf(item, p.text()))
                .toList();
        if (!patterns.isEmpty()) {
          parts.add(Snippet.node(list, patterns));
        }
      }
      resource
          .childText("targetPath")
          .filter(t -> !t.isEmpty())
          .ifPresent(t -> parts.add(Snippet.leaf("targetPath", t)));
      return Snippet.node("source", parts);
    }
  }

  /** Removes {@code <groupId>} and {@code <version>} that only repeat the parent's values. */
  static final class RedundantCoordinatesRule extends PomRule {
    @Override
    public RuleInfo info() {
      return RuleInfo.of(
          "redundant-child-coordinates",
          RuleKind.CLEANUP,
          "Remove a project's groupId/version when they repeat the parent's",
          "A project inherits groupId and version from its parent; repeating the same literal value"
              + " has no effect and has to be kept in sync by hand. Only textually identical values"
              + " are removed.",
          "https://maven.apache.org/pom.html#Inheritance",
          "mvnup InferenceStrategy.trimParentElementLimited");
    }

    @Override
    void detect(Project project, Pom pom, List<Finding> findings) {
      Optional<Element> parent = pom.parentElement();
      for (String name : List.of("groupId", "version")) {
        Optional<Element> own = pom.root().child(name);
        Optional<String> inherited =
            parent.flatMap(p -> p.childText(name)).filter(v -> !v.isEmpty());
        if (own.isPresent() && inherited.isPresent() && own.get().text().equals(inherited.get())) {
          findings.add(
              Finding.fix(pom, own.get(), "Removed <" + name + "> (same as the parent's)"));
        }
      }
    }

    @Override
    List<Change> fix(Project project, Pom pom, Finding finding) {
      return List.of(pom.remove(finding.element()));
    }
  }

  /**
   * Removes the version of dependencies on other subprojects of the same build.
   *
   * <p>Maven 4 fills in the missing version from the reactor ({@code
   * DefaultModelBuilder.inferDependencyVersion}) and writes the concrete version into the consumer
   * POM. The lookup uses the raw groupId and artifactId, and only covers the project's own {@code
   * <dependencies>} and {@code <dependencyManagement>}, so the rule is limited to exactly that.
   */
  static final class DependencyVersionInferenceRule extends PomRule {
    @Override
    public RuleInfo info() {
      return RuleInfo.of(
          "dependency-version-inference",
          RuleKind.MODERNIZATION,
          "Remove the version of dependencies on subprojects of the same build",
          "With model 4.1.0 Maven infers the version of a dependency that is built in the same"
              + " reactor. The version is removed only if it currently evaluates to exactly the"
              + " version Maven will infer, so the resolved dependency is the same. groupId is kept"
              + " on purpose (see REPORT.md).",
          "https://maven.apache.org/whatsnewinmaven4.html (Automatic versioning)",
          "Maven 4.0.0-rc-7 DefaultModelBuilder.transformFileToRaw / inferDependencyVersion",
          "Experiment with Maven 4.0.0-rc-7 (consumer POM contains the inferred version)");
    }

    @Override
    void detect(Project project, Pom pom, List<Finding> findings) {
      if (pom.modelVersion().equals(LEGACY_MODEL_VERSION)) {
        return;
      }
      List<Element> lists = new ArrayList<>();
      pom.root().child("dependencies").ifPresent(lists::add);
      pom.root().find("dependencyManagement", "dependencies").ifPresent(lists::add);
      for (Element list : lists) {
        for (Element dependency : list.elements("dependency")) {
          Optional<Element> version = dependency.child("version");
          if (version.isPresent() && inferable(project, pom, dependency, version.get().text())) {
            String key =
                dependency.childText("groupId").orElse("")
                    + ":"
                    + dependency.childText("artifactId").orElse("");
            findings.add(
                Finding.fix(
                    pom,
                    version.get(),
                    "Removed version of " + key + " (inferred from the subproject)"));
          }
        }
      }
    }

    private static boolean inferable(
        Project project, Pom pom, Element dependency, String declared) {
      String groupId = dependency.childText("groupId").orElse("");
      String artifactId = dependency.childText("artifactId").orElse("");
      boolean imported = dependency.childText("scope").orElse("").equals("import");
      if (groupId.isEmpty() || groupId.contains("${") || artifactId.contains("${") || imported) {
        return false;
      }
      Optional<Pom> target = project.pomFor(groupId, artifactId);
      if (target.isEmpty()
          || target.get() == pom
          || project.reactorRoot(target.get()) != project.reactorRoot(pom)) {
        return false;
      }
      Optional<String> inferred = project.version(target.get());
      if (inferred.isEmpty()) {
        return false;
      }
      if (declared.equals(inferred.get())) {
        return true;
      }
      Optional<String> now = project.interpolate(pom, declared);
      return now.isPresent() && now.equals(project.interpolate(pom, inferred.get()));
    }

    @Override
    List<Change> fix(Project project, Pom pom, Finding finding) {
      return List.of(pom.remove(finding.element()));
    }
  }

  /**
   * Shortens {@code <parent>} to what Maven 4 cannot infer.
   *
   * <p>Maven 4 reads groupId, artifactId and version of the parent from the POM at {@code
   * relativePath} (default {@code ..}) when they are missing ({@code DefaultModelBuilder}, "parent
   * inference"). The rule therefore requires that the file at that path is the parent.
   */
  static final class ParentInferenceRule extends PomRule {
    private static final Set<String> COORDINATES = Set.of("groupId", "artifactId", "version");
    private static final Set<String> DEFAULT_PATHS = Set.of("..", "../", "../pom.xml");

    @Override
    public RuleInfo info() {
      return RuleInfo.of(
          "parent-inference",
          RuleKind.MODERNIZATION,
          "Remove parent coordinates that Maven 4 infers from the parent POM on disk",
          "For a parent inside the project, Maven 4 takes groupId, artifactId and version from the"
              + " POM at relativePath, so the hard-coded parent version no longer has to be updated"
              + " in every subproject. Parents from a repository keep their full coordinates.",
          "https://maven.apache.org/whatsnewinmaven4.html (Parent inference)",
          "https://issues.apache.org/jira/browse/MNG-624",
          "Maven 4.0.0-rc-7 DefaultModelBuilder (doReadFileModel)",
          "Experiment with Maven 4.0.0-rc-7 (<parent/> builds and yields a complete consumer POM)");
    }

    @Override
    void detect(Project project, Pom pom, List<Finding> findings) {
      Optional<Element> parent = pom.parentElement();
      ParentLink link = project.parentOf(pom);
      boolean inferable = link.kind() == ParentKind.IN_PROJECT && link.viaRelativePath();
      if (parent.isEmpty() || !inferable || pom.modelVersion().equals(LEGACY_MODEL_VERSION)) {
        return;
      }
      if (!removable(parent.get()).isEmpty()) {
        findings.add(
            Finding.fix(
                pom,
                parent.get(),
                "Removed parent coordinates (inferred from the parent POM on disk)"));
      }
    }

    private static List<Element> removable(Element parent) {
      return parent.elements().stream()
          .filter(e ->
              COORDINATES.contains(e.name())
                  || (e.name().equals("relativePath") && DEFAULT_PATHS.contains(e.text())))
          .toList();
    }

    @Override
    List<Change> fix(Project project, Pom pom, Finding finding) {
      Element parent = finding.element();
      List<Element> removable = removable(parent);
      boolean nothingLeft =
          parent.children().stream()
              .allMatch(n -> removable.contains(n) || (n instanceof Text t && t.value().isBlank()));
      if (nothingLeft) {
        return List.of(new Edit(pom.path(), parent.start(), parent.end(), "<parent/>"));
      }
      return removable.stream().<Change>map(pom::remove).toList();
    }
  }

  /**
   * Removes a {@code <subprojects>} list that Maven 4 would discover on its own.
   *
   * <p>Opt-in ({@code --enable subprojects-discovery}); see the rationale.
   */
  static final class SubprojectsDiscoveryRule extends PomRule {
    @Override
    public RuleInfo info() {
      return RuleInfo.of(
              "subprojects-discovery",
              RuleKind.MODERNIZATION,
              "Remove a <subprojects> list that equals the subdirectories containing a POM"
                  + " (opt-in)",
              "Maven 4 discovers the subprojects of a pom-packaged project without a list. This is"
                  + " off by default because it is not behaviour preserving in general: discovery"
                  + " uses the file system's directory order (Files.list), so the reactor order of"
                  + " unrelated subprojects can change between machines, and any directory with a"
                  + " pom.xml that is added later silently joins the build.",
              "https://maven.apache.org/whatsnewinmaven4.html (Subprojects discovery)",
              "Maven 4.0.0-rc-7 DefaultModelBuilder (subprojects discovery)",
              "mvnup InferenceStrategy.applySubprojectsInference")
          .optIn();
    }

    @Override
    void detect(Project project, Pom pom, List<Finding> findings) {
      Optional<Element> list = pom.root().child("subprojects");
      boolean profileModules =
          pom.moduleEntries().size() != list.map(l -> l.elements("subproject").size()).orElse(0);
      if (list.isEmpty() || profileModules || !pom.packaging().equals("pom")) {
        return;
      }
      Set<String> declared =
          list.get().elements("subproject").stream().map(Element::text).collect(Collectors.toSet());
      if (declared.equals(project.surroundings().subdirectoriesWithPom(pom.directory()))) {
        findings.add(
            Finding.fix(
                pom, list.get(), "Removed <subprojects> (Maven 4 discovers the same subprojects)"));
      }
    }

    @Override
    List<Change> fix(Project project, Pom pom, Finding finding) {
      return List.of(pom.remove(finding.element()));
    }
  }

  /**
   * Gives pure bill-of-materials POMs the {@code bom} packaging.
   *
   * <p>Verified with Maven 4.0.0-rc-7: the installed consumer POM of a {@code bom} project has
   * packaging {@code pom}, no parent, and the managed dependencies with concrete versions.
   */
  static final class BomPackagingRule extends PomRule {
    private static final Set<String> BOM_ELEMENTS =
        Set.of(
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
            "scm",
            "issueManagement",
            "ciManagement",
            "distributionManagement",
            "properties",
            "dependencyManagement");

    @Override
    public RuleInfo info() {
      return RuleInfo.of(
          "bom-packaging",
          RuleKind.MODERNIZATION,
          "Use <packaging>bom</packaging> for POMs that only manage dependency versions",
          "Maven 4 has a dedicated packaging for BOMs and publishes a self-contained Maven 3"
              + " compatible consumer POM for it. The rule is limited to POMs that are certainly"
              + " nothing but a BOM: packaging pom, only dependencyManagement and descriptive"
              + " elements, no BOM imports, not a parent or aggregator, and no dependencyManagement"
              + " inherited from a parent (so the published content cannot change).",
          "https://maven.apache.org/whatsnewinmaven4.html (New packaging type: bom)",
          "https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html (Using BOM packaging)",
          "Experiment with Maven 4.0.0-rc-7 (installed consumer POM)");
    }

    @Override
    void detect(Project project, Pom pom, List<Finding> findings) {
      Optional<Element> packaging = pom.root().child("packaging");
      if (packaging.isPresent()
          && packaging.get().text().equals("pom")
          && isPureBom(project, pom)) {
        findings.add(
            Finding.fix(
                pom,
                packaging.get(),
                "Changed packaging pom to bom (the POM only manages dependencies)"));
      }
    }

    private static boolean isPureBom(Project project, Pom pom) {
      List<Element> managed =
          pom.root()
              .find("dependencyManagement", "dependencies")
              .map(d -> d.elements("dependency"))
              .orElse(List.of());
      boolean onlyBomElements =
          pom.root().elements().stream().allMatch(e -> BOM_ELEMENTS.contains(e.name()));
      boolean imports =
          managed.stream().anyMatch(d -> d.childText("scope").orElse("").equals("import"));
      List<Pom> ancestors = project.ancestors(pom);
      boolean cleanAncestry =
          project.ancestryKnown(pom)
              && ancestors.stream()
                  .allMatch(a ->
                      a.origin() == Origin.PROJECT
                          && a.root().child("dependencyManagement").isEmpty());
      return !pom.modelVersion().equals(LEGACY_MODEL_VERSION)
          && !managed.isEmpty()
          && onlyBomElements
          && !imports
          && cleanAncestry
          && project.childrenOf(pom).isEmpty();
    }

    @Override
    List<Change> fix(Project project, Pom pom, Finding finding) {
      return List.of(pom.setText(finding.element(), "bom"));
    }
  }

  /**
   * Removes flatten-maven-plugin where it only resolves CI-friendly versions.
   *
   * <p>Maven 4 writes a consumer POM with resolved versions itself.
   */
  static final class FlattenPluginRule implements Rule {
    private static final String FLATTEN = "org.codehaus.mojo:flatten-maven-plugin";
    private static final String CI_FRIENDLY_MODE = "resolveCiFriendliesOnly";
    private static final Set<String> NEUTRAL_SETTINGS = Set.of("flattenMode", "updatePomFile");
    private static final Set<String> CONTAINERS = Set.of("plugins", "pluginManagement", "build");

    @Override
    public RuleInfo info() {
      return RuleInfo.of(
          "flatten-plugin",
          RuleKind.CLEANUP,
          "Remove flatten-maven-plugin when it is only used for CI-friendly versions",
          "With Maven 3, ${revision}-style versions needed flatten-maven-plugin (flattenMode"
              + " resolveCiFriendliesOnly) so that installed and deployed POMs contain real"
              + " versions. Maven 4 resolves them in the consumer POM it generates. Other flatten"
              + " modes change more than versions and are only reported.",
          "https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html (CI-friendly variables"
              + " without flatten-maven-plugin)",
          "https://maven.apache.org/whatsnewinmaven4.html (Full support of CI-friendly variables,"
              + " Consumer POM)",
          "https://www.mojohaus.org/flatten-maven-plugin/flatten-mojo.html");
    }

    @Override
    public List<Finding> detect(Project project) {
      List<Finding> findings = new ArrayList<>();
      Set<String> modes = new TreeSet<>();
      boolean custom = false;
      for (Pom pom : project.poms()) {
        for (PluginDeclaration declaration : Poms.declarations(pom, FLATTEN)) {
          for (Element configuration : Poms.configurations(declaration.element())) {
            configuration.childText("flattenMode").ifPresent(modes::add);
            custom |=
                configuration.elements().stream()
                    .anyMatch(e -> !NEUTRAL_SETTINGS.contains(e.name()));
          }
        }
      }
      boolean onlyCiFriendly = modes.equals(Set.of(CI_FRIENDLY_MODE)) && !custom;
      for (Pom pom : project.poms()) {
        for (PluginDeclaration declaration : Poms.declarations(pom, FLATTEN)) {
          if (onlyCiFriendly) {
            String message =
                "Removed flatten-maven-plugin (Maven 4 resolves CI-friendly versions in the"
                    + " consumer POM)";
            findings.add(Finding.fix(pom, declaration.element(), message));
          } else {
            String message =
                "flatten-maven-plugin is used with mode "
                    + (modes.isEmpty() ? "(default)" : String.join("/", modes))
                    + ". Maven 4 generates consumer POMs itself (-Dmaven.consumer.pom.flatten=true"
                    + " flattens them); check whether the plugin is still needed.";
            findings.add(Finding.note(pom, declaration.element(), message));
          }
        }
      }
      return findings;
    }

    @Override
    public List<Change> apply(Project project, Finding finding) {
      Pom pom = project.pom(finding.file()).orElseThrow();
      return List.of(Poms.removeWithEmptyContainers(pom, finding.element(), CONTAINERS));
    }

    @Override
    public boolean explains(Difference difference) {
      return difference.key().equals(FLATTEN);
    }
  }

  /**
   * Reports constructs that were warnings in Maven 3 and are errors in Maven 4, but that cannot be
   * fixed without a decision by a human.
   */
  static final class StricterValidationRule extends PomRule {
    private static final Set<String> BOOLEANS = Set.of("true", "false");

    @Override
    public RuleInfo info() {
      return RuleInfo.of(
          "stricter-validation",
          RuleKind.ADVISORY,
          "Report Maven 3 warnings that Maven 4 turns into errors and that need a manual decision",
          "Maven 4 validates with the strict level: duplicate profile ids, duplicate repository"
              + " ids, the reserved repository id 'local', plugin versions RELEASE/LATEST and"
              + " non-boolean values in boolean elements now fail the build. Which duplicate to"
              + " keep, or which version to pin, cannot be decided automatically.",
          "Maven 4.0.0-rc-7 DefaultModelValidator (checks with severity errOn30 / errOn31)",
          "Experiment with Maven 4.0.0-rc-7 (repository id 'local')");
    }

    @Override
    void detect(Project project, Pom pom, List<Finding> findings) {
      duplicates(pom, pom.profiles(), "profile id", findings);
      for (Element base : pom.modelBases()) {
        for (String list : List.of("repositories", "pluginRepositories")) {
          List<Element> repositories = base.child(list).map(Element::elements).orElse(List.of());
          duplicates(pom, repositories, "repository id", findings);
          repositories.stream()
              .filter(r -> r.childText("id").orElse("").equals("local"))
              .forEach(r ->
                  findings.add(
                      Finding.note(
                          pom,
                          r,
                          "Repository id 'local' is reserved; Maven 4 fails on it. Rename the"
                              + " repository.")));
        }
      }
      for (PluginDeclaration declaration : pom.plugins()) {
        String version = declaration.version().map(Element::text).orElse("");
        if (version.equals("RELEASE") || version.equals("LATEST")) {
          String message =
              "Plugin "
                  + declaration.key()
                  + " uses version "
                  + version
                  + ", which Maven 4 rejects. Pin a version.";
          findings.add(Finding.note(pom, declaration.element(), message));
        }
      }
      pom.root()
          .descendants()
          .filter(
              e -> Set.of("inherited", "extensions", "optional", "filtering").contains(e.name()))
          .filter(e ->
              e.elements().isEmpty() && !e.text().contains("${") && !BOOLEANS.contains(e.text()))
          .filter(e ->
              e.parent()
                  .map(p -> !p.name().equals("build") && !p.name().equals("configuration"))
                  .orElse(true))
          .forEach(e ->
              findings.add(
                  Finding.note(
                      pom,
                      e,
                      "<"
                          + e.name()
                          + "> must be true or false for Maven 4, found '"
                          + e.text()
                          + "'.")));
    }

    private static void duplicates(
        Pom pom, List<Element> elements, String what, List<Finding> findings) {
      Set<String> seen = new HashSet<>();
      for (Element element : elements) {
        String id = element.childText("id").orElse("");
        if (!id.isEmpty() && !seen.add(id)) {
          findings.add(
              Finding.note(
                  pom,
                  element,
                  "Duplicate "
                      + what
                      + " '"
                      + id
                      + "': Maven 4 fails on it. Remove or rename one."));
        }
      }
    }

    @Override
    List<Change> fix(Project project, Pom pom, Finding finding) {
      return List.of();
    }
  }

  /**
   * Reports version pins in files the script must not edit: CI workflows, Dockerfiles, tool version
   * files.
   */
  static final class OutOfScopePinsRule implements Rule {
    private static final Pattern MAVEN_3 =
        Pattern.compile(
            "(?i)(?:maven[-_ ]?version|maven[:=@"
                + " \"'-]+v?|apache-maven-)\\s*[:=]?\\s*[\"']?(3(?:\\.\\d+){0,2})\\b");
    private static final List<Pattern> JAVA =
        List.of(
            Pattern.compile("(?i)java-version\\s*:\\s*[\\[\"' ]*(?:1\\.)?(\\d+)"),
            Pattern.compile(
                "(?i)(?:eclipse-temurin|amazoncorretto|openjdk|temurin|zulu|jdk|jre)"
                    + "[-:_]?(?:1\\.)?(\\d+)\\b"),
            Pattern.compile("(?i)JAVA_VERSION\\s*[:= \"']+(?:1\\.)?(\\d+)"),
            Pattern.compile("(?i)^java[= ]+(?:[a-z]+-)?(?:1\\.)?(\\d+)"));

    @Override
    public RuleInfo info() {
      return RuleInfo.of(
          "out-of-scope-pins",
          RuleKind.ADVISORY,
          "Report Maven 3 and old Java versions pinned in CI files, Dockerfiles and tool version"
              + " files",
          "The script only edits POMs, .mvn and the wrapper. Other files that select the Maven or"
              + " Java version (CI workflows, Dockerfiles, .sdkmanrc, .tool-versions,"
              + " .java-version, Jenkinsfile) are read and every line that pins Maven 3 or a Java"
              + " version below the minimum build JDK is reported.",
          "https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html (Upgrade build"
              + " environment)");
    }

    @Override
    public List<Finding> detect(Project project) {
      int jdk = JavaRequirement.of(project).minimum();
      List<Finding> findings = new ArrayList<>();
      for (Map.Entry<String, String> file : project.surroundings().contextFiles().entrySet()) {
        int number = 0;
        for (String line : file.getValue().lines().toList()) {
          number++;
          Matcher maven = MAVEN_3.matcher(line);
          if (maven.find()) {
            String message =
                "Pins Maven "
                    + maven.group(1)
                    + "; the project now needs Maven "
                    + TARGET_MAVEN_VERSION
                    + ": "
                    + line.trim();
            findings.add(Finding.noteAt(file.getKey(), number, message));
          }
          for (Pattern pattern : JAVA) {
            Matcher java = pattern.matcher(line);
            if (java.find()
                && Integer.parseInt(java.group(1)) < jdk
                && Integer.parseInt(java.group(1)) >= 5) {
              String message =
                  "Pins Java "
                      + java.group(1)
                      + "; the build now needs JDK "
                      + jdk
                      + " or newer: "
                      + line.trim();
              findings.add(Finding.noteAt(file.getKey(), number, message));
              break;
            }
          }
        }
      }
      return findings;
    }

    @Override
    public List<Change> apply(Project project, Finding finding) {
      return List.of();
    }
  }

  /** Reports POMs that were read but deliberately not migrated. */
  static final class UnmigratedPomsRule implements Rule {
    private static final int LISTED = 5;

    @Override
    public RuleInfo info() {
      return RuleInfo.of(
          "unmigrated-poms",
          RuleKind.ADVISORY,
          "Report POMs that are outside the scope of this run",
          "Parent POMs outside the project directory must not be written, and pom.xml files below"
              + " src/ or target/ that no build refers to are test fixtures, templates or build"
              + " output. Both are left alone and listed so that nothing is skipped silently.",
          "Task scope definition (README.md, Scope)");
    }

    @Override
    public List<Finding> detect(Project project) {
      List<Finding> findings = new ArrayList<>();
      for (Pom pom : project.poms()) {
        ParentLink link = project.parentOf(pom);
        if (link.kind() == ParentKind.OUTSIDE) {
          String message =
              "The parent POM "
                  + link.pom().orElseThrow().path()
                  + " is outside the project directory. It was read"
                  + " but not changed; migrate it with a separate run on its own project.";
          findings.add(Finding.note(pom, pom.parentElement().orElseThrow(), message));
        }
      }
      List<String> unmanaged =
          new ArrayList<>(new TreeSet<>(project.surroundings().unmanagedPoms()));
      if (!unmanaged.isEmpty()) {
        String listed = String.join(", ", unmanaged.subList(0, Math.min(LISTED, unmanaged.size())));
        String more =
            unmanaged.size() > LISTED ? " and " + (unmanaged.size() - LISTED) + " more" : "";
        String message =
            unmanaged.size()
                + " pom.xml file(s) are not part of the build (test fixtures, templates or build"
                + " output) and were not migrated: "
                + listed
                + more;
        findings.add(Finding.noteAt(unmanaged.get(0), 0, message));
      }
      return findings;
    }

    @Override
    public List<Change> apply(Project project, Finding finding) {
      return List.of();
    }
  }

  // Section 8: RULE REGISTRY

  /**
   * The one place that decides which rules exist and in which order they run.
   *
   * <p>Order matters in three places: fixes that keep a Maven 3 POM valid run before the model is
   * upgraded; {@code model-version} runs before the rules that need model 4.1.0; and rules that
   * read parent coordinates ({@code redundant-child-coordinates}, {@code
   * dependency-version-inference}) run before {@code parent-inference} removes them.
   */
  static final class RuleRegistry {
    private RuleRegistry() {}

    /**
     * Returns every rule in execution order.
     *
     * @return all rules, including opt-in rules
     */
    static List<Rule> all() {
      return List.of(
          // Required: without these the project fails or warns under the target Maven version.
          new DeprecatedExpressionsRule(),
          new CombineAttributesRule(),
          new DuplicateDependenciesRule(),
          new DuplicatePluginsRule(),
          new ParentRelativePathRule(),
          new RepositoryUrlExpressionsRule(),
          new HttpsRepositoriesRule(),
          new PluginUpgradeRule(),
          new CoreExtensionsRule(),
          new ResourceFilteringRule(),
          new AntrunNashornRule(),
          new AutomaticModuleNameRule(),
          new RemovedJvmOptionsRule(),
          new MavenConfigRule(),
          new WrapperRule(),
          new EnforcerMavenVersionRule(),
          new CompilerLevelRule(),
          new EnforcerJavaVersionRule(),
          // Modernisation: Maven 4 features, all based on model 4.1.0.
          new ModelVersionRule(),
          new RootAttributeRule(),
          new SubprojectsRule(),
          new LifecyclePhasesRule(),
          new SourceRootsRule(),
          new RedundantCoordinatesRule(),
          new DependencyVersionInferenceRule(),
          new ParentInferenceRule(),
          new SubprojectsDiscoveryRule(),
          new BomPackagingRule(),
          new FlattenPluginRule(),
          // Advisory: detected, manual fix required.
          new StricterValidationRule(),
          new OutOfScopePinsRule(),
          new UnmigratedPomsRule());
    }

    /**
     * Returns the rules that run for the given options.
     *
     * @param skipped ids given with {@code --skip}
     * @param enabled ids given with {@code --enable}
     * @return the active rules in execution order
     * @throws UsageException if an id does not name a rule
     */
    static List<Rule> active(Set<String> skipped, Set<String> enabled) {
      Set<String> known = all().stream().map(r -> r.info().id()).collect(Collectors.toSet());
      for (String id : Stream.concat(skipped.stream(), enabled.stream()).toList()) {
        if (!known.contains(id)) {
          throw new UsageException(
              "Unknown rule id '" + id + "'; use --list-rules to see all rules.");
        }
      }
      return all().stream()
          .filter(r -> !skipped.contains(r.info().id()))
          .filter(r -> r.info().enabledByDefault() || enabled.contains(r.info().id()))
          .toList();
    }
  }

  // Section 9: Verification (--verify)

  /**
   * One difference between the effective POM before and after the migration.
   *
   * @param project {@code groupId:artifactId} of the project the difference is in
   * @param category {@code dependency}, {@code managedDependency}, {@code plugin}, {@code
   *     managedPlugin}, {@code repository}, {@code pluginRepository} or {@code property}
   * @param key identifies the entry inside the category, for example a plugin key
   * @param before canonical value before, empty if the entry did not exist
   * @param after canonical value after, empty if the entry no longer exists
   */
  record Difference(String project, String category, String key, String before, String after) {}

  /**
   * A difference together with what explains it.
   *
   * @param difference the difference
   * @param explanation the id of the rule that caused it, or a description of the Maven 4 change
   */
  record ExplainedDifference(Difference difference, String explanation) {}

  /**
   * Outcome of {@code --verify}.
   *
   * @param skipped why verification could not run, empty if it ran
   * @param problems Maven failures, in plain text
   * @param expected differences explained by applied rules or by Maven 4 itself
   * @param unexpected differences nothing explains; these are warnings
   */
  record VerifyResult(
      Optional<String> skipped,
      List<String> problems,
      List<ExplainedDifference> expected,
      List<Difference> unexpected) {

    /**
     * Tells whether the verification found something the user has to look at.
     *
     * @return true if Maven failed or an unexplained difference exists
     */
    boolean failed() {
      return skipped.isEmpty() && (!problems.isEmpty() || !unexpected.isEmpty());
    }

    /**
     * Creates the outcome of a verification that could not run.
     *
     * @param reason why it could not run
     * @return the outcome
     */
    static VerifyResult skipped(String reason) {
      return new VerifyResult(Optional.of(reason), List.of(), List.of(), List.of());
    }
  }

  /** Pure comparison of two effective POMs. */
  static final class EffectivePoms {
    private static final Pattern XML_START =
        Pattern.compile("(?m)^\\s*(<\\?xml|<projects|<project[ >])");
    private static final Pattern VERSION_ENTRY = Pattern.compile("version=[^,}]+");

    private EffectivePoms() {}

    /**
     * Cuts the effective POM XML out of the console output of {@code help:effective-pom}.
     *
     * @param output complete console output of Maven
     * @return the XML document, empty if the output contains none
     */
    static Optional<String> extract(String output) {
      Matcher start = XML_START.matcher(output);
      int end =
          Math.max(output.lastIndexOf("</projects>") + 11, output.lastIndexOf("</project>") + 10);
      if (!start.find() || end < 11 || end <= start.start()) {
        return Optional.empty();
      }
      return Optional.of(output.substring(start.start(1), end));
    }

    /**
     * Turns an effective POM document into comparable entries.
     *
     * @param xml the effective POM, with one {@code <project>} or a {@code <projects>} list
     * @return for each project ({@code groupId:artifactId}) its entries, keyed by {@code
     *     category|key}
     */
    static Map<String, Map<String, String>> entries(String xml) {
      Element root = XmlDocument.parse(xml).root();
      List<Element> projects =
          root.name().equals("projects") ? root.elements("project") : List.of(root);
      Map<String, Map<String, String>> result = new TreeMap<>();
      for (Element project : projects) {
        String id =
            project.childText("groupId").orElse("")
                + ":"
                + project.childText("artifactId").orElse("");
        result.put(id, projectEntries(project));
      }
      return result;
    }

    private static Map<String, String> projectEntries(Element project) {
      Map<String, String> entries = new TreeMap<>();
      add(entries, "dependency", project.find("dependencies"), EffectivePoms::dependencyKey);
      add(
          entries,
          "managedDependency",
          project.find("dependencyManagement", "dependencies"),
          EffectivePoms::dependencyKey);
      add(entries, "plugin", project.find("build", "plugins"), EffectivePoms::pluginKey);
      add(
          entries,
          "managedPlugin",
          project.find("build", "pluginManagement", "plugins"),
          EffectivePoms::pluginKey);
      add(entries, "repository", project.find("repositories"), e -> e.childText("id").orElse(""));
      add(
          entries,
          "pluginRepository",
          project.find("pluginRepositories"),
          e -> e.childText("id").orElse(""));
      add(entries, "property", project.find("properties"), Element::name);
      return entries;
    }

    private static void add(
        Map<String, String> entries,
        String category,
        Optional<Element> container,
        Function<Element, String> key) {
      for (Element element : container.map(Element::elements).orElse(List.of())) {
        entries.put(category + "|" + key.apply(element), canonical(element));
      }
    }

    private static String dependencyKey(Element dependency) {
      return dependency.childText("groupId").orElse("")
          + ":"
          + dependency.childText("artifactId").orElse("")
          + ":"
          + dependency.childText("type").orElse("jar")
          + dependency.childText("classifier").map(c -> ":" + c).orElse("");
    }

    private static String pluginKey(Element plugin) {
      return plugin.childText("groupId").orElse(DEFAULT_PLUGIN_GROUP)
          + ":"
          + plugin.childText("artifactId").orElse("");
    }

    private static String canonical(Element element) {
      if (element.elements().isEmpty()) {
        return element.text();
      }
      return element.elements().stream()
          .map(e -> e.name() + "=" + canonical(e))
          .collect(Collectors.joining(", ", "{", "}"));
    }

    /**
     * Compares the entries of two effective POMs.
     *
     * @param before entries before the migration
     * @param after entries after the migration
     * @return every added, removed or changed entry
     */
    static List<Difference> compare(
        Map<String, Map<String, String>> before, Map<String, Map<String, String>> after) {
      List<Difference> differences = new ArrayList<>();
      Set<String> projects = new TreeSet<>(before.keySet());
      projects.addAll(after.keySet());
      for (String project : projects) {
        Map<String, String> left = before.getOrDefault(project, Map.of());
        Map<String, String> right = after.getOrDefault(project, Map.of());
        Set<String> keys = new TreeSet<>(left.keySet());
        keys.addAll(right.keySet());
        for (String key : keys) {
          String old = left.getOrDefault(key, "");
          String now = right.getOrDefault(key, "");
          if (!old.equals(now)) {
            String[] parts = key.split("\\|", 2);
            differences.add(new Difference(project, parts[0], parts[1], old, now));
          }
        }
      }
      return differences;
    }

    /**
     * Tells whether a difference is caused by Maven 4 itself rather than by an edit.
     *
     * <p>Observed by comparing {@code help:effective-pom} of Maven 3.9.16 and 4.0.0-rc-7 on an
     * unchanged project: Maven 4 binds newer default versions of the lifecycle plugins, its super
     * POM no longer manages the versions of non-lifecycle plugins, Maven Central is no longer
     * listed, and three {@code project.*} properties get explicit defaults.
     *
     * @param difference a difference between the effective POMs
     * @return what in Maven 4 explains the difference, empty if nothing does
     */
    static Optional<String> explainedByMaven(Difference difference) {
      boolean defaultGroup = difference.key().startsWith(DEFAULT_PLUGIN_GROUP + ":");
      String artifactId = difference.key().substring(difference.key().indexOf(':') + 1);
      String defaultVersion = MAVEN_DEFAULT_PLUGIN_VERSIONS.get(artifactId);
      if (difference.category().equals("plugin") && defaultGroup && defaultVersion != null) {
        String now = "version=" + defaultVersion;
        Matcher was = VERSION_ENTRY.matcher(difference.before());
        if (difference.after().contains(now) && was.find() && !was.group().equals(now)) {
          return Optional.of("Maven 4 default lifecycle plugin version");
        }
      }
      if (difference.category().endsWith("epository")
          && difference.before().contains("file:")
          && difference.after().contains("file:")) {
        return Optional.of(
            "Maven 4 resolves ${basedir} in an inherited repository URL against the declaring POM");
      }
      if (difference.category().equals("managedPlugin")
          && defaultGroup
          && difference.after().isEmpty()) {
        return Optional.of("Maven 4 super POM no longer manages this plugin version");
      }
      if (difference.category().endsWith("epository") && difference.key().equals("central")) {
        return Optional.of("Maven 4 does not list Maven Central in the effective POM");
      }
      boolean defaultedProperty =
          difference.category().equals("property")
              && difference.before().isEmpty()
              && Set.of(
                      "project.build.outputTimestamp",
                      "project.build.sourceEncoding",
                      "project.reporting.outputEncoding")
                  .contains(difference.key());
      return defaultedProperty ? Optional.of("Maven 4 super POM default") : Optional.empty();
    }
  }

  /** Runs Maven before and after the migration and classifies the effective POM differences. */
  static final class Verifier {
    private static final String EFFECTIVE_POM =
        "org.apache.maven.plugins:maven-help-plugin:3.5.1:effective-pom";
    private static final Pattern MAVEN_VERSION = Pattern.compile("Apache Maven (\\d+)\\.");

    private final Path projectDir;
    private final Options options;
    private final ProcessRunner processes;
    private final PrintStream progress;
    private final List<Rule> rules;

    /**
     * Creates the verifier.
     *
     * @param projectDir the project directory
     * @param options command line options (Maven commands)
     * @param processes runner for Maven
     * @param progress stream for progress messages
     * @param rules the active rules, asked to explain differences
     */
    Verifier(
        Path projectDir,
        Options options,
        ProcessRunner processes,
        PrintStream progress,
        List<Rule> rules) {
      this.projectDir = projectDir;
      this.options = options;
      this.processes = processes;
      this.progress = progress;
      this.rules = rules;
    }

    /**
     * Verifies a migration.
     *
     * @param result the computed migration
     * @param write writes the migrated files; called exactly once, after the "before" state was
     *     captured (or immediately if verification has to be skipped)
     * @return the verification outcome
     */
    VerifyResult verify(MigrationResult result, Runnable write) {
      List<String> attempts = new ArrayList<>();
      Optional<List<String>> maven3 =
          locate(3, options.maven3Command(), List.of(List.of("mvn"), wrapper()), attempts);
      if (maven3.isEmpty()) {
        write.run();
        return VerifyResult.skipped(
            "no working Maven 3 found (--mvn3, mvn on the PATH, project wrapper)."
                + describe(attempts));
      }
      List<String> problems = new ArrayList<>();
      progress.println("verify: running Maven 3 on the original project ...");
      Optional<String> before = capture(maven3.get(), "Maven 3, before", problems);
      write.run();
      return compareWithMigrated(result, before, problems);
    }

    private VerifyResult compareWithMigrated(
        MigrationResult result, Optional<String> before, List<String> problems) {
      List<String> attempts = new ArrayList<>();
      Optional<List<String>> maven4 =
          locate(4, options.maven4Command(), List.of(wrapper(), List.of("mvn")), attempts);
      if (maven4.isEmpty()) {
        return VerifyResult.skipped(
            "no working Maven 4 found (--mvn4, migrated wrapper, mvn on the PATH)."
                + describe(attempts));
      }
      progress.println("verify: running Maven 4 on the migrated project ...");
      Optional<String> after = capture(maven4.get(), "Maven 4, after", problems);
      if (before.isEmpty() || after.isEmpty()) {
        return new VerifyResult(Optional.empty(), problems, List.of(), List.of());
      }
      List<Difference> differences =
          EffectivePoms.compare(
              EffectivePoms.entries(before.get()), EffectivePoms.entries(after.get()));
      return classify(result, differences, problems);
    }

    private VerifyResult classify(
        MigrationResult result, List<Difference> differences, List<String> problems) {
      List<ExplainedDifference> expected = new ArrayList<>();
      List<Difference> unexpected = new ArrayList<>();
      Set<String> applied = result.appliedRules();
      Set<String> edited = editedProperties(result);
      for (Difference difference : differences) {
        boolean editedProperty =
            difference.category().equals("property") && edited.contains(difference.key());
        Optional<String> explanation =
            EffectivePoms.explainedByMaven(difference)
                .or(() ->
                    Optional.of("property edited by the migration, see the change log")
                        .filter(e -> editedProperty))
                .or(() ->
                    rules.stream()
                        .filter(r -> applied.contains(r.info().id()) && r.explains(difference))
                        .map(r -> "rule " + r.info().id())
                        .findFirst());
        if (explanation.isPresent()) {
          expected.add(new ExplainedDifference(difference, explanation.get()));
        } else {
          unexpected.add(difference);
        }
      }
      return new VerifyResult(Optional.empty(), problems, expected, unexpected);
    }

    /** Returns the names of the POM properties whose definition the migration changed. */
    private static Set<String> editedProperties(MigrationResult result) {
      Set<String> edited = new HashSet<>();
      for (Pom after : result.after().poms()) {
        Map<String, String> before =
            result.before().pom(after.path()).map(Pom::properties).orElse(Map.of());
        after
            .properties()
            .forEach((name, value) -> {
              if (!value.equals(before.get(name))) {
                edited.add(name);
              }
            });
      }
      return edited;
    }

    private List<String> wrapper() {
      boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
      Path script = projectDir.resolve(windows ? "mvnw.cmd" : "mvnw");
      if (!Files.isRegularFile(script)) {
        return List.of();
      }
      return windows ? List.of(script.toString()) : List.of("sh", script.toString());
    }

    private Optional<List<String>> locate(
        int major,
        Optional<String> explicit,
        List<List<String>> candidates,
        List<String> attempts) {
      List<List<String>> commands =
          explicit.map(c -> List.of(List.of(c.trim().split("\\s+")))).orElse(candidates);
      for (List<String> command : commands) {
        if (command.isEmpty()) {
          continue;
        }
        List<String> probe = new ArrayList<>(command);
        probe.add("-v");
        String output = processes.run(probe, projectDir).output();
        Matcher version = MAVEN_VERSION.matcher(output);
        if (version.find() && Integer.parseInt(version.group(1)) == major) {
          return Optional.of(command);
        }
        String firstLine =
            output.lines().filter(l -> !l.isBlank()).findFirst().orElse("(no output)");
        attempts.add(command.get(0) + " -v: " + firstLine.trim());
      }
      return Optional.empty();
    }

    private static String describe(List<String> attempts) {
      return attempts.isEmpty() ? "" : " Tried: " + String.join(" | ", attempts);
    }

    private Optional<String> capture(List<String> maven, String label, List<String> problems) {
      ProcessResult validate = processes.run(command(maven, "validate"), projectDir);
      if (validate.exitCode() != 0) {
        problems.add(
            label
                + ": 'validate' failed:"
                + System.lineSeparator()
                + errorLines(validate.output()));
        return Optional.empty();
      }
      ProcessResult effective = processes.run(command(maven, EFFECTIVE_POM), projectDir);
      Optional<String> xml =
          effective.exitCode() == 0 ? EffectivePoms.extract(effective.output()) : Optional.empty();
      if (xml.isEmpty()) {
        problems.add(
            label
                + ": 'help:effective-pom' failed:"
                + System.lineSeparator()
                + errorLines(effective.output()));
      }
      return xml;
    }

    private static List<String> command(List<String> maven, String goal) {
      List<String> command = new ArrayList<>(maven);
      command.addAll(List.of("-B", "-ntp", goal));
      return command;
    }

    private static String errorLines(String output) {
      List<String> errors =
          output.lines().filter(l -> l.contains("ERROR") || l.contains("FATAL")).limit(15).toList();
      List<String> shown = errors.isEmpty() ? output.lines().limit(15).toList() : errors;
      return shown.stream()
          .map(l -> "    " + l)
          .collect(Collectors.joining(System.lineSeparator()));
    }
  }

  // Section 10: Reporting

  /**
   * Everything the final report shows.
   *
   * @param projectDir absolute project directory
   * @param dryRun whether nothing was written
   * @param result the migration outcome
   * @param verification outcome of --verify, empty if it was not requested
   * @param diffs unified diff per changed file, filled for dry runs
   */
  record Report(
      String projectDir,
      boolean dryRun,
      MigrationResult result,
      Optional<VerifyResult> verification,
      Map<String, String> diffs) {

    /**
     * Assembles the report.
     *
     * @param projectDir the project directory
     * @param options command line options
     * @param result the migration outcome
     * @param verification outcome of --verify
     * @return the report
     */
    static Report of(
        Path projectDir,
        Options options,
        MigrationResult result,
        Optional<VerifyResult> verification) {
      Map<String, String> diffs = new LinkedHashMap<>();
      if (options.dryRun()) {
        for (String file : result.changedFiles()) {
          String before = result.before().file(file).map(TextFile::text).orElse("");
          String after = result.after().file(file).map(TextFile::text).orElseThrow();
          diffs.put(file, UnifiedDiff.of(file, before, after));
        }
      }
      return new Report(projectDir.toString(), options.dryRun(), result, verification, diffs);
    }
  }

  /** Minimal unified diff (three lines of context) for the dry run. */
  static final class UnifiedDiff {
    private static final int CONTEXT = 3;
    private static final long MAX_CELLS = 4_000_000L;

    private UnifiedDiff() {}

    /**
     * Creates a unified diff of two texts.
     *
     * @param file file name for the header
     * @param before old content
     * @param after new content
     * @return the diff in unified format, empty if the texts are equal
     */
    static String of(String file, String before, String after) {
      List<String> a = before.isEmpty() ? List.of() : Arrays.asList(before.split("\\r?\\n", -1));
      List<String> b = after.isEmpty() ? List.of() : Arrays.asList(after.split("\\r?\\n", -1));
      List<String> ops = operations(a, b);
      StringBuilder out = new StringBuilder("--- a/" + file + "\n+++ b/" + file + "\n");
      int index = 0;
      int lineA = 1;
      int lineB = 1;
      boolean any = false;
      while (index < ops.size()) {
        if (ops.get(index).charAt(0) == ' ') {
          index++;
          lineA++;
          lineB++;
          continue;
        }
        int start = Math.max(0, index - CONTEXT);
        int end = hunkEnd(ops, index);
        int startA = lineA - (index - start);
        int startB = lineB - (index - start);
        long countA = ops.subList(start, end).stream().filter(o -> o.charAt(0) != '+').count();
        long countB = ops.subList(start, end).stream().filter(o -> o.charAt(0) != '-').count();
        out.append("@@ -")
            .append(startA)
            .append(',')
            .append(countA)
            .append(" +")
            .append(startB)
            .append(',')
            .append(countB)
            .append(" @@\n");
        for (String op : ops.subList(start, end)) {
          out.append(op).append('\n');
        }
        for (String op : ops.subList(index, end)) {
          lineA += op.charAt(0) != '+' ? 1 : 0;
          lineB += op.charAt(0) != '-' ? 1 : 0;
        }
        index = end;
        any = true;
      }
      return any ? out.toString() : "";
    }

    private static int hunkEnd(List<String> ops, int firstChange) {
      int end = firstChange;
      int unchanged = 0;
      for (int i = firstChange; i < ops.size() && unchanged <= 2 * CONTEXT; i++) {
        if (ops.get(i).charAt(0) == ' ') {
          unchanged++;
        } else {
          unchanged = 0;
          end = i + 1;
        }
      }
      return Math.min(ops.size(), end + CONTEXT);
    }

    private static List<String> operations(List<String> a, List<String> b) {
      int prefix = 0;
      while (prefix < a.size() && prefix < b.size() && a.get(prefix).equals(b.get(prefix))) {
        prefix++;
      }
      int suffix = 0;
      while (suffix < a.size() - prefix
          && suffix < b.size() - prefix
          && a.get(a.size() - 1 - suffix).equals(b.get(b.size() - 1 - suffix))) {
        suffix++;
      }
      List<String> ops = new ArrayList<>();
      a.subList(0, prefix).forEach(l -> ops.add(" " + l));
      ops.addAll(
          middle(a.subList(prefix, a.size() - suffix), b.subList(prefix, b.size() - suffix)));
      a.subList(a.size() - suffix, a.size()).forEach(l -> ops.add(" " + l));
      return ops;
    }

    private static List<String> middle(List<String> a, List<String> b) {
      List<String> ops = new ArrayList<>();
      if ((long) a.size() * b.size() > MAX_CELLS) {
        a.forEach(l -> ops.add("-" + l));
        b.forEach(l -> ops.add("+" + l));
        return ops;
      }
      int[][] lcs = new int[a.size() + 1][b.size() + 1];
      for (int i = a.size() - 1; i >= 0; i--) {
        for (int j = b.size() - 1; j >= 0; j--) {
          lcs[i][j] =
              a.get(i).equals(b.get(j))
                  ? lcs[i + 1][j + 1] + 1
                  : Math.max(lcs[i + 1][j], lcs[i][j + 1]);
        }
      }
      int i = 0;
      int j = 0;
      while (i < a.size() || j < b.size()) {
        if (i < a.size() && j < b.size() && a.get(i).equals(b.get(j))) {
          ops.add(" " + a.get(i));
          i++;
          j++;
        } else if (i < a.size() && (j == b.size() || lcs[i + 1][j] >= lcs[i][j + 1])) {
          ops.add("-" + a.get(i++));
        } else {
          ops.add("+" + b.get(j++));
        }
      }
      return ops;
    }
  }

  /** Renders reports; pure string building. */
  static final class Reports {
    private static final String NL = System.lineSeparator();

    private Reports() {}

    /**
     * Renders the human readable report.
     *
     * @param report the report
     * @return the text
     */
    static String text(Report report) {
      MigrationResult result = report.result();
      StringBuilder out = new StringBuilder();
      out.append("Maven 3 -> Maven 4 migration, target: Apache Maven ")
          .append(TARGET_MAVEN_VERSION)
          .append(NL);
      out.append("Project: ").append(report.projectDir()).append(NL);
      out.append("Mode:    ")
          .append(report.dryRun() ? "dry run (nothing is written)" : "apply")
          .append(NL);
      report.diffs().values().forEach(d -> out.append(NL).append(d));
      out.append(NL).append("Changes (").append(result.changes().size()).append("):").append(NL);
      result.changes().forEach(c -> out.append("  ").append(line(c)).append(NL));
      out.append(NL)
          .append("Manual follow-ups (")
          .append(result.followUps().size())
          .append("):")
          .append(NL);
      result.followUps().forEach(c -> out.append("  ").append(line(c)).append(NL));
      out.append(NL)
          .append("Why (rule: purpose; full rationale and sources: --list-rules):")
          .append(NL);
      reportedRules(result)
          .forEach(r -> out.append("  ").append(r.id()).append(": ").append(r.title()).append(NL));
      out.append(NL).append(java(result.java()));
      report.verification().ifPresent(v -> out.append(NL).append(verification(v)));
      out.append(NL).append("Summary: ").append(result.changes().size()).append(" change(s) in ");
      out.append(result.changedFiles().size())
          .append(" file(s), ")
          .append(result.followUps().size());
      out.append(" manual follow-up(s), minimum build JDK ")
          .append(result.java().minimum())
          .append(".");
      out.append(report.dryRun() ? " Nothing was written (dry run)." : "").append(NL);
      return out.toString();
    }

    /** Returns the descriptions of the rules that appear in the change log or the follow-ups. */
    private static List<RuleInfo> reportedRules(MigrationResult result) {
      Set<String> ids = new HashSet<>();
      result.changes().forEach(c -> ids.add(c.ruleId()));
      result.followUps().forEach(c -> ids.add(c.ruleId()));
      return RuleRegistry.all().stream().map(Rule::info).filter(i -> ids.contains(i.id())).toList();
    }

    private static Map<String, Object> ruleJson(RuleInfo info) {
      Map<String, Object> map = new LinkedHashMap<>();
      map.put("id", info.id());
      map.put("kind", info.kind().name());
      map.put("title", info.title());
      map.put("rationale", info.rationale());
      map.put("sources", info.sources());
      return map;
    }

    private static String line(LogEntry entry) {
      String position = entry.line() > 0 ? entry.file() + ":" + entry.line() : entry.file();
      return position + "  [" + entry.ruleId() + "] " + entry.message();
    }

    private static String java(JavaRequirement java) {
      StringBuilder out = new StringBuilder("Java:" + NL);
      out.append("  Minimum JDK to run the build: ").append(java.minimum()).append(NL);
      java.contributions()
          .forEach(c ->
              out.append("    Java ").append(c.java()).append(": ").append(c.subject()).append(NL));
      if (!java.unknown().isEmpty()) {
        out.append("  Requirement not determined (artifact not in the local repository): ");
        out.append(String.join(", ", java.unknown())).append(NL);
      }
      return out.toString();
    }

    private static String verification(VerifyResult verification) {
      StringBuilder out = new StringBuilder("Verification:" + NL);
      if (verification.skipped().isPresent()) {
        return out.append("  SKIPPED: ").append(verification.skipped().get()).append(NL).toString();
      }
      verification.problems().forEach(p -> out.append("  PROBLEM: ").append(p).append(NL));
      out.append("  Expected effective POM differences (")
          .append(verification.expected().size())
          .append("):")
          .append(NL);
      Map<String, List<String>> expected = new LinkedHashMap<>();
      for (ExplainedDifference explained : verification.expected()) {
        String text = difference(explained.difference()) + "  [" + explained.explanation() + "]";
        expected
            .computeIfAbsent(text, k -> new ArrayList<>())
            .add(explained.difference().project());
      }
      expected.forEach((text, projects) ->
          out.append("    ").append(text).append(projects(projects)).append(NL));
      out.append("  WARNING, unexplained differences (")
          .append(verification.unexpected().size())
          .append("):")
          .append(NL);
      Map<String, List<String>> unexpected = new LinkedHashMap<>();
      verification
          .unexpected()
          .forEach(d ->
              unexpected.computeIfAbsent(difference(d), k -> new ArrayList<>()).add(d.project()));
      unexpected.forEach((text, projects) ->
          out.append("    ").append(text).append(projects(projects)).append(NL));
      return out.toString();
    }

    private static String projects(List<String> projects) {
      return projects.size() == 1
          ? "  (" + projects.get(0) + ")"
          : "  (" + projects.size() + " projects)";
    }

    private static String difference(Difference difference) {
      return difference.category()
          + " "
          + difference.key()
          + ": "
          + shorten(difference.before())
          + " -> "
          + shorten(difference.after());
    }

    private static String shorten(String value) {
      if (value.isEmpty()) {
        return "(absent)";
      }
      return value.length() > 160 ? value.substring(0, 157) + "..." : value;
    }

    /**
     * Renders the rule catalogue for {@code --list-rules}.
     *
     * @param rules all rules
     * @return the text
     */
    static String ruleCatalogue(List<Rule> rules) {
      StringBuilder out =
          new StringBuilder(
              "Rules for Apache Maven " + TARGET_MAVEN_VERSION + ", in execution order:" + NL);
      for (Rule rule : rules) {
        RuleInfo info = rule.info();
        out.append(NL).append(info.id()).append("  [").append(info.kind());
        out.append(info.enabledByDefault() ? "" : ", opt-in").append("]").append(NL);
        out.append("  ").append(info.title()).append(NL);
        out.append("  Why: ").append(info.rationale()).append(NL);
        info.sources().forEach(s -> out.append("  Source: ").append(s).append(NL));
      }
      return out.toString();
    }

    /**
     * Renders the machine readable report.
     *
     * <p>The structure is stable; fields are only ever added. See README.md for the schema.
     *
     * @param report the report
     * @return one JSON document followed by a line break
     */
    static String json(Report report) {
      MigrationResult result = report.result();
      Map<String, Object> root = new LinkedHashMap<>();
      root.put("schemaVersion", 1);
      root.put("targetMavenVersion", TARGET_MAVEN_VERSION);
      root.put("projectDir", report.projectDir());
      root.put("dryRun", report.dryRun());
      root.put("changedFiles", result.changedFiles());
      root.put("changes", result.changes().stream().map(Reports::entry).toList());
      root.put("followUps", result.followUps().stream().map(Reports::entry).toList());
      root.put("rules", reportedRules(result).stream().map(Reports::ruleJson).toList());
      Map<String, Object> java = new LinkedHashMap<>();
      java.put("minimumBuildJdk", result.java().minimum());
      java.put(
          "contributions",
          result.java().contributions().stream().map(Reports::contribution).toList());
      java.put("undetermined", result.java().unknown());
      root.put("java", java);
      List<Object> diffs = new ArrayList<>();
      report.diffs().forEach((file, diff) -> diffs.add(Map.of("file", file, "unifiedDiff", diff)));
      root.put("diffs", diffs);
      report.verification().ifPresent(v -> root.put("verification", verificationJson(v)));
      return Json.write(root) + NL;
    }

    private static Map<String, Object> entry(LogEntry entry) {
      Map<String, Object> map = new LinkedHashMap<>();
      map.put("rule", entry.ruleId());
      map.put("kind", entry.kind().name());
      map.put("file", entry.file());
      map.put("line", entry.line());
      map.put("message", entry.message());
      return map;
    }

    private static Map<String, Object> contribution(JavaContribution contribution) {
      Map<String, Object> map = new LinkedHashMap<>();
      map.put("java", contribution.java());
      map.put("subject", contribution.subject());
      map.put("evidence", contribution.evidence());
      return map;
    }

    private static Map<String, Object> verificationJson(VerifyResult verification) {
      Map<String, Object> map = new LinkedHashMap<>();
      map.put("skipped", verification.skipped().orElse(""));
      map.put("failed", verification.failed());
      map.put("problems", verification.problems());
      map.put(
          "expectedDifferences",
          verification.expected().stream()
              .map(e -> {
                Map<String, Object> entry = differenceJson(e.difference());
                entry.put("explanation", e.explanation());
                return entry;
              })
              .toList());
      map.put(
          "unexpectedDifferences",
          verification.unexpected().stream().map(Reports::differenceJson).toList());
      return map;
    }

    private static Map<String, Object> differenceJson(Difference difference) {
      Map<String, Object> map = new LinkedHashMap<>();
      map.put("project", difference.project());
      map.put("category", difference.category());
      map.put("key", difference.key());
      map.put("before", difference.before());
      map.put("after", difference.after());
      return map;
    }
  }

  /** Minimal JSON writer for maps, lists, strings, numbers and booleans. */
  static final class Json {
    private Json() {}

    /**
     * Serialises a value.
     *
     * @param value a Map, Collection, String, Number or Boolean, nested arbitrarily
     * @return compact JSON text
     */
    static String write(Object value) {
      if (value instanceof Map<?, ?> map) {
        return map.entrySet().stream()
            .map(e -> write(String.valueOf(e.getKey())) + ":" + write(e.getValue()))
            .collect(Collectors.joining(",", "{", "}"));
      }
      if (value instanceof Collection<?> collection) {
        return collection.stream().map(Json::write).collect(Collectors.joining(",", "[", "]"));
      }
      if (value instanceof Number || value instanceof Boolean) {
        return value.toString();
      }
      return quote(String.valueOf(value));
    }

    private static String quote(String text) {
      StringBuilder out = new StringBuilder("\"");
      for (char c : text.toCharArray()) {
        switch (c) {
          case '"' -> out.append("\\\"");
          case '\\' -> out.append("\\\\");
          case '\n' -> out.append("\\n");
          case '\r' -> out.append("\\r");
          case '\t' -> out.append("\\t");
          default -> out.append(c < 0x20 ? String.format("\\u%04x", (int) c) : String.valueOf(c));
        }
      }
      return out.append('"').toString();
    }
  }

  // Section 11: Disk and process I/O (the only impure code)

  /**
   * Result of an external command.
   *
   * @param exitCode the exit code, or -1 if the command could not be started or timed out
   * @param output standard output and standard error, interleaved
   */
  record ProcessResult(int exitCode, String output) {}

  /** Runs external commands; an interface so that tests can fake git and Maven. */
  interface ProcessRunner {
    /**
     * Runs a command and waits for it.
     *
     * @param command program and arguments
     * @param directory working directory
     * @return exit code and output; never throws for a failing or missing program
     */
    ProcessResult run(List<String> command, Path directory);
  }

  /** Runs commands as real processes. */
  static final class DiskProcessRunner implements ProcessRunner {
    private static final long TIMEOUT_MINUTES = 60;

    @Override
    public ProcessResult run(List<String> command, Path directory) {
      List<String> full = new ArrayList<>();
      if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
        full.addAll(List.of("cmd.exe", "/c"));
      }
      full.addAll(command);
      try {
        Process process =
            new ProcessBuilder(full)
                .directory(directory.toFile())
                .redirectErrorStream(true)
                .start();
        process.getOutputStream().close();
        String output;
        try (InputStream stream = process.getInputStream()) {
          output = new String(stream.readAllBytes(), Charset.defaultCharset());
        }
        if (!process.waitFor(TIMEOUT_MINUTES, TimeUnit.MINUTES)) {
          process.destroyForcibly();
          return new ProcessResult(-1, output + System.lineSeparator() + "(timed out)");
        }
        return new ProcessResult(process.exitValue(), output);
      } catch (IOException e) {
        return new ProcessResult(-1, String.valueOf(e.getMessage()));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return new ProcessResult(-1, "interrupted");
      }
    }
  }

  /** Protects uncommitted work: detects a dirty Git working tree. */
  static final class GitGuard {
    private GitGuard() {}

    /**
     * Checks the project directory for uncommitted changes.
     *
     * @param projectDir the project directory
     * @param processes runner for git
     * @return a description of the problem; empty if the directory is clean or not under Git
     */
    static Optional<String> uncommittedChanges(Path projectDir, ProcessRunner processes) {
      ProcessResult inside =
          processes.run(List.of("git", "rev-parse", "--is-inside-work-tree"), projectDir);
      if (inside.exitCode() != 0 || !inside.output().trim().equals("true")) {
        boolean repository =
            Stream.iterate(projectDir, Objects::nonNull, Path::getParent)
                .anyMatch(p -> Files.exists(p.resolve(".git")));
        boolean gitMissing = processes.run(List.of("git", "--version"), projectDir).exitCode() != 0;
        return repository && gitMissing
            ? Optional.of(
                "The project is a Git repository, but git cannot be run to check for uncommitted"
                    + " changes.")
            : Optional.empty();
      }
      ProcessResult status =
          processes.run(List.of("git", "status", "--porcelain", "--", "."), projectDir);
      long changed = status.output().lines().filter(l -> !l.isBlank()).count();
      return status.exitCode() == 0 && changed == 0
          ? Optional.empty()
          : Optional.of("The Git working tree has uncommitted changes (" + changed + " path(s)).");
    }
  }

  /** Reads a project directory into an immutable {@link Project}. */
  static final class DiskProjectLoader {
    private static final Set<String> SKIPPED_DIRECTORIES = Set.of("target", "node_modules");
    private static final Set<String> VISIBLE_DOT_DIRECTORIES =
        Set.of(".mvn", ".github", ".circleci", ".devcontainer");
    private static final Set<String> MVN_FILES =
        Set.of(
            ".mvn/maven.config",
            ".mvn/jvm.config",
            ".mvn/extensions.xml",
            ".mvn/wrapper/maven-wrapper.properties");
    private static final Pattern CONTEXT_FILE =
        Pattern.compile(
            "(^|.*/)("
                + String.join(
                    "|",
                    "\\.github/workflows/[^/]+\\.ya?ml",
                    "\\.gitlab-ci\\.yml",
                    "Jenkinsfile[^/]*",
                    "Dockerfile[^/]*",
                    "[^/]+\\.Dockerfile",
                    "azure-pipelines\\.ya?ml",
                    "\\.travis\\.yml",
                    "\\.circleci/config\\.yml",
                    "bitbucket-pipelines\\.yml",
                    "\\.sdkmanrc",
                    "\\.tool-versions",
                    "\\.java-version",
                    "docker-compose[^/]*\\.ya?ml",
                    "\\.devcontainer/devcontainer\\.json")
                + ")$");
    private static final long MAX_CONTEXT_BYTES = 1_000_000;

    private DiskProjectLoader() {}

    /**
     * Loads a project.
     *
     * @param projectDir the project directory
     * @param localRepository the local repository to read parent POMs and plugins from
     * @return the project snapshot
     * @throws MigrationException if the directory contains no POM or a file cannot be read
     */
    static Project load(Path projectDir, Path localRepository) {
      Map<String, byte[]> poms = new TreeMap<>();
      Map<String, byte[]> mvnFiles = new TreeMap<>();
      Map<String, String> context = new TreeMap<>();
      try {
        Files.walkFileTree(projectDir, new Collector(projectDir, poms, mvnFiles, context));
      } catch (IOException e) {
        throw new MigrationException("Cannot read " + projectDir + ": " + e.getMessage(), e);
      }
      Set<String> managed = managedPoms(poms);
      if (managed.isEmpty()) {
        throw new MigrationException(
            "No pom.xml found in " + projectDir + " (outside of src/ and target/).");
      }
      List<TextFile> files = new ArrayList<>();
      managed.forEach(path -> files.add(TextFile.decode(path, poms.get(path))));
      mvnFiles.forEach((path, bytes) -> files.add(TextFile.decodeLeniently(path, bytes)));
      Set<String> unmanaged = new TreeSet<>(poms.keySet());
      unmanaged.removeAll(managed);
      return Project.of(
          files,
          new DiskSurroundings(projectDir, localRepository, context, unmanaged, poms.keySet()));
    }

    /**
     * Selects the POMs that belong to the build: every POM outside {@code src/} and {@code
     * target/}, plus everything reachable from those through modules or {@code relativePath}.
     */
    private static Set<String> managedPoms(Map<String, byte[]> poms) {
      Map<String, Pom> parsed = new HashMap<>();
      for (Map.Entry<String, byte[]> entry : poms.entrySet()) {
        try {
          parsed.put(
              entry.getKey(),
              Pom.parse(
                  entry.getKey(),
                  new String(entry.getValue(), StandardCharsets.UTF_8),
                  Origin.PROJECT));
        } catch (MigrationException e) {
          // Unparseable POMs below src/ are templates; outside they are reported when decoded.
        }
      }
      Deque<String> queue = new ArrayDeque<>();
      poms.keySet().stream().filter(p -> !("/" + p).contains("/src/")).forEach(queue::add);
      Set<String> managed = new TreeSet<>();
      while (!queue.isEmpty()) {
        String path = queue.removeFirst();
        Pom pom = parsed.get(path);
        if (!managed.add(path) || pom == null) {
          continue;
        }
        List<String> references =
            new ArrayList<>(pom.moduleEntries().stream().map(Element::text).toList());
        pom.parentElement()
            .map(p -> p.childText("relativePath").orElse(".."))
            .filter(r -> !r.isEmpty())
            .ifPresent(references::add);
        for (String reference : references) {
          String target = ProjectPaths.resolve(pom.directory(), reference);
          Stream.of(target, target.isEmpty() ? "pom.xml" : target + "/pom.xml")
              .filter(poms::containsKey)
              .forEach(queue::add);
        }
      }
      return managed;
    }

    /** File visitor that sorts the files of the project directory into the three groups. */
    private static final class Collector extends SimpleFileVisitor<Path> {
      private final Path root;
      private final Map<String, byte[]> poms;
      private final Map<String, byte[]> mvnFiles;
      private final Map<String, String> context;

      Collector(
          Path root,
          Map<String, byte[]> poms,
          Map<String, byte[]> mvnFiles,
          Map<String, String> context) {
        this.root = root;
        this.poms = poms;
        this.mvnFiles = mvnFiles;
        this.context = context;
      }

      @Override
      public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
        String name = dir.equals(root) ? "" : dir.getFileName().toString();
        boolean hidden = name.startsWith(".") && !VISIBLE_DOT_DIRECTORIES.contains(name);
        return hidden || SKIPPED_DIRECTORIES.contains(name)
            ? FileVisitResult.SKIP_SUBTREE
            : FileVisitResult.CONTINUE;
      }

      @Override
      public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
        String path = root.relativize(file).toString().replace('\\', '/');
        if (!attrs.isRegularFile()) {
          return FileVisitResult.CONTINUE;
        }
        if (ProjectPaths.name(path).equals("pom.xml")) {
          poms.put(path, Files.readAllBytes(file));
        } else if (MVN_FILES.stream()
            .anyMatch(suffix -> path.equals(suffix) || path.endsWith("/" + suffix))) {
          mvnFiles.put(path, Files.readAllBytes(file));
        } else if (CONTEXT_FILE.matcher(path).matches() && attrs.size() < MAX_CONTEXT_BYTES) {
          context.put(path, new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
        }
        return FileVisitResult.CONTINUE;
      }

      @Override
      public FileVisitResult visitFileFailed(Path file, IOException e) {
        return FileVisitResult.CONTINUE;
      }
    }
  }

  /** Facts read from disk on demand; reads only, never writes. */
  static final class DiskSurroundings implements Surroundings {
    private static final int MAX_FILES = 20_000;
    private static final int MAX_CLASSES = 25;
    private static final Pattern REQUIRED_JAVA =
        Pattern.compile("<requiredJavaVersion>\\s*[\\[(]?\\s*([0-9.]+)");

    private final Path projectDir;
    private final Path localRepository;
    private final Map<String, String> contextFiles;
    private final Set<String> unmanagedPoms;
    private final Set<String> allPoms;
    private final Map<Path, OptionalInt> inspected = new HashMap<>();

    /**
     * Creates the surroundings of a project directory.
     *
     * @param projectDir the project directory
     * @param localRepository the local repository to read from
     * @param contextFiles out-of-scope files that may pin versions
     * @param unmanagedPoms POMs that are not part of the build
     * @param allPoms every {@code pom.xml} found in the project directory
     */
    DiskSurroundings(
        Path projectDir,
        Path localRepository,
        Map<String, String> contextFiles,
        Set<String> unmanagedPoms,
        Set<String> allPoms) {
      this.projectDir = projectDir;
      this.localRepository = localRepository;
      this.contextFiles = Map.copyOf(contextFiles);
      this.unmanagedPoms = Set.copyOf(unmanagedPoms);
      this.allPoms = Set.copyOf(allPoms);
    }

    /**
     * Returns the default local repository.
     *
     * @return {@code ~/.m2/repository}
     */
    static Path defaultRepository() {
      return Path.of(System.getProperty("user.home", "."), ".m2", "repository");
    }

    @Override
    public Optional<String> readFile(String path) {
      return read(projectDir.resolve(path).normalize());
    }

    @Override
    public Optional<String> repositoryPom(String groupId, String artifactId, String version) {
      return read(artifact(groupId, artifactId, version, ".pom"));
    }

    private static Optional<String> read(Path file) {
      try {
        return Files.isRegularFile(file)
            ? Optional.of(new String(Files.readAllBytes(file), StandardCharsets.UTF_8))
            : Optional.empty();
      } catch (IOException e) {
        return Optional.empty();
      }
    }

    private Path artifact(String groupId, String artifactId, String version, String extension) {
      Path directory =
          localRepository.resolve(groupId.replace('.', '/')).resolve(artifactId).resolve(version);
      return directory.resolve(artifactId + "-" + version + extension);
    }

    @Override
    public OptionalInt requiredJava(String groupId, String artifactId, String version) {
      Path jar = artifact(groupId, artifactId, version, ".jar");
      return inspected.computeIfAbsent(jar, DiskSurroundings::inspect);
    }

    private static OptionalInt inspect(Path jar) {
      if (!Files.isRegularFile(jar)) {
        return OptionalInt.empty();
      }
      try (ZipFile zip = new ZipFile(jar.toFile())) {
        int required = 0;
        ZipEntry descriptor = zip.getEntry("META-INF/maven/plugin.xml");
        if (descriptor != null) {
          Matcher matcher =
              REQUIRED_JAVA.matcher(
                  new String(
                      zip.getInputStream(descriptor).readAllBytes(), StandardCharsets.UTF_8));
          required = matcher.find() ? Versions.javaFeature(matcher.group(1)).orElse(0) : 0;
        }
        int classes = 0;
        Enumeration<? extends ZipEntry> entries = zip.entries();
        while (entries.hasMoreElements() && classes < MAX_CLASSES) {
          ZipEntry entry = entries.nextElement();
          if (entry.getName().endsWith(".class") && !entry.getName().startsWith("META-INF/")) {
            byte[] header = zip.getInputStream(entry).readNBytes(8);
            required =
                header.length == 8
                    ? Math.max(required, ((header[6] & 0xFF) << 8 | (header[7] & 0xFF)) - 44)
                    : required;
            classes++;
          }
        }
        return required > 0 ? OptionalInt.of(required) : OptionalInt.empty();
      } catch (IOException e) {
        return OptionalInt.empty();
      }
    }

    @Override
    public Set<String> fileExtensionsBelow(String directory) {
      Path start = projectDir.resolve(directory).normalize();
      if (!start.startsWith(projectDir) || !Files.isDirectory(start)) {
        return Set.of();
      }
      try (Stream<Path> files = Files.walk(start)) {
        return files
            .limit(MAX_FILES)
            .map(p -> p.getFileName().toString())
            .filter(n -> n.lastIndexOf('.') > 0)
            .map(n -> n.substring(n.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT))
            .collect(Collectors.toSet());
      } catch (IOException | UncheckedIOException e) {
        return Set.of();
      }
    }

    @Override
    public Map<String, String> contextFiles() {
      return contextFiles;
    }

    @Override
    public Set<String> unmanagedPoms() {
      return unmanagedPoms;
    }

    @Override
    public Set<String> subdirectoriesWithPom(String directory) {
      String prefix = directory.isEmpty() ? "" : directory + "/";
      Set<String> result = new TreeSet<>();
      try (Stream<Path> children = Files.list(projectDir.resolve(directory))) {
        children
            .filter(c -> Files.isRegularFile(c.resolve("pom.xml"), LinkOption.NOFOLLOW_LINKS))
            .forEach(c -> result.add(c.getFileName().toString()));
      } catch (IOException e) {
        allPoms.stream()
            .filter(
                p -> p.startsWith(prefix) && p.substring(prefix.length()).split("/").length == 2)
            .forEach(p -> result.add(p.substring(prefix.length()).split("/")[0]));
      }
      return result;
    }
  }

  /** Writes the migrated files; the only code that modifies the project directory. */
  static final class DiskWriter {
    private static final String TEMP_SUFFIX = ".migrate-tmp";

    private DiskWriter() {}

    /**
     * Writes every file that differs between two snapshots.
     *
     * <p>All new contents are first written to temporary files next to their targets; only when
     * that succeeded for every file are the temporary files moved over the targets (atomically
     * where the file system allows). A failure while preparing leaves the project untouched.
     *
     * @param projectDir the project directory
     * @param before the project as loaded
     * @param after the migrated project
     * @throws MigrationException if a file cannot be written
     */
    static void write(Path projectDir, Project before, Project after) {
      Map<Path, Path> prepared = new LinkedHashMap<>();
      try {
        for (TextFile file : after.files().values()) {
          boolean unchanged =
              before.file(file.path()).map(f -> f.text().equals(file.text())).orElse(false);
          if (unchanged) {
            continue;
          }
          Path target = target(projectDir, file.path());
          Files.createDirectories(target.getParent());
          Path temp = target.resolveSibling(target.getFileName() + TEMP_SUFFIX);
          Files.write(temp, file.encode());
          copyPermissions(target, temp);
          prepared.put(temp, target);
        }
        for (Map.Entry<Path, Path> entry : prepared.entrySet()) {
          move(entry.getKey(), entry.getValue());
        }
      } catch (IOException e) {
        prepared.keySet().forEach(DiskWriter::deleteQuietly);
        throw new MigrationException("Writing failed: " + e.getMessage(), e);
      }
    }

    private static Path target(Path projectDir, String path) {
      Path target = projectDir.resolve(path).normalize();
      boolean allowed =
          ProjectPaths.name(path).equals("pom.xml") || ("/" + path).contains("/.mvn/");
      if (!target.startsWith(projectDir) || !allowed) {
        throw new IllegalStateException("Refusing to write outside the allowed scope: " + path);
      }
      return target;
    }

    private static void copyPermissions(Path original, Path copy) throws IOException {
      if (Files.exists(original)
          && Files.getFileStore(original).supportsFileAttributeView("posix")) {
        Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(original);
        Files.setPosixFilePermissions(copy, permissions);
      }
    }

    private static void move(Path temp, Path target) throws IOException {
      try {
        Files.move(
            temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } catch (AtomicMoveNotSupportedException e) {
        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
      }
    }

    private static void deleteQuietly(Path file) {
      try {
        Files.deleteIfExists(file);
      } catch (IOException e) {
        // Best effort clean-up of a temporary file; the original file is intact.
      }
    }
  }
}
