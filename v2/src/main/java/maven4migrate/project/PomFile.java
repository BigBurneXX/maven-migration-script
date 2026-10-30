package maven4migrate.project;

import java.nio.file.Path;
import maven4migrate.xml.XmlDocument;
import maven4migrate.xml.XmlElement;

/**
 * One POM of the project in its current state.
 *
 * @param path path relative to the project directory, e.g. {@code core/pom.xml}
 * @param document the parsed current text
 * @param encoding how to write the file back
 * @param inReactor true for subprojects reachable from the root POM; false for parent POMs inside the project
 *     that are only referenced via {@code relativePath} (they are migrated, but are not reactor projects)
 */
public record PomFile(Path path, XmlDocument document, TextEncoding encoding, boolean inReactor) {

    /** The current text. */
    public String text() {
        return document.text();
    }

    /** The {@code <project>} element. */
    public XmlElement root() {
        return document.root();
    }

    /** The directory of this POM, relative to the project directory. */
    public Path directory() {
        return ProjectPaths.directoryOf(path);
    }

    /** The path as shown in logs, e.g. {@code core/pom.xml}. */
    public String display() {
        return ProjectPaths.display(path);
    }

    /** A copy with a new document (same path, encoding and reactor membership). */
    public PomFile withDocument(XmlDocument newDocument) {
        return new PomFile(path, newDocument, encoding, inReactor);
    }
}
