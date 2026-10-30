package maven4migrate.output;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import maven4migrate.engine.RuleInfo;
import maven4migrate.report.Change;
import maven4migrate.report.Finding;
import maven4migrate.report.Report;
import maven4migrate.report.Severity;

/**
 * Writes a report for humans: every change with file and rule, a summary with all problems that need manual
 * attention, and the rationale and sources of every rule that did something. ASCII only, so it renders in any
 * console.
 */
public final class TextReport {

    private TextReport() {}

    /** Formats the report. */
    public static String format(Report report, RunContext run) {
        StringBuilder sb = new StringBuilder();
        String nl = System.lineSeparator();
        sb.append("Maven 4 migration of ").append(run.projectDisplay()).append(nl);
        sb.append("  target: Maven ")
                .append(run.settings().mavenVersion())
                .append(", POM model ")
                .append(run.modelVersion())
                .append(", Java ")
                .append(run.settings().javaVersion())
                .append(run.settings().dryRun() ? "  [DRY RUN - nothing is written]" : "")
                .append(nl)
                .append(nl);
        for (Change change : report.changes()) {
            sb.append("CHANGE  ")
                    .append(change.file())
                    .append(" [")
                    .append(change.rule())
                    .append("] ")
                    .append(change.message())
                    .append(nl);
        }
        if (!report.changes().isEmpty()) {
            sb.append(nl);
        }
        appendSummary(sb, report, run, nl);
        appendRules(sb, report, run, nl);
        if (run.settings().dryRun()) {
            sb.append(nl).append("Dry run: no files were written.").append(nl);
        }
        return sb.toString();
    }

    private static void appendSummary(StringBuilder sb, Report report, RunContext run, String nl) {
        sb.append("Summary").append(nl);
        sb.append("  files ")
                .append(run.settings().dryRun() ? "that would change" : "changed")
                .append(": ")
                .append(report.changedFiles().size())
                .append(", changes: ")
                .append(report.changes().size())
                .append(nl);
        List<Finding> warnings = report.findings(Severity.WARNING);
        sb.append("  problems that need manual attention: ")
                .append(warnings.size())
                .append(nl);
        warnings.forEach(f -> sb.append("    WARNING ").append(line(f)).append(nl));
        List<Finding> notes = report.findings(Severity.INFO);
        sb.append("  notes: ").append(notes.size()).append(nl);
        notes.forEach(f -> sb.append("    INFO    ").append(line(f)).append(nl));
    }

    private static void appendRules(StringBuilder sb, Report report, RunContext run, String nl) {
        Set<String> used = new LinkedHashSet<>();
        report.changes().forEach(c -> used.add(c.rule()));
        report.findings().forEach(f -> used.add(f.rule()));
        sb.append(nl)
                .append("Rules (why each change was made; sources in SOURCES.md):")
                .append(nl);
        for (RuleInfo rule : run.rules()) {
            if (used.contains(rule.id())) {
                sb.append("  ")
                        .append(rule.id())
                        .append(": ")
                        .append(rule.rationale())
                        .append(" [")
                        .append(rule.source())
                        .append("]")
                        .append(nl);
            }
        }
    }

    private static String line(Finding finding) {
        return finding.file() + " [" + finding.rule() + "] " + finding.message();
    }
}
