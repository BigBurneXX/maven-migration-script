/*
 * RunFixtures.java - end-to-end fixture tests for the migration scripts (JDK 17+, no dependencies).
 *
 *   java tests/RunFixtures.java [--script migrate_v1.java] [--only <fixture>] [--update]
 *                               [--compare-with migrate_v2.java]
 *                               [--maven4 <maven-4-home>] [--maven3 <maven-3-home>]
 *
 * Every directory tests/fixtures/<name> contains:
 *   input/              the Maven 3 project (never modified)
 *   expected/           the project after migration (golden files)
 *   expected-log.json   the --format json output, with the project path replaced by <project> and the tool
 *                       version by "*" (so that Phase 1 and Phase 2 share the same golden files)
 *   args.txt            optional extra command line arguments
 *   expected-exit.txt   optional expected exit code (default 0); with exit != 0 the tree must stay unchanged
 *   maven-goals.txt     optional goals; with --maven4 the migrated project must build, with --maven3 the input
 *   skip-maven3.txt     optional; the input is not a Maven 3 project (no Maven 3 baseline build)
 *
 * For each fixture the runner checks: migration result and log, idempotency (second run changes nothing),
 * dry run (writes nothing, reports the same changes), text output, and optionally real Maven builds and
 * equivalence with a second script (Phase 1 vs Phase 2).
 */

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

public class RunFixtures {

    record Result(int exit, String out, String err) {}

