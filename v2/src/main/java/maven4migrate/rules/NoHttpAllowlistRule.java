package maven4migrate.rules;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RulePlan;
import maven4migrate.project.PomFile;
import maven4migrate.project.Poms;
import maven4migrate.project.ProjectPaths;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.settings.Settings;
import maven4migrate.xml.XmlDocument;
import maven4migrate.xml.XmlEditor;
import maven4migrate.xml.XmlElement;
import maven4migrate.xml.XmlParseException;
import maven4migrate.xml.XmlParser;

/**
 * Allows the model 4.1.0 POM namespace in nohttp checkstyle configurations of the project.
 *
 * <p>Why: nohttp ({@code io.spring.nohttp:nohttp-checkstyle}, latest release 0.0.11) rejects every {@code http://}
 * URL not on its built-in allowlist, which contains {@code http://maven.apache.org/POM/4.0.0} but not the 4.1.0
 * namespace that {@code model-version} writes (S21). A project that runs nohttp over its POMs fails in
 * {@code validate} after the migration. NoHttpCheck's {@code allowlist} property adds patterns to the built-in list.
 *
 * <p>Fix: for each {@code maven-checkstyle-plugin} with a nohttp dependency whose {@code configLocation} is a file in
 * the project, a {@code <property name="allowlist">} with the 4.1.0 pattern is added to every NoHttpCheck module that
 * has no allowlist yet. Existing allowlists, classpath/URL/out-of-project configurations and files that cannot be
 * read are reported instead. Only runs when a POM of the project uses model 4.1.0.
 */
public final class NoHttpAllowlistRule implements Rule {

    /** The allowlist pattern that is added (same style as nohttp's built-in 4.0.0 entry). */
    static final String PATTERN = "^http://maven\\.apache\\.org/POM/4\\.1\\.0.*";

    private static final RuleInfo INFO = RuleInfo.optional(
            "nohttp-allowlist",
            "Allow the POM 4.1.0 namespace in nohttp checkstyle configurations",
            "nohttp's built-in allowlist only knows http://maven.apache.org/POM/4.0.0; the build fails otherwise",
            "S21");

