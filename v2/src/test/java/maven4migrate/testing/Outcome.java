package maven4migrate.testing;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import maven4migrate.project.PomFile;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.report.Change;
import maven4migrate.report.Finding;
import maven4migrate.report.Report;
import maven4migrate.report.Severity;

/**
 * The result of running rules on a {@link TestProject}.
 *
 * @param before the snapshot before the rules ran
 * @param after the snapshot after the rules ran
 * @param report changes and findings
 */
public record Outcome(ProjectSnapshot before, ProjectSnapshot after, Report report) {

    /** The current text of a POM. */
    public String text(String pomPath) {
        return pom(pomPath).text();
    }

    /** Whether the POM text differs from the original. */
    public boolean changed(String pomPath) {
        return !text(pomPath).equals(before.pom(Path.of(pomPath)).orElseThrow().text());
    }

    /** The current content of a non-POM text file. */
    public Optional<String> textFile(String path) {
        return after.textFile(Path.of(path));
    }

    /** The change messages in order. */
    public List<String> changes() {
        return report.changes().stream().map(Change::message).toList();
    }

    /** The warning messages in order. */
    public List<String> warnings() {
        return report.findings(Severity.WARNING).stream().map(Finding::message).toList();
    }

    /** The info messages in order. */
    public List<String> infos() {
        return report.findings(Severity.INFO).stream().map(Finding::message).toList();
    }

    private PomFile pom(String pomPath) {
        return after.pom(Path.of(pomPath)).orElseThrow(() -> new AssertionError("no POM " + pomPath));
    }
}
