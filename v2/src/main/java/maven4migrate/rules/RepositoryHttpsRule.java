package maven4migrate.rules;

import java.util.Map;
import java.util.Optional;
import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RulePlan;
import maven4migrate.project.PomFile;
import maven4migrate.project.Poms;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.settings.Settings;
import maven4migrate.xml.XmlEditor;
import maven4migrate.xml.XmlElement;

/**
 * Switches well-known HTTP repository URLs (Maven Central, repository.apache.org) to their HTTPS URLs and reports
 * every other HTTP repository.
 *
 * <p>Why: HTTP repositories are blocked by default since Maven 3.8.1 (mvnup RepositoryHttpsUpgradeStrategy, S11a).
 * Unlike mvnup, unknown hosts are not rewritten blindly: an internal server may not offer HTTPS, so that is a
 * decision for the user. Covers repositories, plugin repositories and distribution repositories, also in profiles.
 */
public final class RepositoryHttpsRule implements Rule {

    private static final RuleInfo INFO = RuleInfo.required(
            "repository-https",
            "Switch well-known repository URLs to HTTPS",
            "HTTP repositories are blocked since Maven 3.8.1",
            "S11a (RepositoryHttpsUpgradeStrategy)");

    /** mvnup's well-known mappings (without trailing slash). */
    private static final Map<String, String> WELL_KNOWN = Map.of(
            "http://repository.apache.org/snapshots", "https://repository.apache.org/snapshots",
            "http://repository.apache.org/releases", "https://repository.apache.org/releases",
            "http://repo1.maven.org/maven2", "https://repo.maven.apache.org/maven2",
            "http://repo.maven.apache.org/maven2", "https://repo.maven.apache.org/maven2",
            "http://central.maven.org/maven2", "https://repo.maven.apache.org/maven2");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        for (PomFile pom : project.poms()) {
            XmlEditor editor = new XmlEditor(pom.document());
            for (XmlElement repository : Poms.repositories(pom.root())) {
                repository
                        .child("url")
                        .filter(url -> url.text().startsWith("http://"))
                        .ifPresent(url -> upgrade(pom, repository, url, editor, plan));
            }
            if (!editor.isEmpty()) {
                plan.pomText(pom, editor.apply());
            }
        }
        return plan.build();
    }

    private static void upgrade(
            PomFile pom, XmlElement repository, XmlElement url, XmlEditor editor, RulePlan.Builder plan) {
        String current = url.text();
        String key = current.endsWith("/") ? current.substring(0, current.length() - 1) : current;
        String id = repository.childText("id").orElse("(no id)");
        Optional<String> https = Optional.ofNullable(WELL_KNOWN.get(key));
        if (https.isPresent()) {
            editor.setTrimmedText(url, https.get());
            plan.change(pom.display(), "repository " + id + ": " + current + " -> " + https.get());
        } else {
            plan.warning(
                    pom.display(),
                    "repository " + id + " uses " + current + "; HTTP repositories are blocked"
                            + " unless mirrored in settings.xml - switch to HTTPS if the server supports it");
        }
    }
}
