package maven4migrate.rules;

import java.util.Optional;
import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RulePlan;
import maven4migrate.project.PomFile;
import maven4migrate.project.Poms;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.settings.Settings;
import maven4migrate.version.MavenVersion;
import maven4migrate.version.VersionRange;
import maven4migrate.xml.XmlEditor;
import maven4migrate.xml.XmlElement;

/**
 * Widens maven-enforcer-plugin {@code requireMavenVersion} and {@code requireJavaVersion} ranges that exclude the
 * target Maven version or the target Java release.
 *
 * <p>Why: the migration guide lists the enforcer's Maven version rule as something to update (S5); a range like
 * {@code [3.6.3,4)} fails every Maven 4 build (mvnup EnforcerVersionRangeStrategy widens it to {@code 5}, S11a).
 * {@code 4.0.0-rc-7} is technically inside {@code [x,4)}, so both the RC and the GA version {@code 4.0.0} are checked.
 *
 * <p>Fix: the upper bound of the last range becomes {@code 5)} for Maven and unbounded for Java. Plain minimum
 * versions that exclude the target, ranges whose lower bound is above the target, and values with expressions are
 * reported instead. Expressions are first resolved with the project's properties (as Maven interpolates plugin
 * configuration, S11g); only values that stay unresolved or resolve to an excluding range are reported.
 */
public final class EnforcerRangesRule implements Rule {

    private static final RuleInfo INFO = RuleInfo.required(
            "enforcer-ranges",
            "Widen requireMavenVersion/requireJavaVersion ranges that exclude the targets",
            "An enforcer range with an upper bound below Maven 4 (or the target Java) fails every build",
            "S5, S11a (EnforcerVersionRangeStrategy), S11g (DefaultModelInterpolator)");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        for (PomFile pom : project.poms()) {
            XmlEditor editor = new XmlEditor(pom.document());
            for (XmlElement plugin : Poms.plugins(pom.root(), "org.apache.maven.plugins:maven-enforcer-plugin")) {
                plugin.descendantsAndSelf()
                        .filter(e -> e.name().equals("requireMavenVersion")
                                || e.name().equals("requireJavaVersion"))
                        .forEach(rule -> rule.child("version")
                                .ifPresent(version -> widen(project, pom, rule, version, settings, editor, plan)));
            }
            if (!editor.isEmpty()) {
                plan.pomText(pom, editor.apply());
            }
        }
        return plan.build();
    }

    private static void widen(
            ProjectSnapshot project,
            PomFile pom,
            XmlElement rule,
            XmlElement version,
            Settings settings,
            XmlEditor editor,
            RulePlan.Builder plan) {
        boolean maven = rule.name().equals("requireMavenVersion");
        String target = maven ? "Maven " + settings.mavenVersion() : "Java " + settings.javaVersion();
        String probe = maven ? settings.mavenVersion() : String.valueOf(settings.javaVersion());
        String specification = version.text();
        // Maven interpolates plugin configuration with the project's properties before the enforcer sees it.
        String resolved = project.index().resolve(pom, specification);
        Optional<VersionRange> range = VersionRange.parse(resolved);
        if (range.isEmpty()) {
            if (!specification.isEmpty()) {
                plan.warning(
                        pom.display(),
                        "cannot evaluate " + rule.name() + " '" + specification + "'; make sure it allows " + target);
            }
            return;
        }
        if (allows(range.get(), maven, settings)) {
            return;
        }
        if (!resolved.equals(specification)) {
            plan.warning(
                    pom.display(),
                    rule.name() + " '" + specification + "' resolves to '" + resolved + "', which excludes " + target
                            + "; change the property it uses");
            return;
        }
        if (range.get().isPlainMinimum()) {
            plan.warning(
                    pom.display(), rule.name() + " requires at least " + specification + ", which excludes " + target);
            return;
        }
        VersionRange.Part last = range.get().parts().get(range.get().parts().size() - 1);
        if (!last.lower().isEmpty() && MavenVersion.compare(probe, last.lower()) < 0) {
            plan.warning(
                    pom.display(),
                    rule.name() + " '" + specification + "' requires a newer version than " + target
                            + "; left unchanged");
            return;
        }
        String widened =
                maven ? range.get().withLastUpperBound("5", false) : range.get().withLastUpperBound("", false);
        editor.setTrimmedText(version, widened);
        plan.change(pom.display(), rule.name() + " " + specification + " -> " + widened + " (excluded " + target + ")");
    }

    /** Whether the range contains the target Maven (RC and GA) or Java version. */
    private static boolean allows(VersionRange range, boolean maven, Settings settings) {
        return maven
                ? range.contains(settings.mavenVersion()) && range.contains(settings.mavenReleaseVersion())
                : range.contains(String.valueOf(settings.javaVersion()));
    }
}
