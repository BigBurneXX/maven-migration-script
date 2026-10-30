package maven4migrate.rules;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RulePlan;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.settings.Settings;
import maven4migrate.version.MavenVersion;

/**
 * Points {@code .mvn/wrapper/maven-wrapper.properties} at the target Maven distribution.
 *
 * <p>Why: the wrapper decides which Maven builds the project; the migration guide lists it as something to update
 * (S5, S8). The repository base URL is kept (it may be a mirror). A {@code distributionSha256Sum} belongs to the old
 * distribution and would make every download fail, so it is removed and a warning asks to add the new checksum.
 * Old wrapper script versions are reported.
 */
public final class MavenWrapperRule implements Rule {

    private static final Path PROPERTIES = Path.of(".mvn/wrapper/maven-wrapper.properties");
    private static final String DISPLAY = ".mvn/wrapper/maven-wrapper.properties";
    private static final Pattern DISTRIBUTION_URL =
            Pattern.compile("(apache-maven/)([^/\\s]+)(/apache-maven-)([^/\\s]+?)(-bin\\.(?:zip|tar\\.gz))");

    private static final RuleInfo INFO = RuleInfo.required(
            "maven-wrapper",
            "Point the Maven Wrapper at the target Maven 4 distribution",
            "The wrapper decides which Maven version builds the project",
            "S5, S8");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        Optional<String> properties = project.textFile(PROPERTIES);
        if (properties.isEmpty()) {
            return plan.build();
        }
        String lineSeparator = properties.get().contains("\r\n") ? "\r\n" : "\n";
        List<String> lines = Arrays.asList(properties.get().split("\\r?\\n", -1));
        List<String> updated = new ArrayList<>();
        boolean urlChanged = false;
        for (String line : lines) {
            Optional<String> upgraded = upgradedUrlLine(line, settings.mavenVersion(), plan);
            urlChanged |= upgraded.isPresent();
            updated.add(upgraded.orElse(line));
        }
        if (urlChanged) {
            updated = withoutStaleChecksum(updated, settings.mavenVersion(), plan);
        }
        reportOldWrapperScripts(lines, plan);
        String text = String.join(lineSeparator, updated);
        if (!text.equals(properties.get())) {
            plan.textFile(PROPERTIES, Optional.of(text));
        }
        return plan.build();
    }

    private static Optional<String> upgradedUrlLine(String line, String mavenVersion, RulePlan.Builder plan) {
        if (!line.trim().startsWith("distributionUrl")) {
            return Optional.empty();
        }
        Matcher matcher = DISTRIBUTION_URL.matcher(line);
        if (!matcher.find() || matcher.group(2).equals(mavenVersion)) {
            return Optional.empty();
        }
        String version = Matcher.quoteReplacement(mavenVersion);
        plan.change(DISPLAY, "distributionUrl Maven " + matcher.group(2) + " -> " + mavenVersion);
        return Optional.of(matcher.replaceFirst("$1" + version + "$3" + version + "$5"));
    }

    private static List<String> withoutStaleChecksum(List<String> lines, String mavenVersion, RulePlan.Builder plan) {
        List<String> result = new ArrayList<>();
        for (String line : lines) {
            if (line.trim().startsWith("distributionSha256Sum")) {
                plan.change(DISPLAY, "removed distributionSha256Sum (it belonged to the old distribution)");
                plan.warning(
                        DISPLAY,
                        "add distributionSha256Sum for apache-maven-" + mavenVersion
                                + "-bin.zip again if you verify wrapper downloads");
            } else {
                result.add(line);
            }
        }
        return result;
    }

    private static void reportOldWrapperScripts(List<String> lines, RulePlan.Builder plan) {
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("wrapperVersion=")) {
                String version = trimmed.substring("wrapperVersion=".length()).trim();
                if (MavenVersion.isLower(version, "3.3.0")) {
                    plan.info(
                            DISPLAY,
                            "wrapper scripts are version " + version
                                    + "; consider `mvn wrapper:wrapper` to update them");
                }
            }
        }
    }
}
