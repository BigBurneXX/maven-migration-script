package maven4migrate.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import maven4migrate.testing.Outcome;
import maven4migrate.testing.TestProject;
import org.junit.jupiter.api.Test;

class ModelVersionRuleTest {

    @Test
    void upgradesModelVersionNamespaceAndSchemaLocationKeepingFormatting() {
        Outcome result = TestProject.create().file("pom.xml", """
                        <project xmlns="http://maven.apache.org/POM/4.0.0"
                                 xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/maven-v4_0_0.xsd">
                          <modelVersion>4.0.0</modelVersion>
                        </project>
                        """).run(new ModelVersionRule());
        assertEquals("""
                <project xmlns="http://maven.apache.org/POM/4.1.0"
                         xsi:schemaLocation="http://maven.apache.org/POM/4.1.0 https://maven.apache.org/xsd/maven-4.1.0.xsd">
                  <modelVersion>4.1.0</modelVersion>
                </project>
                """, result.text("pom.xml"));
        assertEquals(3, result.changes().size());
    }

    @Test
    void addsMissingModelVersionAsFirstElement() {
        Outcome result = TestProject.create()
                .file("pom.xml", "<project>\n  <artifactId>a</artifactId>\n</project>\n")
                .run(new ModelVersionRule());
        assertEquals(
                "<project>\n  <modelVersion>4.1.0</modelVersion>\n  <artifactId>a</artifactId>\n</project>\n",
                result.text("pom.xml"));
    }

    @Test
    void leavesUnknownModelVersionAlone() {
        Outcome result = TestProject.create()
                .file("pom.xml", "<project xmlns=\"x\"><modelVersion>5.0.0</modelVersion></project>")
                .run(new ModelVersionRule());
        assertFalse(result.changed("pom.xml"));
        assertEquals(1, result.warnings().size());
    }
}
