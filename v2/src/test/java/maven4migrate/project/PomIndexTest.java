package maven4migrate.project;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import maven4migrate.testing.TestProject;
import org.junit.jupiter.api.Test;

class PomIndexTest {

    @Test
    void resolvesCoordinatesThroughInheritanceAndUserProperties() {
        ProjectSnapshot project = TestProject.create()
                .file(
                        "pom.xml",
                        "<project><groupId>g</groupId><artifactId>root</artifactId>"
                                + "<version>${revision}</version><packaging>pom</packaging><properties><revision>1.0"
                                + "</revision><base>x</base></properties>"
                                + "<modules><module>a</module></modules></project>")
                .file(
                        "a/pom.xml",
                        "<project><parent/><artifactId>a</artifactId><properties><derived>${base}-y"
                                + "</derived></properties></project>")
                .file(".mvn/maven.config", "-Drevision=2.0\n")
                .snapshot();
        PomIndex index = project.index();
        PomFile child = project.pom(Path.of("a/pom.xml")).orElseThrow();
        assertEquals("g", index.info(child).groupId());
        assertEquals("2.0", index.resolve(child, "${project.version}"));
        assertEquals("x-y", index.resolve(child, "${derived}"));
        assertEquals("${unknown}", index.resolve(child, "${unknown}"));
        assertTrue(index.reactorProject("g", "a").isPresent());
        assertEquals("pom.xml", index.top(child).pom().display());
    }
}
