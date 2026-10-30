package maven4migrate.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import maven4migrate.testing.Outcome;
import maven4migrate.testing.TestProject;
import org.junit.jupiter.api.Test;

class ParentInferenceRuleTest {

    private static final String ROOT = """
            <project><groupId>g</groupId><artifactId>root</artifactId><version>${revision}</version>
            <packaging>pom</packaging><modules><module>a</module></modules></project>
            """;

    @Test
    void reducesParentAtDefaultLocationToEmptyElement() {
        Outcome result = TestProject.create()
                .file("pom.xml", ROOT)
                .file("a/pom.xml", """
                        <project>
                          <parent>
                            <groupId>g</groupId>
                            <artifactId>root</artifactId>
                            <version>${revision}</version>
                            <relativePath>../pom.xml</relativePath>
                          </parent>
                          <artifactId>a</artifactId>
                        </project>
                        """)
                .run(new ParentInferenceRule());
        assertEquals("""
                <project>
                  <parent/>
                  <artifactId>a</artifactId>
                </project>
                """, result.text("a/pom.xml"));
    }

    @Test
    void keepsParentWhoseVersionDiffers() {
        Outcome result = TestProject.create()
                .file("pom.xml", ROOT)
                .file(
                        "a/pom.xml",
                        "<project><parent><groupId>g</groupId><artifactId>root</artifactId>"
                                + "<version>0.9</version></parent><artifactId>a</artifactId></project>")
                .run(new ParentInferenceRule());
        assertFalse(result.changed("a/pom.xml"));
    }

    @Test
    void keepsRepositoryParent() {
        Outcome result = TestProject.create()
                .file("pom.xml", ROOT)
                .file(
                        "a/pom.xml",
                        "<project><parent><groupId>g</groupId><artifactId>root</artifactId>"
                                + "<version>${revision}</version>"
                                + "<relativePath/></parent><artifactId>a</artifactId></project>")
                .run(new ParentInferenceRule());
        assertFalse(result.changed("a/pom.xml"));
    }
}
