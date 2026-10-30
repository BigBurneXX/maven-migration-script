package maven4migrate.project;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * Read-only access to the files of a project, addressed by paths relative to the project directory.
 *
 * <p>This interface is the boundary that keeps rules free of real I/O: production code uses
 * {@code io.DiskFileSystem}, unit tests use an in-memory implementation. Paths may start with {@code ..} to read
 * files outside the project (e.g. a parent POM); nothing can be written through this interface.
 */
public interface FileSystemView {

    /** Whether the path is an existing regular file. */
    boolean isFile(Path relativePath);

    /** Whether the path is an existing directory. */
    boolean isDirectory(Path relativePath);

    /** The direct children (files and directories) of a directory, sorted by name; empty if it does not exist. */
    List<Path> list(Path relativeDirectory);

    /** All regular files below a directory up to the given depth, sorted; empty if the directory does not exist. */
    List<Path> walk(Path relativeDirectory, int maxDepth);

    /** The content of a regular file, or empty if it does not exist or cannot be read. */
    Optional<byte[]> read(Path relativePath);
}
