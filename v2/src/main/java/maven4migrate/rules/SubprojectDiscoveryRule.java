package maven4migrate.rules;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RulePlan;
import maven4migrate.project.FileSystemView;
import maven4migrate.project.PomFile;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.settings.Settings;
import maven4migrate.xml.XmlEditor;
import maven4migrate.xml.XmlElement;

/**
 * Removes a {@code <subprojects>} list that Maven 4 would discover by itself.
 *
 * <p>Why: Maven 4 discovers the subprojects of a {@code pom}-packaged 4.1.0 POM that has no explicit list: every
 * direct subdirectory with a {@code pom.xml} (S4, S11b).
 *
 * <p>Only removed when this is guaranteed to give the same reactor: packaging {@code pom}; every entry is a plain
 * directory name; the entries are exactly the subdirectories containing a {@code pom.xml}; no profile declares
 * modules (otherwise discovery would also pick up the profile-only subprojects). The only difference is the order of
 * independent subprojects, reported as a note. Optional ({@code --no-subproject-discovery}); also off with
 * {@code --no-subprojects}.
 */
public final class SubprojectDiscoveryRule implements Rule {

    private static final RuleInfo INFO = RuleInfo.optional(
                    "subproject-discovery",
                    "Remove <subprojects> lists that Maven 4 discovers automatically",
                    "Maven 4 discovers subprojects (direct subdirectories with a pom.xml) of a pom-packaged 4.1.0"
                            + " project",
                    "S4, S11b (DefaultModelBuilder subprojects discovery)")
            .withOptOutFlag("--no-subproject-discovery")
            .requiring(SubprojectsRule.ID);

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        for (PomFile pom : project.poms()) {
            Optional<XmlElement> list = redundantList(pom, project.files());
            if (list.isEmpty()) {
                continue;
            }
            List<String> entries = list.get().children("subproject").stream()
                    .map(XmlElement::text)
                    .toList();
            XmlEditor editor = new XmlEditor(pom.document());
            editor.remove(list.get());
            plan.pomText(pom, editor.apply());
            plan.change(
                    pom.display(),
                    "removed <subprojects> (" + String.join(", ", entries)
                            + "); Maven 4 discovers exactly these subdirectories");
            plan.info(
                    pom.display(),
                    "the build order of subprojects without mutual dependencies may now follow the"
                            + " directory listing instead of the removed list");
        }
        return plan.build();
    }

    private static Optional<XmlElement> redundantList(PomFile pom, FileSystemView files) {
        XmlElement root = pom.root();
        Optional<XmlElement> list = root.child("subprojects");
        if (list.isEmpty()
                || !root.childText("packaging").map("pom"::equals).orElse(false)
                || hasProfileModules(root)) {
            return Optional.empty();
        }
        List<String> entries =
                list.get().children("subproject").stream().map(XmlElement::text).toList();
        boolean simple = !entries.isEmpty()
                && list.get().elements().size() == entries.size()
                && entries.stream().allMatch(SubprojectDiscoveryRule::isPlainDirectoryName)
                && new HashSet<>(entries).size() == entries.size();
        if (!simple || !directoriesWithPom(pom, files).equals(new TreeSet<>(entries))) {
            return Optional.empty();
        }
        return list;
    }

    private static boolean hasProfileModules(XmlElement root) {
        return root.child("profiles")
                .map(profiles -> profiles.children("profile").stream()
                        .anyMatch(p -> p.child("modules").isPresent()
                                || p.child("subprojects").isPresent()))
                .orElse(false);
    }

    private static boolean isPlainDirectoryName(String entry) {
        return entry.matches("[^/\\\\$]+") && !entry.equals(".") && !entry.equals("..");
    }

    private static Set<String> directoriesWithPom(PomFile pom, FileSystemView files) {
        Set<String> names = new TreeSet<>();
        for (Path child : files.list(pom.directory())) {
            if (files.isDirectory(child) && files.isFile(child.resolve("pom.xml"))) {
                names.add(child.getFileName().toString());
            }
        }
        return names;
    }
}
