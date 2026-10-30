package maven4migrate.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import maven4migrate.testing.Outcome;
import maven4migrate.testing.TestProject;
import org.junit.jupiter.api.Test;

class SubprojectDiscoveryRuleTest {

    @Test
    void removesListThatEqualsTheDirectories() {
        Outcome result = TestProject.create()
                .file("pom.xml", """
                        <project>
                          <packaging>pom</packaging>
                          <subprojects>
                            <subproject>b</subproject>
                            <subproject>a</subproject>
                          </subprojects>
                        </project>
                        """)
                .file("a/pom.xml", "<project/>")
                .file("b/pom.xml", "<project/>")
                .run(new SubprojectDiscoveryRule());
        assertEquals("<project>\n  <packaging>pom</packaging>\n</project>\n", result.text("pom.xml"));
        assertEquals(1, result.infos().size());
    }

    @Test
    void keepsListWhenAnExtraDirectoryHasAPom() {
        Outcome result = TestProject.create()
                .file(
                        "pom.xml",
                        "<project><packaging>pom</packaging><subprojects><subproject>a</subproject>"
                                + "</subprojects></project>")
                .file("a/pom.xml", "<project/>")
                .file("examples/pom.xml", "<project/>")
                .run(new SubprojectDiscoveryRule());
        assertFalse(result.changed("pom.xml"));
    }

    @Test
    void keepsListWhenAProfileAddsSubprojects() {
        Outcome result = TestProject.create()
                .file(
                        "pom.xml",
                        "<project><packaging>pom</packaging><subprojects><subproject>a</subproject>"
                                + "</subprojects>"
                                + "<profiles><profile><subprojects><subproject>b</subproject></subprojects>"
                                + "</profile></profiles></project>")
                .file("a/pom.xml", "<project/>")
                .file("b/pom.xml", "<project/>")
                .run(new SubprojectDiscoveryRule());
        assertFalse(result.changed("pom.xml"));
    }
}
