package maven4migrate.rules;

import java.nio.file.Path;
import java.util.Optional;
import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RulePlan;
import maven4migrate.project.PomFile;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.settings.Settings;
import maven4migrate.xml.XmlElement;
import maven4migrate.xml.XmlParseException;
import maven4migrate.xml.XmlParser;

/**
 * Reports core extensions ({@code .mvn/extensions.xml}) and build extensions ({@code <build><extensions>}).
 *
 * <p>Why: extensions hook into Maven internals; the 4.0.0-rc-7 release notes ask users to check with extension
 * authors for Maven 4 support (S3). Report only.
 */
public final class ExtensionsCheck implements Rule {

    private static final Path EXTENSIONS = Path.of(".mvn/extensions.xml");
    private static final String DISPLAY = ".mvn/extensions.xml";

    private static final RuleInfo INFO = RuleInfo.optional(
            "check-extensions",
            "Report core and build extensions",
            "Extensions hook deep into Maven; the release notes ask to verify their Maven 4 support",
            "S3");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        project.textFile(EXTENSIONS).ifPresent(text -> reportCoreExtensions(text, plan));
        for (PomFile pom : project.poms()) {
            Optional<XmlElement> extensions = pom.root().path("build", "extensions");
            extensions.ifPresent(list -> list.children("extension")
                    .forEach(extension -> plan.info(
                            pom.display(),
                            "build extension " + coordinate(extension, "groupId") + ":"
                                    + coordinate(extension, "artifactId")
                                    + " - verify that its version supports Maven 4")));
        }
        return plan.build();
    }

    private static void reportCoreExtensions(String text, RulePlan.Builder plan) {
        try {
            for (XmlElement extension : XmlParser.parse(text).root().children("extension")) {
                plan.info(
                        DISPLAY,
                        "core extension " + coordinate(extension, "groupId") + ":"
                                + coordinate(extension, "artifactId") + ":" + coordinate(extension, "version")
                                + " - verify that this version supports Maven 4");
            }
        } catch (XmlParseException e) {
            plan.warning(DISPLAY, "cannot parse: " + e.getMessage());
        }
    }

    private static String coordinate(XmlElement extension, String name) {
        return extension.childText(name).orElse("null");
    }
}
