package maven4migrate.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import maven4migrate.testing.Outcome;
import maven4migrate.testing.TestProject;
import org.junit.jupiter.api.Test;

class RepositoryHttpsRuleTest {

    @Test
    void upgradesWellKnownUrlsAndReportsOthers() {
        Outcome result = TestProject.create()
                .file(
                        "pom.xml",
                        "<project><repositories>"
                                + "<repository><id>c</id><url>http://repo1.maven.org/maven2/</url></repository>"
                                + "<repository><id>corp</id><url>http://nexus.local/repo</url></repository>"
                                + "</repositories></project>")
                .run(new RepositoryHttpsRule());
        assertTrue(result.text("pom.xml").contains("<url>https://repo.maven.apache.org/maven2</url>"));
        assertTrue(result.text("pom.xml").contains("<url>http://nexus.local/repo</url>"));
        assertEquals(1, result.warnings().size());
    }
}
