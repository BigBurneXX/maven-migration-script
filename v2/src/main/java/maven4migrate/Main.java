/*
 * maven4-migrate (Phase 2): migrates a Maven 3 project to Maven 4 and POM model 4.1.0.
 *
 * OVERVIEW - read this first
 *
 *   Main ----------> cli.CommandLine           parse arguments into a Command (Settings)
 *     |
 *     +-----------> project.ProjectReader      discover + parse all POMs (through io.DiskFileSystem, read-only)
 *     |                   = ProjectSnapshot    immutable state: parsed POMs + changed text files
 *     |
 *     +-----------> engine.Engine              for each rule of engine.RuleRegistry.RULES (in order):
 *     |                                          plan = rule.detect(snapshot, settings)   <- pure, no I/O
 *     |                                          snapshot = apply(plan)                   <- re-parses edited POMs
 *     |                                          report += plan.changes/findings
 *     |
 *     +-----------> io.ProjectWriter           verify every changed POM, then write atomically (unless --dry-run)
 *     |
 *     +-----------> output.TextReport / output.JsonReport   print the change log
 *
 * Packages
 *   xml       lossless XML: parser with source offsets, XmlEditor (text splices), escaping
 *   project   ProjectSnapshot, PomFile, PomIndex (coordinates, inheritance, properties), Poms (navigation)
 *   engine    Rule, RuleInfo, RulePlan, Engine, RuleRegistry  <- the only place that lists rules
 *   rules     one class per rule; rules.support holds helpers shared by several rules
 *   report    Change, Finding, Report (pure data); output formats it
 *   io        the only package that touches the disk
 *
 * To add a rule: create rules/MyRule.java implementing Rule, add it to RuleRegistry.RULES. See
 * docs/ARCHITECTURE.md for a worked example. Exit codes: 0 success, 1 usage error, 2 migration aborted (nothing
 * written).
 */
package maven4migrate;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import maven4migrate.cli.Command;
import maven4migrate.cli.CommandLine;
import maven4migrate.cli.UsageException;
import maven4migrate.engine.Engine;
import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleKind;
import maven4migrate.engine.RuleRegistry;
import maven4migrate.io.DiskFileSystem;
import maven4migrate.io.ProjectWriter;
import maven4migrate.output.JsonReport;
import maven4migrate.output.RunContext;
import maven4migrate.output.TextReport;
import maven4migrate.project.ProjectReader;
import maven4migrate.rules.ModelVersionRule;
import maven4migrate.settings.OutputFormat;
import maven4migrate.settings.Settings;
import maven4migrate.util.MigrationException;

/** Command line entry point. */
public final class Main {

    /** Version of this tool (not of Maven). */
    public static final String TOOL_VERSION = "2.0.0";

    private static final String LAUNCHER = "migrate_v2.java";

    private Main() {}

    /** Runs the tool and exits with its exit code. JSON is always written as UTF-8, text in the platform charset. */
    public static void main(String[] args) {
        PrintStream json = new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);
        System.exit(run(args, System.out, json, System.err));
    }

    /**
     * Runs the tool.
     *
     * @param out receives the text report, help and the rule list
     * @param json receives the JSON report ({@code --format json}); should encode UTF-8
     * @param err receives error messages
     * @return 0 on success, 1 for a usage error, 2 if the migration was aborted (then nothing was written)
     */
    public static int run(String[] args, PrintStream out, PrintStream json, PrintStream err) {
        CommandLine commandLine = new CommandLine(RuleRegistry.RULES);
        Command command;
        try {
            command = commandLine.parse(args);
        } catch (UsageException e) {
            err.println("error: " + e.getMessage());
            err.println();
            err.println(commandLine.usage(LAUNCHER));
            return 1;
        }
        if (command instanceof Command.Help) {
            out.println(commandLine.usage(LAUNCHER));
            return 0;
        }
        if (command instanceof Command.ListRules) {
            printRules(out, RuleRegistry.RULES);
            return 0;
        }
        Settings settings = ((Command.Migrate) command).settings();
        try {
            migrate(settings, settings.format() == OutputFormat.JSON ? json : out);
            return 0;
        } catch (MigrationException e) {
            err.println("error: " + e.getMessage());
            err.println("No files were modified.");
            return 2;
        }
    }

    private static void migrate(Settings settings, PrintStream out) {
        Path projectDirectory = realDirectory(settings.projectDirectory());
        ProjectReader.Result read =
                ProjectReader.read(projectDirectory.toString(), new DiskFileSystem(projectDirectory));
        Engine.Result result = Engine.run(read.snapshot(), read.findings(), settings, RuleRegistry.RULES);
        ProjectWriter.verify(read.snapshot(), result.project());
        if (!settings.dryRun()) {
            ProjectWriter.write(projectDirectory, read.snapshot(), result.project());
        }
        RunContext run = new RunContext(
                TOOL_VERSION,
                projectDirectory.toString(),
                settings,
                RuleRegistry.RULES.stream().map(Rule::info).toList(),
                ModelVersionRule.MODEL_VERSION);
        if (settings.format() == OutputFormat.JSON) {
            out.println(JsonReport.format(result.report(), run));
        } else {
            out.print(TextReport.format(result.report(), run));
        }
        out.flush();
    }

    private static Path realDirectory(Path directory) {
        if (!Files.isDirectory(directory)) {
            throw new MigrationException("project directory does not exist: " + directory);
        }
        try {
            return directory.toRealPath();
        } catch (IOException e) {
            throw new MigrationException("cannot resolve project directory " + directory + ": " + e.getMessage(), e);
        }
    }

    private static void printRules(PrintStream out, List<Rule> rules) {
        for (Rule rule : rules) {
            out.printf(
                    "%-26s %-9s %s%n",
                    rule.info().id(),
                    rule.info().kind() == RuleKind.REQUIRED ? "required" : "optional",
                    rule.info().description());
        }
    }
}
