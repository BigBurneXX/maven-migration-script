package maven4migrate.report;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * The complete, immutable log of a migration run: all changes and all findings in the order they were produced.
 *
 * <p>Findings are de-duplicated (the same message for the same file and rule is reported once).
 *
 * @param changes changes in order
 * @param findings findings in order, without duplicates
 */
public record Report(List<Change> changes, List<Finding> findings) {

    /** Creates a report; the lists are copied and findings de-duplicated. */
    public Report {
        changes = List.copyOf(changes);
        findings = List.copyOf(new LinkedHashSet<>(findings));
    }

    /** An empty report. */
    public static Report empty() {
        return new Report(List.of(), List.of());
    }

    /** A report with the entries of this one followed by the given ones. */
    public Report plus(List<Change> moreChanges, List<Finding> moreFindings) {
        List<Change> allChanges = new ArrayList<>(changes);
        allChanges.addAll(moreChanges);
        List<Finding> allFindings = new ArrayList<>(findings);
        allFindings.addAll(moreFindings);
        return new Report(allChanges, allFindings);
    }

    /** The distinct files that were changed, sorted. */
    public Set<String> changedFiles() {
        Set<String> files = new TreeSet<>();
        changes.forEach(change -> files.add(change.file()));
        return files;
    }

    /** The findings with the given severity, in order. */
    public List<Finding> findings(Severity severity) {
        return findings.stream().filter(f -> f.severity() == severity).toList();
    }
}
