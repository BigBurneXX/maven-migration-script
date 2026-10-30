package maven4migrate.settings;

import java.nio.file.Path;
import java.util.Set;

/**
 * Everything the user decided on the command line. Immutable; passed to every rule.
 *
 * @param projectDirectory the project to migrate (absolute, normalised)
 * @param dryRun when true nothing is written
 * @param format output format of the change log
 * @param mavenVersion target Maven version, e.g. {@code 4.0.0-rc-7}
 * @param javaVersion target Java release, e.g. {@code 21}
 * @param keepSourceTarget raise source/target but do not convert them to {@code release}
 * @param minimalPluginUpgrades raise plugins only to the Maven 4 minimum, not to Maven 4's default versions
 * @param disabledRules ids of rules switched off by the user
 */
public record Settings(
        Path projectDirectory,
        boolean dryRun,
        OutputFormat format,
        String mavenVersion,
        int javaVersion,
        boolean keepSourceTarget,
        boolean minimalPluginUpgrades,
        Set<String> disabledRules) {

    /** The latest Maven 4 release on 2026-10-22 (no GA 4.0.0 exists yet); see SOURCES.md S1, S2. */
    public static final String DEFAULT_MAVEN_VERSION = "4.0.0-rc-7";

    /** Default target Java release (task decision). */
    public static final int DEFAULT_JAVA_VERSION = 21;

    /** Copies the set of disabled rules. */
    public Settings {
        disabledRules = Set.copyOf(disabledRules);
    }

    /** Settings with all defaults for the given project; convenient for tests. */
    public static Settings defaults(Path projectDirectory) {
        return new Settings(
                projectDirectory,
                false,
                OutputFormat.TEXT,
                DEFAULT_MAVEN_VERSION,
                DEFAULT_JAVA_VERSION,
                false,
                false,
                Set.of());
    }

    /** The target Maven version without qualifier, e.g. {@code 4.0.0} for {@code 4.0.0-rc-7}. */
    public String mavenReleaseVersion() {
        return mavenVersion.replaceFirst("-.*$", "");
    }
}
