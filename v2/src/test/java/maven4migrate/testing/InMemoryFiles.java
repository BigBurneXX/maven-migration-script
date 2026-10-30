package maven4migrate.testing;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;
import maven4migrate.project.FileSystemView;

/** A {@link FileSystemView} backed by a map, so that rules can be tested without touching the disk. */
public final class InMemoryFiles implements FileSystemView {

    private final TreeMap<Path, byte[]> files = new TreeMap<>();

    /** Adds a UTF-8 text file. */
    public InMemoryFiles add(String path, String content) {
        return add(path, content.getBytes(StandardCharsets.UTF_8));
    }

    /** Adds a file with the given bytes. */
    public InMemoryFiles add(String path, byte[] content) {
        files.put(Path.of(path).normalize(), content.clone());
        return this;
    }

    @Override
    public boolean isFile(Path relativePath) {
        return files.containsKey(relativePath.normalize());
    }

    @Override
    public boolean isDirectory(Path relativePath) {
        Path directory = relativePath.normalize();
        return files.keySet().stream().anyMatch(file -> isBelow(file, directory));
    }

    @Override
    public List<Path> list(Path relativeDirectory) {
        Path directory = relativeDirectory.normalize();
        return files.keySet().stream()
                .filter(file -> isBelow(file, directory))
                .map(file -> directory.resolve(directory.relativize(file).getName(0)))
                .distinct()
                .sorted()
                .toList();
    }

    @Override
    public List<Path> walk(Path relativeDirectory, int maxDepth) {
        Path directory = relativeDirectory.normalize();
        return files.keySet().stream()
                .filter(file ->
                        isBelow(file, directory) && directory.relativize(file).getNameCount() <= maxDepth)
                .sorted()
                .toList();
    }

    @Override
    public Optional<byte[]> read(Path relativePath) {
        byte[] content = files.get(relativePath.normalize());
        return content == null ? Optional.empty() : Optional.of(content.clone());
    }

    private static boolean isBelow(Path file, Path directory) {
        if (directory.toString().isEmpty()) {
            return !file.startsWith("..");
        }
        return file.startsWith(directory) && !file.equals(directory);
    }
}
