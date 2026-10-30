package maven4migrate.project;

import java.nio.charset.CharacterCodingException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import maven4migrate.report.Finding;
import maven4migrate.report.Severity;
import maven4migrate.util.MigrationException;
import maven4migrate.xml.XmlDocument;
import maven4migrate.xml.XmlElement;
import maven4migrate.xml.XmlParseException;
import maven4migrate.xml.XmlParser;

/**
 * Discovers and reads all POMs of a project, the same way Maven builds its reactor.
 *
 * <ol>
 *   <li>Start with {@code pom.xml} of the project directory.
 *   <li>Follow {@code <modules>}/{@code <subprojects>} of the project and all profiles (breadth first). A
 *       {@code pom}-packaged model 4.1.0 POM without such a list gets Maven 4's implicit discovery: every direct
 *       subdirectory containing a {@code pom.xml} (S11b). This makes re-running on a migrated project work.
 *   <li>Add parent POMs inside the project that are referenced only through {@code relativePath}; they are migrated
 *       too but are not reactor projects.
 * </ol>
 *
 * <p>Pure apart from reading through the {@link FileSystemView}. Entries with expressions, outside the project or
 * pointing at nothing are reported as findings (rule id {@code discovery}). Unreadable or malformed POMs abort the
 * migration with a {@link MigrationException} before anything is changed.
 */
public final class ProjectReader {

    /** Pseudo rule id used for findings produced while reading the project. */
    public static final String DISCOVERY = "discovery";

    /**
     * The result of reading a project.
     *
     * @param snapshot the initial snapshot
     * @param findings problems found during discovery
     */
    public record Result(ProjectSnapshot snapshot, List<Finding> findings) {}

    private final FileSystemView files;
    private final List<PomFile> poms = new ArrayList<>();
    private final List<Finding> findings = new ArrayList<>();

    private ProjectReader(FileSystemView files) {
        this.files = files;
    }

    /**
     * Reads the project.
     *
     * @param rootDisplay absolute project directory, only used in reports
     * @param files read-only view of the project directory
     * @throws MigrationException if there is no root POM or a POM cannot be read or parsed
     */
    public static Result read(String rootDisplay, FileSystemView files) {
        ProjectReader reader = new ProjectReader(files);
        Path rootPom = Path.of("pom.xml");
        if (!files.isFile(rootPom)) {
            throw new MigrationException("no pom.xml in " + rootDisplay);
        }
        reader.discoverReactor(rootPom);
        reader.addParentsInsideProject();
        boolean mvnExisted = files.isDirectory(Path.of(".mvn"));
        ProjectSnapshot snapshot = new ProjectSnapshot(rootDisplay, reader.poms, Map.of(), files, mvnExisted);
        return new Result(snapshot, List.copyOf(reader.findings));
    }

    private void discoverReactor(Path rootPom) {
        Deque<Path> queue = new ArrayDeque<>();
        queue.add(rootPom);
        Set<Path> seen = new HashSet<>();
        while (!queue.isEmpty()) {
            Path path = queue.poll();
            if (!seen.add(path)) {
                continue;
            }
            PomFile pom = load(path, true);
            List<String> entries = Poms.subprojectEntries(pom.root());
            if (entries.isEmpty()) {
                entries = implicitSubprojects(pom);
            }
            for (String entry : entries) {
                resolveSubproject(pom, entry).ifPresent(queue::add);
            }
        }
    }

