package maven4migrate.rules;

import java.nio.file.Path;
import java.util.Optional;
import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RulePlan;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.settings.Settings;

/**
 * Renames {@code .mvn/maven.properties} to {@code .mvn/maven-user.properties}.
 *
 * <p>Why: Maven 4.0.0-rc-7 warns "Loading deprecated properties file ... Please rename to 'maven-user.properties'.
 * Support for 'maven.properties' will be removed in Maven 4.1.0." (S11t {@code BaseParser}, observed in S12). If
 * both files exist, the user has to merge them; that is reported.
 */
public final class MavenPropertiesFileRule implements Rule {

    /** The deprecated file. */
    static final Path DEPRECATED = Path.of(".mvn/maven.properties");
    /** The file Maven 4 reads project user properties from. */
    static final Path USER_PROPERTIES = Path.of(".mvn/maven-user.properties");

    private static final RuleInfo INFO = RuleInfo.required(
            "maven-properties-file",
            "Rename the deprecated .mvn/maven.properties to .mvn/maven-user.properties",
            "Maven 4 warns that .mvn/maven.properties is deprecated and will no longer be read in Maven 4.1.0",
            "S11t (BaseParser), S11l, S12");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        Optional<String> deprecated = project.textFile(DEPRECATED);
        if (deprecated.isEmpty()) {
            return plan.build();
        }
        if (project.textFile(USER_PROPERTIES).isPresent()) {
            plan.warning(
                    ".mvn/maven.properties",
                    "both .mvn/maven.properties and .mvn/maven-user.properties exist;"
                            + " merge maven.properties into maven-user.properties manually");
            return plan.build();
        }
        plan.textFile(USER_PROPERTIES, deprecated);
        plan.textFile(DEPRECATED, Optional.empty());
        plan.change(".mvn/maven.properties", "renamed to .mvn/maven-user.properties (maven.properties is deprecated)");
        return plan.build();
    }
}
