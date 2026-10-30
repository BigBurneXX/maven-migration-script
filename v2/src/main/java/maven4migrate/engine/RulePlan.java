package maven4migrate.engine;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import maven4migrate.project.PomFile;
import maven4migrate.report.Change;
import maven4migrate.report.Finding;
import maven4migrate.report.Severity;
import maven4migrate.util.Nullable;

/**
 * What one rule step wants to change and report. Created with {@link #builder(String)}.
 *
 * @param ruleId the rule that produced the plan
 * @param pomTexts new complete texts of POMs, keyed by path
 * @param textFiles new contents of other text files (empty optional = delete the file)
 * @param changes the changes in the order they should be logged
 * @param findings problems and notes in the order they should be logged
 * @param next an optional follow-up step that runs on the snapshot after this plan has been applied
 */
public record RulePlan(
        String ruleId,
        Map<Path, String> pomTexts,
        Map<Path, Optional<String>> textFiles,
        List<Change> changes,
        List<Finding> findings,
        @Nullable RuleStep next) {

    /** Copies all collections. */
    public RulePlan {
        pomTexts = Map.copyOf(pomTexts);
        textFiles = Map.copyOf(textFiles);
        changes = List.copyOf(changes);
        findings = List.copyOf(findings);
    }

    /** Starts a plan for the given rule id. */
    public static Builder builder(String ruleId) {
        return new Builder(ruleId);
    }

    /** The follow-up step, if any. */
    public Optional<RuleStep> nextStep() {
        return Optional.ofNullable(next);
    }

    /** Collects the parts of a {@link RulePlan}. Not thread-safe; use one builder per detection pass. */
    public static final class Builder {

        private final String ruleId;
        private final Map<Path, String> pomTexts = new LinkedHashMap<>();
        private final Map<Path, Optional<String>> textFiles = new LinkedHashMap<>();
        private final List<Change> changes = new ArrayList<>();
        private final List<Finding> findings = new ArrayList<>();
        private @Nullable RuleStep next;

        private Builder(String ruleId) {
            this.ruleId = ruleId;
        }

        /** Sets the complete new text of a POM. */
        public Builder pomText(PomFile pom, String text) {
            pomTexts.put(pom.path(), text);
            return this;
        }

        /** Sets the new content of a non-POM text file; an empty optional deletes it. */
        public Builder textFile(Path path, Optional<String> content) {
            textFiles.put(path, content);
            return this;
        }

        /** Logs a change of the given file (a project-relative display path). */
        public Builder change(String file, String message) {
            changes.add(new Change(file, ruleId, message));
            return this;
        }

        /** Logs a problem that needs manual attention. */
        public Builder warning(String file, String message) {
            findings.add(new Finding(file, ruleId, Severity.WARNING, message));
            return this;
        }

        /** Logs a note (behaviour change or something worth checking). */
        public Builder info(String file, String message) {
            findings.add(new Finding(file, ruleId, Severity.INFO, message));
            return this;
        }

        /** Schedules a follow-up step that runs after this plan has been applied. */
        public Builder then(RuleStep step) {
            this.next = step;
            return this;
        }

        /** Creates the plan. */
        public RulePlan build() {
            return new RulePlan(ruleId, pomTexts, textFiles, changes, findings, next);
        }
    }
}
