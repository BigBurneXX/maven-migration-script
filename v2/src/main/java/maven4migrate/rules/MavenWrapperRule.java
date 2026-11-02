package maven4migrate.rules;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RulePlan;
import maven4migrate.project.PomFile;
import maven4migrate.project.ProjectPaths;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.settings.Settings;
import maven4migrate.version.MavenVersion;

/**
 * Points {@code .mvn/wrapper/maven-wrapper.properties} at the target Maven distribution.
 *
 * <p>Why: the wrapper decides which Maven builds the project; the migration guide lists it as something to update
 * (S5, S8). The repository base URL is kept (it may be a mirror). A {@code distributionSha256Sum} belongs to the old
 * distribution and would make every download fail, so it is removed and a warning asks to add the new checksum.
 * Old wrapper script versions are reported. Subprojects with their own wrapper (built on their own, e.g. per
 * module in CI) are updated as well: a Maven 3 wrapper there cannot read the migrated 4.1.0 POM.
 */
public final class MavenWrapperRule implements Rule {

    private static final Path PROPERTIES = Path.of(".mvn", "wrapper", "maven-wrapper.properties");
    private static final Pattern DISTRIBUTION_URL =
            Pattern.compile("(apache-maven/)([^/\\s]+)(/apache-maven-)([^/\\s]+?)(-bin\\.(?:zip|tar\\.gz))");

    private static final RuleInfo INFO = RuleInfo.required(
            "maven-wrapper",
            "Point the Maven Wrapper at the target Maven 4 distribution",
            "The wrapper decides which Maven version builds the project",
            "S5, S8, S12");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        for (Path properties : wrapperProperties(project)) {
            project.textFile(properties).ifPresent(text -> migrate(properties, text, settings.mavenVersion(), plan));
        }
        return plan.build();
    }

    /** The wrapper properties of the project and of every reactor subproject directory, root first. */
    private static Set<Path> wrapperProperties(ProjectSnapshot project) {
        Set<Path> result = new LinkedHashSet<>();
        result.add(PROPERTIES);
        for (PomFile pom : project.poms()) {
            Path properties = pom.directory().resolve(PROPERTIES).normalize();
            if (pom.inReactor() && ProjectPaths.isInside(properties)) {
                result.add(properties);
            }
        }
        return result;
    }

    private static void migrate(Path properties, String text, String mavenVersion, RulePlan.Builder plan) {
        String display = ProjectPaths.display(properties);
        String lineSeparator = text.contains("\r\n") ? "\r\n" : "\n";
        List<String> lines = Arrays.asList(text.split("\\r?\\n", -1));
        List<String> updated = new ArrayList<>();
        boolean urlChanged = false;
        for (String line : lines) {
            Optional<String> upgraded = upgradedUrlLine(display, line, mavenVersion, plan);
            urlChanged |= upgraded.isPresent();
            updated.add(upgraded.orElse(line));
        }
        if (urlChanged) {
            updated = withoutStaleChecksum(display, updated, mavenVersion, plan);
        }
        reportOldWrapperScripts(display, lines, plan);
        String result = String.join(lineSeparator, updated);
        if (!result.equals(text)) {
            plan.textFile(properties, Optional.of(result));
        }
    }

    private static Optional<String> upgradedUrlLine(
            String display, String line, String mavenVersion, RulePlan.Builder plan) {
        if (!line.trim().startsWith("distributionUrl")) {
            return Optional.empty();
        }
        Matcher matcher = DISTRIBUTION_URL.matcher(line);
        if (!matcher.find() || matcher.group(2).equals(mavenVersion)) {
            return Optional.empty();
        }
        String version = Matcher.quoteReplacement(mavenVersion);
        plan.change(display, "distributionUrl Maven " + matcher.group(2) + " -> " + mavenVersion);
        return Optional.of(matcher.replaceFirst("$1" + version + "$3" + version + "$5"));
    }

    private static List<String> withoutStaleChecksum(
            String display, List<String> lines, String mavenVersion, RulePlan.Builder plan) {
        List<String> result = new ArrayList<>();
        for (String line : lines) {
            if (line.trim().startsWith("distributionSha256Sum")) {
                plan.change(display, "removed distributionSha256Sum (it belonged to the old distribution)");
                plan.warning(
                        display,
                        "add distributionSha256Sum for apache-maven-" + mavenVersion
                                + "-bin.zip again if you verify wrapper downloads");
            } else {
                result.add(line);
            }
        }
        return result;
    }

    private static void reportOldWrapperScripts(String display, List<String> lines, RulePlan.Builder plan) {
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("wrapperVersion=")) {
                String version = trimmed.substring("wrapperVersion=".length()).trim();
                if (MavenVersion.isLower(version, "3.3.0")) {
                    plan.info(
                            display,
                            "wrapper scripts are version " + version
                                    + "; consider `mvn wrapper:wrapper` to update them");
                }
            }
        }
    }
}
