package maven4migrate.io;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.Optional;
import maven4migrate.project.PomFile;
import maven4migrate.project.ProjectPaths;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.util.MigrationException;
import maven4migrate.xml.WellFormedness;
import maven4migrate.xml.XmlParseException;
import maven4migrate.xml.XmlParser;

/**
 * Verifies and writes the result of a migration: the only class that modifies files.
 *
 * <p>Safety: everything is verified before the first byte is written (all-or-nothing for the checks); each file is
 * written to a temporary sibling and moved over the original atomically where the file system supports it; no path
 * outside the project directory (also not through symbolic links) is ever written or deleted.
 */
public final class ProjectWriter {

    private ProjectWriter() {}

    /**
     * Checks every changed POM: parses with this tool's parser, is accepted by the JDK's SAX parser (if the
     * original was), and can be encoded in its charset.
     *
     * @throws MigrationException naming the first file that fails
     */
    public static void verify(ProjectSnapshot original, ProjectSnapshot result) {
        for (PomFile pom : result.poms()) {
            PomFile before = original.pom(pom.path()).orElseThrow();
            if (pom.text().equals(before.text())) {
                continue;
            }
            try {
                XmlParser.parse(pom.text());
            } catch (XmlParseException e) {
                throw new MigrationException("verification failed for " + pom.display() + ": " + e.getMessage(), e);
            }
            if (WellFormedness.isWellFormed(before.text()) && !WellFormedness.isWellFormed(pom.text())) {
                throw new MigrationException(
                        "verification failed for " + pom.display() + ": result is not well-formed XML");
            }
            if (!pom.encoding().canEncode(pom.text())) {
                throw new MigrationException("verification failed for " + pom.display() + ": cannot encode as "
                        + pom.encoding().charset());
            }
        }
    }

    /** Writes all POMs and text files that differ between the two snapshots; deletes removed text files last. */
    public static void write(Path projectDirectory, ProjectSnapshot original, ProjectSnapshot result) {
        for (PomFile pom : result.poms()) {
            if (!pom.text().equals(original.pom(pom.path()).orElseThrow().text())) {
                writeFile(projectDirectory, pom.path(), pom.encoding().encode(pom.text()));
            }
        }
        for (Map.Entry<Path, Optional<String>> file : result.knownTextFiles().entrySet()) {
            Optional<String> before = original.textFile(file.getKey());
            if (file.getValue().isPresent() && !file.getValue().equals(before)) {
                writeFile(projectDirectory, file.getKey(), file.getValue().get().getBytes(StandardCharsets.UTF_8));
            }
        }
        for (Map.Entry<Path, Optional<String>> file : result.knownTextFiles().entrySet()) {
            if (file.getValue().isEmpty() && original.textFile(file.getKey()).isPresent()) {
                deleteFile(projectDirectory, file.getKey());
            }
        }
    }

    private static void writeFile(Path projectDirectory, Path relativePath, byte[] content) {
        Path target = insideProject(projectDirectory, relativePath);
        // insideProject guarantees a path below the project directory, so there is always a parent.
        Path directory = target.toAbsolutePath().resolveSibling(".").normalize();
        try {
            Files.createDirectories(directory);
            if (!directory.toRealPath().startsWith(projectDirectory)) {
                throw new MigrationException("refusing to write through a link outside the project: " + target);
            }
            Path temporary = target.resolveSibling(target.getFileName() + ".maven4-migrate.tmp");
            Files.write(temporary, content);
            try {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new MigrationException(
                    "cannot write " + ProjectPaths.display(relativePath) + ": " + e.getMessage(), e);
        }
    }

    private static void deleteFile(Path projectDirectory, Path relativePath) {
        Path target = insideProject(projectDirectory, relativePath);
        try {
            Files.deleteIfExists(target);
        } catch (IOException e) {
            throw new MigrationException(
                    "cannot delete " + ProjectPaths.display(relativePath) + ": " + e.getMessage(), e);
        }
    }

    private static Path insideProject(Path projectDirectory, Path relativePath) {
        Path target = projectDirectory.resolve(relativePath).toAbsolutePath().normalize();
        if (!target.startsWith(projectDirectory)) {
            throw new MigrationException("refusing to modify a file outside the project directory: " + target);
        }
        return target;
    }
}
