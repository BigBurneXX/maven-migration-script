package maven4migrate.rules;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RulePlan;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.settings.Settings;

/**
 * Removes or renames options in {@code .mvn/maven.config} that Maven 4 rejects or deprecates.
 *
 * <p>Why: {@code maven.config} holds one argument per line and Maven 4 fails on unknown options (S11k
 * {@code MavenParser}). Verified with 3.9.16 and 4.0.0-rc-7 (S12): {@code -cpu}, {@code -npu}, {@code -npr},
 * {@code -up} (and long forms) are accepted no-ops in 3.9 but unknown in Maven 4 ({@code -up} even means something
 * else); {@code -emp}/{@code -ep} moved to the {@code mvnenc} tool; {@code -gs}/{@code -gt} are deprecated for
 * removal in favour of {@code -is}/{@code -it}. Other lines and the line separator are kept.
 */
public final class MavenConfigRule implements Rule {

    private static final Path MAVEN_CONFIG = Path.of(".mvn/maven.config");
    private static final String DISPLAY = ".mvn/maven.config";

    private static final RuleInfo INFO = RuleInfo.required(
            "maven-config",
            "Remove or rename .mvn/maven.config options that Maven 4 rejects or deprecates",
            "Maven 4 fails on unknown options in maven.config (one argument per line)",
            "S11k (CommonsCliOptions, MavenParser), S12 (experiments)");

    private static final Set<String> REMOVED = Set.of(
            "-cpu",
            "--check-plugin-updates",
            "-npu",
            "--no-plugin-updates",
            "-up",
            "--update-plugins",
            "-npr",
            "--no-plugin-registry",
            "-llr",
            "--legacy-local-repository");
    private static final Map<String, String> RENAMED = Map.of(
            "-gs",
            "-is",
            "--global-settings",
            "--install-settings",
            "-gt",
            "-it",
            "--global-toolchains",
            "--install-toolchains");
    private static final Set<String> ENCRYPTION =
            Set.of("-emp", "--encrypt-master-password", "-ep", "--encrypt-password");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        Optional<String> config = project.textFile(MAVEN_CONFIG);
        if (config.isEmpty()) {
            return plan.build();
        }
        String lineSeparator = config.get().contains("\r\n") ? "\r\n" : "\n";
        List<String> lines = Arrays.asList(config.get().split("\\r?\\n", -1));
        List<String> kept = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            String trimmed = line.trim();
            String option = trimmed.contains("=") ? trimmed.substring(0, trimmed.indexOf('=')) : trimmed;
            if (REMOVED.contains(trimmed)) {
                plan.change(DISPLAY, "removed option " + trimmed + " (no longer exists in Maven 4)");
            } else if (ENCRYPTION.contains(option)) {
                plan.change(DISPLAY, "removed option " + option + " (password encryption moved to the mvnenc tool)");
                plan.warning(DISPLAY, "encrypt passwords with `mvnenc` in Maven 4 (see guide-encryption-4)");
                if (option.equals(trimmed) && i + 1 < lines.size()) {
                    i++; // the value is on the next line
                }
            } else if (RENAMED.containsKey(option)) {
                String replacement = RENAMED.get(option);
                int at = line.indexOf(option);
                kept.add(line.substring(0, at) + replacement + line.substring(at + option.length()));
                plan.change(
                        DISPLAY, "option " + option + " -> " + replacement + " (deprecated for removal in Maven 4)");
            } else {
                kept.add(line);
            }
        }
        String updated = String.join(lineSeparator, kept);
        if (!updated.equals(config.get())) {
            plan.textFile(MAVEN_CONFIG, Optional.of(updated));
        }
        return plan.build();
    }
}
