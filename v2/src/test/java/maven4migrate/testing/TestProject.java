package maven4migrate.testing;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import maven4migrate.engine.Engine;
import maven4migrate.engine.Rule;
import maven4migrate.project.ProjectReader;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.settings.OutputFormat;
import maven4migrate.settings.Settings;

/**
 * Builds an in-memory project for rule tests and runs rules on it.
 *
 * <pre>{@code
 * Outcome result = TestProject.create()
 *         .file("pom.xml", "<project>...</project>")
 *         .run(new SomeRule());
 * assertEquals(expectedPom, result.text("pom.xml"));
 * }</pre>
 */
public final class TestProject {

    private final InMemoryFiles files = new InMemoryFiles();

    private TestProject() {}

    /** An empty project. */
    public static TestProject create() {
        return new TestProject();
    }

    /** Adds a UTF-8 text file (a POM or anything else). */
    public TestProject file(String path, String content) {
        files.add(path, content);
        return this;
    }

    /** Adds a binary file. */
    public TestProject file(String path, byte[] content) {
        files.add(path, content);
        return this;
    }

    /** Reads the project like the real tool does. */
    public ProjectSnapshot snapshot() {
        return ProjectReader.read("/project", files).snapshot();
    }

    /** Runs one rule with default settings. */
    public Outcome run(Rule rule) {
        return run(rule, defaults());
    }

    /** Runs one rule with the given settings. */
    public Outcome run(Rule rule, Settings settings) {
        return runAll(List.of(rule), settings);
    }

    /** Runs the given rules in order. */
    public Outcome runAll(List<Rule> rules, Settings settings) {
        ProjectSnapshot initial = snapshot();
        Engine.Result result = Engine.run(initial, List.of(), settings, rules);
        return new Outcome(initial, result.project(), result.report());
    }

    /** Default settings (Maven 4.0.0-rc-7, Java 21). */
    public static Settings defaults() {
        return Settings.defaults(Path.of("/project"));
    }

    /** Default settings with another target Java version. */
    public static Settings javaVersion(int version) {
        return new Settings(
                Path.of("/project"),
                false,
                OutputFormat.TEXT,
                Settings.DEFAULT_MAVEN_VERSION,
                version,
                false,
                false,
                Set.of());
    }
}
