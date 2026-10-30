package maven4migrate.rules;

import java.util.List;
import java.util.Optional;
import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RulePlan;
import maven4migrate.project.PomFile;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.settings.Settings;
import maven4migrate.version.VersionRange;
import maven4migrate.xml.XmlElement;

/**
 * Reports profiles whose {@code <activation><jdk>} can never match a Java 17+ runtime.
 *
 * <p>Why: Maven 4 runs on Java 17 or newer (S4), so a profile for {@code 1.8} or {@code [1.8,11)} is dead code.
 * Deleting it is a judgment call (it may document history), so this is report only. A prefix like {@code 1.8}
 * matches Java versions starting with that text (S11n); ranges are evaluated; negations are ignored.
 */
public final class JdkProfilesCheck implements Rule {

    private static final RuleInfo INFO = RuleInfo.optional(
            "check-jdk-profiles",
            "Report profiles whose JDK activation can never match on Java 17+",
            "Maven 4 runs on Java 17+, so profiles for older JDKs are dead",
            "S4, S11n");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        for (PomFile pom : project.poms()) {
            List<XmlElement> profiles =
                    pom.root().child("profiles").map(p -> p.children("profile")).orElse(List.of());
            for (XmlElement profile : profiles) {
                Optional<String> jdk = profile.path("activation", "jdk").map(XmlElement::text);
                if (jdk.isPresent() && !jdk.get().isEmpty() && !jdk.get().startsWith("!") && isDead(jdk.get())) {
                    plan.info(
                            pom.display(),
                            "profile '" + profile.childText("id").orElse("null") + "' (activation jdk " + jdk.get()
                                    + ") can never activate: Maven 4 runs on Java 17+");
                }
            }
        }
        return plan.build();
    }

    private static boolean isDead(String jdk) {
        Optional<VersionRange> range =
                jdk.startsWith("[") || jdk.startsWith("(") ? VersionRange.parse(jdk) : Optional.empty();
        for (int feature = 17; feature <= 40; feature++) {
            String javaVersion = feature + ".0.1";
            boolean matches = range.map(r -> r.contains(javaVersion)).orElseGet(() -> javaVersion.startsWith(jdk));
            if (matches) {
                return false;
            }
        }
        return range.isPresent() || !jdk.contains("$");
    }
}
