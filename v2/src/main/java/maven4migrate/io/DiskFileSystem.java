package maven4migrate.io;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import maven4migrate.project.FileSystemView;

/**
 * {@link FileSystemView} on the real file system, rooted at the project directory. Read-only.
 *
 * <p>I/O errors while listing or reading are treated as "not there" (empty results), because every caller only uses
 * this information to decide whether a rule applies; reading POMs that must exist is checked by the caller.
 */
public final class DiskFileSystem implements FileSystemView {

    private final Path root;

    /** Creates a view rooted at the given (absolute, real) project directory. */
    public DiskFileSystem(Path root) {
        this.root = root;
    }

    @Override
    public boolean isFile(Path relativePath) {
        return Files.isRegularFile(root.resolve(relativePath));
    }

    @Override
    public boolean isDirectory(Path relativePath) {
        return Files.isDirectory(root.resolve(relativePath));
    }

    @Override
    public List<Path> list(Path relativeDirectory) {
        try (Stream<Path> children = Files.list(root.resolve(relativeDirectory))) {
            return children.map(root::relativize).sorted().toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    @Override
    public List<Path> walk(Path relativeDirectory, int maxDepth) {
        Path start = root.resolve(relativeDirectory);
        if (!Files.isDirectory(start)) {
            return List.of();
        }
        try (Stream<Path> files = Files.walk(start, maxDepth)) {
            return files.filter(Files::isRegularFile)
                    .sorted()
                    .map(root::relativize)
                    .toList();
        } catch (IOException | RuntimeException e) {
            return List.of();
        }
    }

    @Override
    public Optional<byte[]> read(Path relativePath) {
        Path file = root.resolve(relativePath);
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            return Optional.of(Files.readAllBytes(file));
        } catch (IOException e) {
            return Optional.empty();
        }
    }
}
