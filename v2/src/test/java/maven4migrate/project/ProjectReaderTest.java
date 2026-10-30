package maven4migrate.project;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import maven4migrate.report.Finding;
import maven4migrate.testing.InMemoryFiles;
import maven4migrate.util.MigrationException;
import org.junit.jupiter.api.Test;

class ProjectReaderTest {

    @Test
    void followsModulesAndAddsParentsOutsideTheReactor() {
        InMemoryFiles files = new InMemoryFiles()
                .add("pom.xml", "<project><packaging>pom</packaging><modules><module>a</module></modules></project>")
                .add(
                        "a/pom.xml",
                        "<project><parent><artifactId>p</artifactId><relativePath>../p</relativePath>"
                                + "</parent><artifactId>a</artifactId></project>")
                .add("p/pom.xml", "<project><artifactId>p</artifactId></project>");
        ProjectReader.Result result = ProjectReader.read("/project", files);
        List<String> poms =
                result.snapshot().poms().stream().map(PomFile::display).toList();
        assertEquals(List.of("pom.xml", "a/pom.xml", "p/pom.xml"), poms);
        assertFalse(result.snapshot().poms().get(2).inReactor());
    }

    @Test
    void discoversSubprojectsOfMigratedPomsLikeMaven4() {
        InMemoryFiles files = new InMemoryFiles()
                .add("pom.xml", "<project><modelVersion>4.1.0</modelVersion><packaging>pom</packaging></project>")
                .add("b/pom.xml", "<project/>")
                .add("a/pom.xml", "<project/>");
        List<String> poms = ProjectReader.read("/project", files).snapshot().poms().stream()
                .map(PomFile::display)
                .toList();
        assertEquals(List.of("pom.xml", "a/pom.xml", "b/pom.xml"), poms);
    }

    @Test
    void reportsMissingOutsideAndExpressionSubprojects() {
        InMemoryFiles files = new InMemoryFiles()
                .add(
                        "pom.xml",
                        "<project><modules><module>missing</module>"
                                + "<module>../outside</module><module>${x}</module></modules></project>");
        List<Finding> findings = ProjectReader.read("/project", files).findings();
        assertEquals(3, findings.size());
    }

    @Test
    void abortsOnMalformedPom() {
        InMemoryFiles files = new InMemoryFiles()
                .add("pom.xml", "<project><modules><module>a</module></modules></project>")
                .add("a/pom.xml", "<project><broken></project>");
        assertThrows(MigrationException.class, () -> ProjectReader.read("/project", files));
    }

    @Test
    void decodesTheDeclaredEncoding() {
        String munich = "M" + (char) 0xFC + "nchen"; // non-ASCII built from a number: sources must stay ASCII
        byte[] latin1 = ("<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?><project><name>" + munich
                        + "</name></project>")
                .getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        InMemoryFiles files = new InMemoryFiles().add("pom.xml", latin1);
        ProjectSnapshot snapshot = ProjectReader.read("/project", files).snapshot();
        assertEquals(munich, snapshot.rootPom().root().childText("name").orElseThrow());
    }
}
