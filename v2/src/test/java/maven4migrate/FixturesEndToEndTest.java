package maven4migrate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

/**
 * Runs the whole tool in-process on every fixture of {@code ../tests/fixtures}: the result must equal the golden
 * {@code expected/} tree and {@code expected-log.json}, a second run must change nothing (idempotency) and a dry
 * run must write nothing. The same fixtures are used by {@code tests/RunFixtures.java} for both script versions.
 */
class FixturesEndToEndTest {

    private static final Path FIXTURES = Path.of("..", "tests", "fixtures");

    @TestFactory
    Stream<DynamicTest> fixtures(@TempDir Path temp) throws IOException {
        try (Stream<Path> dirs = Files.list(FIXTURES)) {
            List<Path> fixtures = dirs.filter(Files::isDirectory).sorted().toList();
            return fixtures.stream()
                    .map(f -> DynamicTest.dynamicTest(f.getFileName().toString(), () -> check(f, temp)));
        }
    }

    private static void check(Path fixture, Path temp) throws IOException {
        List<String> extraArgs = readArgs(fixture.resolve("args.txt"));
        int expectedExit = Files.exists(fixture.resolve("expected-exit.txt"))
                ? Integer.parseInt(
                        Files.readString(fixture.resolve("expected-exit.txt")).trim())
                : 0;

        Path project = copy(fixture.resolve("input"), temp.resolve(fixture.getFileName() + "-apply"));
        Run first = run(project, extraArgs);
        assertEquals(expectedExit, first.exit, first.err);
        if (expectedExit != 0) {
            assertEquals(snapshot(fixture.resolve("input")), snapshot(project), "nothing may be written on failure");
            return;
        }
        assertEquals(snapshot(fixture.resolve("expected")), snapshot(project), "migrated tree");
        String golden = Files.readString(fixture.resolve("expected-log.json"), StandardCharsets.UTF_8);
        assertEquals(golden, normalize(first.out, project), "change log");

        Run second = run(project, extraArgs);
        assertTrue(second.out.contains("\"changes\": [\n  ]"), "second run must not change anything");
        assertEquals(snapshot(fixture.resolve("expected")), snapshot(project), "idempotency");

        Path dry = copy(fixture.resolve("input"), temp.resolve(fixture.getFileName() + "-dry"));
        run(dry, concat(extraArgs, "--dry-run"));
        assertEquals(snapshot(fixture.resolve("input")), snapshot(dry), "dry run must not write");
    }

    private record Run(int exit, String out, String err) {}

    private static Run run(Path project, List<String> extraArgs) {
        ByteArrayOutputStream json = new ByteArrayOutputStream();
        ByteArrayOutputStream text = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        List<String> args =
                concat(concat(List.of("--format", "json"), extraArgs.toArray(String[]::new)), project.toString());
        int exit = Main.run(
                args.toArray(String[]::new),
                new PrintStream(text, true, StandardCharsets.UTF_8),
                new PrintStream(json, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        return new Run(exit, json.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private static String normalize(String json, Path project) throws IOException {
        String real = project.toRealPath().toString();
        return json.replace(real.replace("\\", "\\\\"), "<project>")
                .replace(real, "<project>")
                .replace("\r\n", "\n")
                .replaceAll("\"toolVersion\": \"[^\"]*\"", "\"toolVersion\": \"*\"");
    }

    private static List<String> readArgs(Path file) throws IOException {
        if (!Files.exists(file)) {
            return List.of();
        }
        String text = Files.readString(file).trim();
        return text.isEmpty() ? List.of() : Arrays.asList(text.split("\\s+", -1));
    }

    private static List<String> concat(List<String> list, String... more) {
        return Stream.concat(list.stream(), Arrays.stream(more)).toList();
    }

    private static Path copy(Path from, Path to) throws IOException {
        try (Stream<Path> paths = Files.walk(from)) {
            for (Path source : paths.toList()) {
                Path target = to.resolve(from.relativize(source).toString());
                if (Files.isDirectory(source)) {
                    Files.createDirectories(target);
                } else {
                    Files.copy(source, target);
                }
            }
        }
        return to;
    }

    private static Map<String, String> snapshot(Path root) throws IOException {
        Map<String, String> files = new TreeMap<>();
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path file : paths.filter(Files::isRegularFile).toList()) {
                files.put(
                        root.relativize(file).toString().replace('\\', '/'),
                        new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1));
            }
        }
        return files;
    }
}
