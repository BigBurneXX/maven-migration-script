package maven4migrate.rules;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RulePlan;
import maven4migrate.project.FileSystemView;
import maven4migrate.project.PomFile;
import maven4migrate.project.PomIndex;
import maven4migrate.project.PomInfo;
import maven4migrate.project.Poms;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.settings.Settings;
import maven4migrate.xml.XmlElement;

/**
 * Reports files in filtered resource directories that are not valid UTF-8 (typically binaries).
 *
 * <p>Why: model 4.1.0 defaults {@code project.build.sourceEncoding} to UTF-8 (S11d) and filtering a binary file as
 * UTF-8 fails (mvnup ResourceFilteringStrategy, S11a). The fix (exclude the files from filtering or add their
 * extensions to {@code nonFilteredFileExtensions}) depends on the project, so this is report only. Skipped if the
 * project sets a non-UTF-8 source encoding. Extensions already excluded (and jpg/jpeg/gif/bmp/png, excluded by
 * default) are ignored; at most 5 files are listed per directory.
 */
public final class FilteredResourcesCheck implements Rule {

    private static final Set<String> DEFAULT_NON_FILTERED = Set.of("jpg", "jpeg", "gif", "bmp", "png");
    private static final int MAX_FILES_SCANNED = 5000;
    private static final int MAX_FILES_REPORTED = 5;

    private static final RuleInfo INFO = RuleInfo.optional(
            "check-filtered-resources",
            "Report non-UTF-8 files in filtered resource directories",
            "Model 4.1.0 defaults project.build.sourceEncoding to UTF-8; filtering non-UTF-8 files fails",
            "S11d, S11a (ResourceFilteringStrategy)");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        PomIndex index = project.index();
        for (PomFile pom : project.poms()) {
            if (usesOtherEncoding(index, pom)) {
                continue;
            }
            Set<String> excluded = nonFilteredExtensions(index.info(pom));
            for (XmlElement resource : filteredResources(pom)) {
                check(project.files(), pom, resource, excluded, plan);
            }
        }
        return plan.build();
    }

    private static boolean usesOtherEncoding(PomIndex index, PomFile pom) {
        Optional<String> encoding =
                index.property(pom, "project.build.sourceEncoding").map(e -> index.resolve(pom, e));
        return encoding.map(e -> !e.equalsIgnoreCase("UTF-8") && !e.contains("${"))
                .orElse(false);
    }

    private static Set<String> nonFilteredExtensions(PomInfo pom) {
        Set<String> extensions = new HashSet<>(DEFAULT_NON_FILTERED);
        for (PomInfo info = pom; info != null; info = info.parent()) {
            for (XmlElement plugin : Poms.plugins(info.pom().root(), false)) {
                plugin.descendantsAndSelf()
                        .filter(e -> e.name().equals("nonFilteredFileExtension"))
                        .forEach(e -> extensions.add(e.text().toLowerCase(Locale.ROOT)));
            }
        }
        return extensions;
    }

    /** {@code <resource>}/{@code <testResource>} elements with filtering enabled, of the project and profiles. */
    private static List<XmlElement> filteredResources(PomFile pom) {
        List<XmlElement> resources = new ArrayList<>();
        for (XmlElement base : Poms.bases(pom.root())) {
            base.child("build").ifPresent(build -> {
                build.child("resources").ifPresent(r -> resources.addAll(r.children("resource")));
                build.child("testResources").ifPresent(r -> resources.addAll(r.children("testResource")));
            });
        }
        return resources.stream()
                .filter(r -> r.childText("filtering").map("true"::equals).orElse(false)
                        && r.child("directory").isPresent())
                .toList();
    }

    private static void check(
            FileSystemView files, PomFile pom, XmlElement resource, Set<String> excluded, RulePlan.Builder plan) {
        String directory = resource.childText("directory")
                .orElseThrow()
                .replace("${project.basedir}/", "")
                .replace("${basedir}/", "");
        if (directory.contains("${")) {
            return;
        }
        List<String> invalid =
                nonUtf8Files(files, pom.directory().resolve(directory).normalize(), excluded);
        if (!invalid.isEmpty()) {
            plan.warning(
                    pom.display(),
                    "filtered resource directory " + directory + " contains files that are not"
                            + " valid UTF-8 (" + String.join(", ", invalid)
                            + "); Maven 4 filters as UTF-8 - exclude them from"
                            + " filtering or list their extensions in nonFilteredFileExtensions");
        }
    }

    private static List<String> nonUtf8Files(FileSystemView files, Path directory, Set<String> excluded) {
        List<String> invalid = new ArrayList<>();
        if (!files.isDirectory(directory)) {
            return invalid;
        }
        for (Path file :
                files.walk(directory, 20).stream().limit(MAX_FILES_SCANNED).toList()) {
            if (excluded.contains(extension(file)) || isUtf8(files.read(file).orElse(new byte[0]))) {
                continue;
            }
            invalid.add(directory.relativize(file).toString().replace('\\', '/'));
            if (invalid.size() >= MAX_FILES_REPORTED) {
                break;
            }
        }
        return invalid;
    }

    private static String extension(Path file) {
        String name = file.getFileName().toString();
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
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
}
