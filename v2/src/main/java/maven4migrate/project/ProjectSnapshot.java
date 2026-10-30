package maven4migrate.project;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import maven4migrate.util.MigrationException;
import maven4migrate.util.Nullable;
import maven4migrate.xml.XmlDocument;
import maven4migrate.xml.XmlElement;
import maven4migrate.xml.XmlParseException;
import maven4migrate.xml.XmlParser;

/**
 * The complete state of a project at one point of the migration: every POM (parsed) and every non-POM text file
 * that a rule read or changed (e.g. {@code .mvn/maven.config}).
 *
 * <p>Snapshots are immutable. Rules receive one and return a plan; the engine creates the next snapshot with
 * {@link #withPomText} / {@link #withTextFile}. Comparing the first and the last snapshot yields the files to write.
 *
 * <p>Other files are read lazily and read-only through the {@link FileSystemView}.
 */
public final class ProjectSnapshot {

    private final String rootDisplay;
    private final List<PomFile> poms;
    private final Map<Path, Optional<String>> textFiles;
    private final FileSystemView files;
    private final boolean mvnDirectoryExisted;
    private final Map<Path, Optional<XmlElement>> foreignPomCache;
    private @Nullable PomIndex index;

    /**
     * Creates a snapshot.
     *
     * @param rootDisplay absolute path of the project directory, used only in reports
     * @param poms all POMs in discovery order; the first one is the root POM
     * @param textFiles non-POM text files whose content is known or changed (empty optional = file absent)
     * @param files read-only view of the project directory
     * @param mvnDirectoryExisted whether {@code .mvn/} existed before the migration started
     */
    public ProjectSnapshot(
            String rootDisplay,
            List<PomFile> poms,
            Map<Path, Optional<String>> textFiles,
            FileSystemView files,
            boolean mvnDirectoryExisted) {
        if (poms.isEmpty()) {
            throw new IllegalArgumentException("a project has at least one POM");
        }
        this.rootDisplay = rootDisplay;
        this.poms = List.copyOf(poms);
        this.textFiles = Map.copyOf(textFiles);
        this.files = files;
        this.mvnDirectoryExisted = mvnDirectoryExisted;
        this.foreignPomCache = new HashMap<>();
    }

    /** Absolute path of the project directory as shown in reports. */
    public String rootDisplay() {
        return rootDisplay;
    }

    /** All POMs in discovery order (root first). */
    public List<PomFile> poms() {
        return poms;
    }

    /** The root POM ({@code pom.xml} of the project directory). */
    public PomFile rootPom() {
        return poms.get(0);
    }

    /** The project POM at the given relative path, if it is part of the migration. */
    public Optional<PomFile> pom(Path relativePath) {
        Path normalized = relativePath.normalize();
        return poms.stream().filter(p -> p.path().equals(normalized)).findFirst();
    }

    /** Read-only access to all other files. */
    public FileSystemView files() {
        return files;
    }

    /** Whether {@code .mvn/} existed before the migration started. */
    public boolean mvnDirectoryExisted() {
        return mvnDirectoryExisted;
    }

    /** Non-POM text files that were changed or read through {@link #textFile}, keyed by relative path. */
    public Map<Path, Optional<String>> knownTextFiles() {
        return textFiles;
    }

    /**
     * The current content of a non-POM text file (UTF-8): the changed content if a rule changed it, otherwise the
     * file on disk; empty if it does not exist (or was deleted by a rule).
     */
    public Optional<String> textFile(Path relativePath) {
        Path normalized = relativePath.normalize();
        Optional<String> known = textFiles.get(normalized);
        if (known != null) {
            return known;
        }
        Optional<byte[]> bytes = files.read(normalized);
        if (bytes.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(decodeUtf8(bytes.get()));
        } catch (CharacterCodingException e) {
            throw new MigrationException("cannot read " + ProjectPaths.display(normalized) + " as UTF-8", e);
        }
    }

    /**
     * The root element of a POM that is not part of the migration (e.g. an external parent next to the project),
     * read-only; empty if it does not exist or cannot be parsed.
     */
    public Optional<XmlElement> foreignPomRoot(Path relativePath) {
        return foreignPomCache.computeIfAbsent(
                relativePath.normalize(),
                path -> files.read(path).flatMap(bytes -> {
                    try {
                        return Optional.of(
                                XmlParser.parse(TextEncoding.detect(bytes).decode(bytes))
                                        .root());
                    } catch (XmlParseException | CharacterCodingException | IllegalArgumentException e) {
                        return Optional.empty();
                    }
                }));
    }

    private static String decodeUtf8(byte[] bytes) throws CharacterCodingException {
        return StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString();
    }

    /** Coordinates, inheritance and properties of all POMs of this snapshot (computed once per snapshot). */
    public PomIndex index() {
        PomIndex result = index;
        if (result == null) {
            result = PomIndex.of(this);
            index = result;
        }
        return result;
    }

    /**
     * A snapshot in which the POM at {@code path} has the given text.
     *
     * @throws MigrationException if the text is not well-formed (a rule produced broken XML)
     */
    public ProjectSnapshot withPomText(Path path, String text, String ruleId) {
        List<PomFile> updated = new ArrayList<>(poms.size());
        for (PomFile pom : poms) {
            if (pom.path().equals(path) && !pom.text().equals(text)) {
                updated.add(pom.withDocument(parse(pom, text, ruleId)));
            } else {
                updated.add(pom);
            }
        }
        return new ProjectSnapshot(rootDisplay, updated, textFiles, files, mvnDirectoryExisted);
    }

    /** A snapshot in which the text file at {@code path} has the given content (empty = delete the file). */
    public ProjectSnapshot withTextFile(Path path, Optional<String> content) {
        Map<Path, Optional<String>> updated = new LinkedHashMap<>(textFiles);
        updated.put(path.normalize(), content);
        return new ProjectSnapshot(rootDisplay, poms, updated, files, mvnDirectoryExisted);
    }

    private static XmlDocument parse(PomFile pom, String text, String ruleId) {
        try {
            return XmlParser.parse(text);
        } catch (XmlParseException e) {
            throw new MigrationException(
                    "internal error: rule " + ruleId + " produced invalid XML in " + pom.display() + ": "
                            + e.getMessage(),
                    e);
        }
    }
}
