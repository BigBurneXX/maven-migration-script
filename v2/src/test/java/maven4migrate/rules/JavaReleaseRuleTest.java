package maven4migrate.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Set;
import maven4migrate.settings.OutputFormat;
import maven4migrate.settings.Settings;
import maven4migrate.testing.Outcome;
import maven4migrate.testing.TestProject;
import org.junit.jupiter.api.Test;

class JavaReleaseRuleTest {

    @Test
    void raisesAndConvertsSourceTargetProperties() {
        Outcome result = TestProject.create().file("pom.xml", """
                        <project>
                          <properties>
                            <maven.compiler.source>1.8</maven.compiler.source>
                            <maven.compiler.target>1.8</maven.compiler.target>
                          </properties>
                        </project>
                        """).run(new JavaReleaseRule());
        assertEquals("""
                <project>
                  <properties>
                    <maven.compiler.release>21</maven.compiler.release>
                  </properties>
                </project>
                """, result.text("pom.xml"));
    }

    @Test
    void followsPropertyReferencesAndRepointsReferencesToRemovedProperties() {
        Outcome result = TestProject.create().file("pom.xml", """
                        <project>
                          <properties>
                            <level>11</level>
                            <maven.compiler.source>${level}</maven.compiler.source>
                            <maven.compiler.target>${level}</maven.compiler.target>
                            <other>${maven.compiler.target}</other>
                          </properties>
                        </project>
                        """).run(new JavaReleaseRule());
        assertEquals("""
                <project>
                  <properties>
                    <level>21</level>
                    <maven.compiler.release>${level}</maven.compiler.release>
                    <other>${maven.compiler.release}</other>
                  </properties>
                </project>
                """, result.text("pom.xml"));
    }

    @Test
    void keepsHigherLevelsAndAddsAMissingLevelToCompilingFamilies() {
        Outcome result = TestProject.create()
                .file("pom.xml", "<project>\n  <artifactId>a</artifactId>\n</project>\n")
                .run(new JavaReleaseRule(), TestProject.javaVersion(17));
        assertEquals("""
                <project>
                  <artifactId>a</artifactId>
                  <properties>
                    <maven.compiler.release>17</maven.compiler.release>
                  </properties>
                </project>
                """, result.text("pom.xml"));
    }

    @Test
    void doesNotConvertWhenTheCompilerUsesAddExports() {
        Outcome result = TestProject.create().file("pom.xml", """
                        <project>
                          <properties><maven.compiler.source>11</maven.compiler.source></properties>
                          <build><plugins><plugin><artifactId>maven-compiler-plugin</artifactId>
                            <configuration><compilerArgs><arg>--add-exports</arg></compilerArgs></configuration>
                          </plugin></plugins></build>
                        </project>
                        """).run(new JavaReleaseRule());
        assertTrue(result.text("pom.xml").contains("<maven.compiler.source>21</maven.compiler.source>"));
        assertEquals(1, result.warnings().size());
    }

    @Test
    void keepSourceTargetOnlyRaises() {
        Settings keep = new Settings(
                Path.of("/project"),
                false,
                OutputFormat.TEXT,
                Settings.DEFAULT_MAVEN_VERSION,
                21,
                true,
                false,
                Set.of());
        Outcome result = TestProject.create()
                .file(
                        "pom.xml",
                        "<project><properties><maven.compiler.source>8</maven.compiler.source>"
                                + "<maven.compiler.target>8</maven.compiler.target></properties></project>")
                .run(new JavaReleaseRule(), keep);
        assertTrue(result.text("pom.xml").contains("<maven.compiler.target>21</maven.compiler.target>"));
    }
}