    static Path repo = Path.of("").toAbsolutePath();
    static Path script;
    static Path compareScript;
    static Path maven4;
    static Path maven3;
    static boolean update;
    static String only;
    static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        script = repo.resolve("migrate_v1.java");
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--script" -> script = repo.resolve(args[++i]).toAbsolutePath();
                case "--compare-with" -> compareScript = repo.resolve(args[++i]).toAbsolutePath();
                case "--maven4" -> maven4 = Path.of(args[++i]).toAbsolutePath();
                case "--maven3" -> maven3 = Path.of(args[++i]).toAbsolutePath();
                case "--update" -> update = true;
                case "--only" -> only = args[++i];
                default -> throw new IllegalArgumentException("unknown argument " + args[i]);
            }
        }
        Path fixtures = repo.resolve("tests/fixtures");
        List<Path> dirs;
        try (Stream<Path> s = Files.list(fixtures)) {
            dirs = s.filter(Files::isDirectory).sorted().toList();
        }
        int run = 0;
        for (Path fixture : dirs) {
            if (only != null && !fixture.getFileName().toString().equals(only)) {
                continue;
            }
            run++;
            int before = failures.size();
            try {
                runFixture(fixture);
            } catch (Exception e) {
                fail(fixture, "exception: " + e);
            }
            System.out.println((failures.size() == before ? "PASS " : "FAIL ") + fixture.getFileName());
        }
        System.out.println();
        System.out.println(run + " fixture(s), " + failures.size() + " failure(s)");
        failures.forEach(f -> System.out.println("  - " + f));
        System.exit(failures.isEmpty() && run > 0 ? 0 : 1);
    }

    static void runFixture(Path fixture) throws Exception {
        Path input = fixture.resolve("input");
        List<String> extra = readArgs(fixture.resolve("args.txt"));
        int expectedExit = Files.exists(fixture.resolve("expected-exit.txt"))
                ? Integer.parseInt(Files.readString(fixture.resolve("expected-exit.txt")).trim()) : 0;
        Path work = Files.createTempDirectory("maven4-migrate-" + fixture.getFileName() + "-");
        try {
            // 1. apply
            Path apply = copy(input, work.resolve("apply"));
            Result r = migrate(script, apply, extra, "--format", "json");
            if (r.exit != expectedExit) {
                fail(fixture, "exit " + r.exit + " (expected " + expectedExit + "): " + r.err.trim());
                return;
            }
            String log = withoutToolVersion(normalize(r.out, apply));
            Path expected = expectedExit == 0 ? fixture.resolve("expected") : input;
            if (update) {
                if (expectedExit == 0) {
                    deleteTree(fixture.resolve("expected"));
                    copy(apply, fixture.resolve("expected"));
                }
                Files.writeString(fixture.resolve("expected-log.json"), log, StandardCharsets.UTF_8);
            } else {
                compareTrees(fixture, "apply", expected, apply);
                if (expectedExit == 0) {
                    String golden = Files.readString(fixture.resolve("expected-log.json"), StandardCharsets.UTF_8);
                    if (!golden.equals(log)) {
                        fail(fixture, "change log differs from expected-log.json:\n" + firstDifference(golden, log));
                    }
                }
            }
            if (expectedExit != 0) {
                return;
            }
            // 2. idempotency
            Map<String, byte[]> afterFirst = snapshot(apply);
            Result again = migrate(script, apply, extra, "--format", "json");
            if (again.exit != 0 || !again.out.contains("\"changes\": [\n  ]")) {
                fail(fixture, "second run is not a no-op:\n" + again.out + again.err);
            }
            if (!sameSnapshot(afterFirst, snapshot(apply))) {
                fail(fixture, "second run modified files");
            }
            // 3. dry run
            Path dry = copy(input, work.resolve("dry"));
            Result d = migrate(script, dry, extra, "--format", "json", "--dry-run");
            if (!sameSnapshot(snapshot(input), snapshot(dry))) {
                fail(fixture, "dry run modified files");
            }
            if (!changes(normalize(d.out, dry)).equals(changes(log))) {
                fail(fixture, "dry run reports different changes than the real run");
            }
            // 4. text output
            Path text = copy(input, work.resolve("text"));
            Result t = migrate(script, text, extra, "--dry-run");
            if (t.exit != 0 || !t.out.contains("Summary")) {
                fail(fixture, "text output broken: " + t.out + t.err);
            }
            // 5. equivalence with a second implementation
            if (compareScript != null) {
                Path other = copy(input, work.resolve("other"));
                Result o = migrate(compareScript, other, extra, "--format", "json");
                compareTrees(fixture, "compare-with", apply, other);
                String a = withoutToolVersion(log);
                String b = withoutToolVersion(normalize(o.out, other));
                if (!a.equals(b)) {
                    fail(fixture, "change log of " + compareScript.getFileName() + " differs:\n" + firstDifference(a, b));
                }
            }
            // 6. real Maven builds
            Path goalsFile = fixture.resolve("maven-goals.txt");
            if (Files.exists(goalsFile)) {
                List<String> goals = readArgs(goalsFile);
                if (maven3 != null && !Files.exists(fixture.resolve("skip-maven3.txt"))) {
                    Path baseline = copy(input, work.resolve("maven3"));
                    Result m = maven(maven3, baseline, goals);
                    if (m.exit != 0) {
                        fail(fixture, "Maven 3 baseline build failed:\n" + tail(m.out));
                    }
                }
                if (maven4 != null) {
                    Path built = copy(apply, work.resolve("maven4"));
                    Result m = maven(maven4, built, goals);
                    if (m.exit != 0) {
                        fail(fixture, "Maven 4 build of the migrated project failed:\n" + tail(m.out));
                    }
                    for (String line : m.out.split("\\R")) {
                        if (line.contains("Version not locked") || line.contains("Some problems were encountered")
                                || line.contains("deprecated") || line.contains("Unable to find the root directory")) {
                            fail(fixture, "Maven 4 warning: " + line);
                        }
                    }
                }
            }
        } finally {
            deleteTree(work);
        }
    }

    static List<String> readArgs(Path f) throws IOException {
        if (!Files.exists(f)) {
            return List.of();
        }
        String s = Files.readString(f).trim();
        return s.isEmpty() ? List.of() : Arrays.asList(s.split("\\s+"));
    }

    static Result migrate(Path scriptFile, Path project, List<String> extra, String... opts) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        cmd.add(scriptFile.toString());
        cmd.addAll(Arrays.asList(opts));
        cmd.addAll(extra);
        cmd.add(project.toString());
        return exec(cmd, repo, 300);
    }

    static Result maven(Path home, Path project, List<String> goals) throws Exception {
        boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
        List<String> cmd = new ArrayList<>();
        cmd.add(home.resolve("bin").resolve(windows ? "mvn.cmd" : "mvn").toString());
        cmd.add("-B");
        cmd.add("-ntp");
        cmd.addAll(goals);
        return exec(cmd, project, 1800);
    }

    static Result exec(List<String> cmd, Path dir, int timeoutSeconds) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile());
        Path out = Files.createTempFile("out", ".txt");
        Path err = Files.createTempFile("err", ".txt");
        pb.redirectOutput(out.toFile());
        pb.redirectError(err.toFile());
        Process p = pb.start();
        if (!p.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new IllegalStateException("timeout: " + cmd);
        }
        // Lenient decoding: Maven writes in the console code page, the scripts' JSON output is UTF-8.
        Result r = new Result(p.exitValue(), new String(Files.readAllBytes(out), StandardCharsets.UTF_8),
                new String(Files.readAllBytes(err), StandardCharsets.UTF_8));
        Files.deleteIfExists(out);
        Files.deleteIfExists(err);
        return r;
    }

    static String normalize(String json, Path project) throws IOException {
        String real = project.toRealPath().toString();
        String escaped = real.replace("\\", "\\\\");
        return json.replace(escaped, "<project>").replace(real, "<project>").replace("\r\n", "\n");
    }

    static String withoutToolVersion(String json) {
        return json.replaceAll("\"toolVersion\": \"[^\"]*\"", "\"toolVersion\": \"*\"");
    }

    static String changes(String json) {
        int s = json.indexOf("\"changes\": [");
        int e = json.indexOf("\"summary\"");
        return s < 0 || e < 0 ? json : json.substring(s, e);
    }

    static Path copy(Path from, Path to) throws IOException {
        Files.walkFileTree(from, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Files.createDirectories(to.resolve(from.relativize(dir).toString()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.copy(file, to.resolve(from.relativize(file).toString()));
                return FileVisitResult.CONTINUE;
            }
        });
        return to;
    }

    static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        List<Path> paths;
        try (Stream<Path> s = Files.walk(root)) {
            paths = s.sorted((a, b) -> b.getNameCount() - a.getNameCount()).toList();
        }
        // Delete only after the walk stream is closed: on Windows it holds directory handles.
        for (Path p : paths) {
            p.toFile().setWritable(true);
            deleteWithRetry(p);
        }
    }

    /** Synced folders (e.g. OneDrive) briefly lock files; retry a few times before giving up. */
    static void deleteWithRetry(Path p) throws IOException {
        for (int attempt = 1; ; attempt++) {
            try {
                if (Files.exists(p) && Files.getFileStore(p).supportsFileAttributeView("dos")) {
                    Files.setAttribute(p, "dos:readonly", false); // synced folders mark directories read-only
                }
                Files.deleteIfExists(p);
                return;
            } catch (IOException e) {
                if (attempt == 10) {
                    throw e;
                }
                try {
                    Thread.sleep(200L * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    static Map<String, byte[]> snapshot(Path root) throws IOException {
        Map<String, byte[]> m = new TreeMap<>();
        try (Stream<Path> s = Files.walk(root)) {
            for (Path p : s.filter(Files::isRegularFile).toList()) {
                String rel = root.relativize(p).toString().replace('\\', '/');
                if (!rel.startsWith("target/") && !rel.contains("/target/")) {
                    m.put(rel, Files.readAllBytes(p));
                }
            }
        }
        return m;
    }

    static boolean sameSnapshot(Map<String, byte[]> a, Map<String, byte[]> b) {
        if (!a.keySet().equals(b.keySet())) {
            return false;
        }
        for (String k : a.keySet()) {
            if (!Arrays.equals(a.get(k), b.get(k))) {
                return false;
            }
        }
        return true;
    }

    static void compareTrees(Path fixture, String what, Path expected, Path actual) throws IOException {
        Map<String, byte[]> e = snapshot(expected);
        Map<String, byte[]> a = snapshot(actual);
        if (!e.keySet().equals(a.keySet())) {
            fail(fixture, what + ": file sets differ: expected " + e.keySet() + " but got " + a.keySet());
            return;
        }
        for (String k : e.keySet()) {
            if (!Arrays.equals(e.get(k), a.get(k))) {
                fail(fixture, what + ": " + k + " differs:\n" + firstDifference(
                        new String(e.get(k), StandardCharsets.ISO_8859_1), new String(a.get(k), StandardCharsets.ISO_8859_1)));
            }
        }
    }

    static String firstDifference(String expected, String actual) {
        String[] x = expected.split("\n", -1);
        String[] y = actual.split("\n", -1);
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            String a = i < x.length ? x[i] : "<missing>";
            String b = i < y.length ? y[i] : "<missing>";
            if (!a.equals(b)) {
                return "    line " + (i + 1) + "\n    expected: " + a + "\n    actual:   " + b;
            }
        }
        return "    (only line endings or trailing bytes differ)";
    }

    static String tail(String s) {
        String[] lines = s.split("\\R");
        return String.join("\n", Arrays.copyOfRange(lines, Math.max(0, lines.length - 40), lines.length));
    }

    static void fail(Path fixture, String message) {
        failures.add(fixture.getFileName() + ": " + message);
    }
}