    private Optional<Path> resolveSubproject(PomFile pom, String entry) {
        if (entry.contains("${")) {
            findings.add(new Finding(
                    pom.display(),
                    DISCOVERY,
                    Severity.INFO,
                    "subproject path '" + entry
                            + "' contains a property expression; it was not migrated - run the script on it"
                            + " separately if needed"));
            return Optional.empty();
        }
        Path target = pom.directory().resolve(entry).normalize();
        if (files.isDirectory(target)) {
            target = target.resolve("pom.xml");
        }
        if (!ProjectPaths.isInside(target)) {
            findings.add(new Finding(
                    pom.display(),
                    DISCOVERY,
                    Severity.WARNING,
                    "subproject '" + entry + "' lies outside the project directory and was not migrated"));
            return Optional.empty();
        }
        if (!files.isFile(target)) {
            findings.add(new Finding(
                    pom.display(),
                    DISCOVERY,
                    Severity.WARNING,
                    "subproject '" + entry + "' does not exist (no POM found)"));
            return Optional.empty();
        }
        return Optional.of(target);
    }

    /** Maven 4 subproject discovery for pom-packaged 4.1.0 POMs without an explicit list (S11b). */
    private List<String> implicitSubprojects(PomFile pom) {
        XmlElement root = pom.root();
        if (!Poms.isModel410(root)
                || !root.childText("packaging").map("pom"::equals).orElse(false)) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        for (Path child : files.list(pom.directory())) {
            if (files.isDirectory(child) && files.isFile(child.resolve("pom.xml"))) {
                names.add(child.getFileName().toString());
            }
        }
        names.sort(String::compareTo);
        return names;
    }

    private void addParentsInsideProject() {
        for (int i = 0; i < poms.size(); i++) {
            PomFile pom = poms.get(i);
            Optional<Path> parentPath = PomIndex.parentPomPath(pom, files);
            if (parentPath.isEmpty() || !ProjectPaths.isInside(parentPath.get()) || isLoaded(parentPath.get())) {
                continue;
            }
            Optional<XmlElement> parentRoot = peekRoot(parentPath.get());
            Optional<String> declaredArtifactId =
                    pom.root().path("parent", "artifactId").map(XmlElement::text);
            boolean matches = parentRoot
                    .filter(r -> r.name().equals("project"))
                    .map(r -> declaredArtifactId
                            .map(a -> a.equals(r.childText("artifactId").orElse(null)))
                            .orElse(true))
                    .orElse(false);
            if (matches) {
                load(parentPath.get(), false);
            }
        }
    }

    private boolean isLoaded(Path path) {
        return poms.stream().anyMatch(p -> p.path().equals(path));
    }

    private Optional<XmlElement> peekRoot(Path path) {
        return files.read(path).flatMap(bytes -> {
            try {
                return Optional.of(XmlParser.parse(TextEncoding.detect(bytes).decode(bytes))
                        .root());
            } catch (XmlParseException | CharacterCodingException | IllegalArgumentException e) {
                return Optional.empty();
            }
        });
    }

    private PomFile load(Path path, boolean inReactor) {
        Optional<PomFile> existing =
                poms.stream().filter(p -> p.path().equals(path)).findFirst();
        if (existing.isPresent()) {
            return existing.get();
        }
        String display = ProjectPaths.display(path);
        byte[] bytes = files.read(path).orElseThrow(() -> new MigrationException("cannot read " + display));
        TextEncoding encoding;
        try {
            encoding = TextEncoding.detect(bytes);
        } catch (IllegalArgumentException e) {
            throw new MigrationException(e.getMessage() + " in " + display, e);
        }
        XmlDocument document = parse(display, bytes, encoding);
        if (!document.root().name().equals("project")) {
            throw new MigrationException(
                    display + " is not a POM (root element <" + document.root().name() + ">)");
        }
        PomFile pom = new PomFile(path, document, encoding, inReactor);
        poms.add(pom);
        return pom;
    }

    private static XmlDocument parse(String display, byte[] bytes, TextEncoding encoding) {
        String text;
        try {
            text = encoding.decode(bytes);
        } catch (CharacterCodingException e) {
            throw new MigrationException("cannot decode " + display + " as " + encoding.charset() + ": " + e, e);
        }
        try {
            return XmlParser.parse(text);
        } catch (XmlParseException e) {
            throw new MigrationException("cannot parse " + display + ": " + e.getMessage(), e);
        }
    }
}
