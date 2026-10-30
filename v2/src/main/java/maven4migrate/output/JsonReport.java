package maven4migrate.output;

import java.util.List;
import java.util.function.Function;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RuleKind;
import maven4migrate.report.Change;
import maven4migrate.report.Finding;
import maven4migrate.report.Report;
import maven4migrate.report.Severity;

/**
 * Writes a report as stable, machine readable JSON (schema in docs/ARCHITECTURE.md).
 *
 * <p>Stability rules: field names and order never change within a major tool version; arrays keep the execution
 * order; every change and finding names its file and rule id so that tools can join them with the {@code rules}
 * array (description, rationale, source).
 */
public final class JsonReport {

    private JsonReport() {}

    /** Formats the report. */
    public static String format(Report report, RunContext run) {
        StringBuilder sb = new StringBuilder("{\n");
        sb.append("  \"tool\": \"maven4-migrate\",\n");
        sb.append("  \"toolVersion\": ").append(Json.string(run.toolVersion())).append(",\n");
        sb.append("  \"projectDir\": ")
                .append(Json.string(run.projectDisplay()))
                .append(",\n");
        sb.append("  \"dryRun\": ").append(run.settings().dryRun()).append(",\n");
        sb.append("  \"mavenVersion\": ")
                .append(Json.string(run.settings().mavenVersion()))
                .append(",\n");
        sb.append("  \"modelVersion\": ")
                .append(Json.string(run.modelVersion()))
                .append(",\n");
        sb.append("  \"javaVersion\": ").append(run.settings().javaVersion()).append(",\n");
        sb.append("  \"rules\": [\n");
        appendArray(sb, run.rules(), rule -> rule(rule, run));
        sb.append("  ],\n  \"changes\": [\n");
        appendArray(sb, report.changes(), JsonReport::change);
        sb.append("  ],\n  \"findings\": [\n");
        appendArray(sb, report.findings(), JsonReport::finding);
        sb.append("  ],\n");
        sb.append("  \"summary\": {\"filesChanged\": ")
                .append(report.changedFiles().size())
                .append(", \"changes\": ")
                .append(report.changes().size())
                .append(", \"warnings\": ")
                .append(report.findings(Severity.WARNING).size())
                .append(", \"infos\": ")
                .append(report.findings(Severity.INFO).size())
                .append("}\n");
        return sb.append("}").toString();
    }

    private static <T> void appendArray(StringBuilder sb, List<T> items, Function<T, String> formatter) {
        for (int i = 0; i < items.size(); i++) {
            sb.append("    ").append(formatter.apply(items.get(i))).append(i + 1 < items.size() ? ",\n" : "\n");
        }
    }

    private static String rule(RuleInfo rule, RunContext run) {
        return "{\"id\": " + Json.string(rule.id())
                + ", \"required\": " + (rule.kind() == RuleKind.REQUIRED)
                + ", \"enabled\": " + rule.isEnabled(run.settings())
                + ", \"description\": " + Json.string(rule.description())
                + ", \"rationale\": " + Json.string(rule.rationale())
                + ", \"source\": " + Json.string(rule.source()) + "}";
    }

    private static String change(Change change) {
        return "{\"file\": " + Json.string(change.file()) + ", \"rule\": " + Json.string(change.rule())
                + ", \"message\": " + Json.string(change.message()) + "}";
    }

    private static String finding(Finding finding) {
        return "{\"file\": " + Json.string(finding.file()) + ", \"rule\": " + Json.string(finding.rule())
                + ", \"severity\": " + Json.string(finding.severity().jsonName())
                + ", \"message\": " + Json.string(finding.message()) + "}";
    }
}
