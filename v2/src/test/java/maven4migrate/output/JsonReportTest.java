package maven4migrate.output;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import maven4migrate.engine.RuleInfo;
import maven4migrate.report.Change;
import maven4migrate.report.Finding;
import maven4migrate.report.Report;
import maven4migrate.report.Severity;
import maven4migrate.settings.Settings;
import org.junit.jupiter.api.Test;

class JsonReportTest {

    @Test
    void writesStableStructureWithEscaping() {
        Report report = new Report(
                List.of(new Change("pom.xml", "r", "a \"quoted\"\nline")),
                List.of(new Finding(".", "r", Severity.WARNING, "w"), new Finding(".", "r", Severity.WARNING, "w")));
        RunContext run = new RunContext(
                "2.0.0",
                "C:\\p",
                Settings.defaults(Path.of("p")),
                List.of(RuleInfo.required("r", "d", "why", "S1")),
                "4.1.0");
        String json = JsonReport.format(report, run);
        assertTrue(json.startsWith("{\n  \"tool\": \"maven4-migrate\",\n  \"toolVersion\": \"2.0.0\",\n"));
        assertTrue(json.contains("\"projectDir\": \"C:\\\\p\""));
        assertTrue(json.contains("\"message\": \"a \\\"quoted\\\"\\nline\""));
        assertTrue(json.contains("{\"id\": \"r\", \"required\": true, \"enabled\": true"));
        assertTrue(
                json.endsWith("\"summary\": {\"filesChanged\": 1, \"changes\": 1, \"warnings\": 1, \"infos\": 0}\n}"));
        assertEquals(1, report.findings().size(), "findings are de-duplicated");
    }
}
