package maven4migrate.project;

import java.nio.file.Path;
import java.util.Optional;

/** Helpers for project-relative paths. Pure functions, no file access except through {@link FileSystemView}. */
public final class ProjectPaths {

    private ProjectPaths() {}

    /** The path as shown in logs: {@code /} separators, {@code .} for the project directory itself. */
    public static String display(Path relativePath) {
        String text = relativePath.toString().replace('\\', '/');
        return text.isEmpty() ? "." : text;
    }

    /** Whether a normalised relative path stays inside the project directory. */
    public static boolean isInside(Path relativePath) {
        Path normalized = relativePath.normalize();
        return !normalized.isAbsolute() && !normalized.startsWith("..");
    }

    /** The directory containing the given file ({@code ""} for files in the project directory). */
    public static Path directoryOf(Path relativeFile) {
        Path parent = relativeFile.getParent();
        return parent == null ? Path.of("") : parent;
    }

    /**
     * Resolves a POM reference like Maven does for modules and {@code relativePath}: relative to {@code directory};
     * a directory means its {@code pom.xml}. Empty if no regular file exists there or the reference is malformed.
     */
    public static Optional<Path> resolvePom(FileSystemView files, Path directory, String reference) {
        Path candidate;
        try {
            candidate = directory.resolve(reference.replace('\\', '/')).normalize();
        } catch (RuntimeException e) {
            return Optional.empty();
        }
        if (files.isDirectory(candidate)) {
            candidate = candidate.resolve("pom.xml");
        }
        return files.isFile(candidate) ? Optional.of(candidate) : Optional.empty();
    }

    /** {@code target} expressed relative to {@code directory}, with {@code /} separators. */
    public static String relativize(Path directory, Path target) {
        return directory.relativize(target).toString().replace('\\', '/');
    }
}