    private static final String CHECKSTYLE = "org.apache.maven.plugins:maven-checkstyle-plugin";
    private static final String NOHTTP = "io.spring.nohttp:nohttp-checkstyle";
    private static final Set<String> CHECK_NAMES =
            Set.of("io.spring.nohttp.checkstyle.check.NoHttpCheck", "NoHttpCheck", "NoHttp");
    private static final Set<String> ALLOWLIST_PROPERTIES =
            Set.of("allowlist", "allowlistFileName", "whitelist", "whitelistFileName");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        if (project.poms().stream().noneMatch(pom -> Poms.isModel410(pom.root()))) {
            return plan.build();
        }
        Set<Path> done = new HashSet<>();
        for (PomFile pom : project.poms()) {
            for (XmlElement plugin : Poms.plugins(pom.root(), CHECKSTYLE)) {
                if (usesNoHttp(plugin)) {
                    configLocations(plugin, pom, project)
                            .forEach(location -> allow(project, pom, location, done, plan));
                }
            }
        }
        return plan.build();
    }

    private static boolean usesNoHttp(XmlElement plugin) {
        return plugin.child("dependencies").map(d -> d.children("dependency")).orElse(List.of()).stream()
                .anyMatch(dependency -> Poms.dependencyCoordinates(dependency).equals(NOHTTP));
    }

    /**
     * The resolved {@code configLocation}s of the plugin. Without one, checkstyle uses its built-in
     * {@code sun_checks.xml}, which does not contain NoHttpCheck.
     */
    private static List<String> configLocations(XmlElement plugin, PomFile pom, ProjectSnapshot project) {
        return Poms.configurations(plugin).stream()
                .flatMap(configuration -> configuration.childText("configLocation").stream())
                .map(location -> project.index().resolve(pom, withoutBasedir(location.trim())))
                .toList();
    }

    /** Relative file locations are found relative to the project directory, so the prefix is redundant. */
    private static String withoutBasedir(String location) {
        for (String prefix : List.of("${project.basedir}/", "${basedir}/")) {
            if (location.startsWith(prefix)) {
                return location.substring(prefix.length());
            }
        }
        return location;
    }

    /** The location as a path inside the project, or empty for URLs, classpath resources and outside paths. */
    private static Optional<Path> projectFile(PomFile pom, String location) {
        if (location.isEmpty() || location.contains("${") || location.contains(":")) {
            return Optional.empty();
        }
        try {
            Path path = pom.directory().resolve(location).normalize();
            return path.isAbsolute() || path.startsWith("..") ? Optional.empty() : Optional.of(path);
        } catch (InvalidPathException e) {
            return Optional.empty();
        }
    }

    private static void allow(
            ProjectSnapshot project, PomFile pom, String location, Set<Path> done, RulePlan.Builder plan) {
        Optional<Path> projectFile = projectFile(pom, location);
        if (projectFile.isEmpty()) {
            plan.warning(
                    pom.display(), "nohttp configuration '" + location + "' is not a file in the project; " + hint());
            return;
        }
        Path path = projectFile.get();
        if (!done.add(path)) {
            return;
        }
        Optional<XmlDocument> document = readXml(project, path);
        if (document.isEmpty()) {
            plan.warning(
                    pom.display(), "cannot read nohttp configuration " + ProjectPaths.display(path) + "; " + hint());
            return;
        }
        XmlEditor editor = new XmlEditor(document.get());
        document.get()
                .root()
                .descendantsAndSelf()
                .filter(NoHttpAllowlistRule::isNoHttpCheck)
                .forEach(module -> addPattern(module, path, editor, plan));
        if (!editor.isEmpty()) {
            plan.textFile(path, Optional.of(editor.apply()));
        }
    }

    private static void addPattern(XmlElement module, Path path, XmlEditor editor, RulePlan.Builder plan) {
        String file = ProjectPaths.display(path);
        Optional<XmlElement> existing = module.children("property").stream()
                .filter(p -> ALLOWLIST_PROPERTIES.contains(p.attribute("name").orElse("")))
                .findFirst();
        if (existing.isPresent()) {
            String value = existing.get().attribute("value").orElse("");
            if (!value.contains("POM/4\\.1\\.0") && !value.contains("POM/4.1.0")) {
                plan.warning(
                        file,
                        "NoHttpCheck already has an "
                                + existing.get().attribute("name").orElse("") + " property; " + hint());
            }
            return;
        }
        editor.append(module, "<property name=\"allowlist\" value=\"" + PATTERN + "\"/>");
        plan.change(
                file,
                "added allowlist " + PATTERN + " to NoHttpCheck (nohttp only allows the 4.0.0 POM"
                        + " namespace by default)");
    }

    private static boolean isNoHttpCheck(XmlElement element) {
        return element.name().equals("module")
                && CHECK_NAMES.contains(element.attribute("name").orElse(""));
    }

    private static Optional<XmlDocument> readXml(ProjectSnapshot project, Path path) {
        Optional<byte[]> bytes = project.files().read(path);
        if (bytes.isEmpty() || !isUtf8(bytes.get())) {
            return Optional.empty();
        }
        Optional<String> text = project.textFile(path);
        if (text.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(XmlParser.parse(text.get()));
        } catch (XmlParseException e) {
            return Optional.empty();
        }
    }

    private static boolean isUtf8(byte[] bytes) {
        try {
            StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes));
            return true;
        } catch (CharacterCodingException e) {
            return false;
        }
    }

    private static String hint() {
        return "allow the 4.1.0 POM namespace with <property name=\"allowlist\" value=\"" + PATTERN
                + "\"/> in NoHttpCheck, or the build fails on http://maven.apache.org/POM/4.1.0";
    }
}
