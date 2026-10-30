package maven4migrate.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import maven4migrate.testing.Outcome;
import maven4migrate.testing.TestProject;
import org.junit.jupiter.api.Test;

class ParentRelativePathRuleTest {

    private static final String AGGREGATOR = """
            <project><groupId>g</groupId><artifactId>agg</artifactId><version>1</version>
            <packaging>pom</packaging><modules><module>parent</module><module>child</module></modules></project>
            """;
    private static final String PARENT = """
            <project><groupId>g</groupId><artifactId>parent</artifactId><version>1</version>
            <packaging>pom</packaging></project>
            """;

    @Test
    void pointsAWrongRelativePathAtTheProjectParent() {
        Outcome result = TestProject.create()
                .file("pom.xml", AGGREGATOR)
                .file("parent/pom.xml", PARENT)
                .file("child/pom.xml", """
                        <project>
                          <parent>
                            <groupId>g</groupId><artifactId>parent</artifactId><version>1</version>
                            <relativePath>../nowhere</relativePath>
                          </parent>
                          <artifactId>child</artifactId>
                        </project>
                        """)
                .run(new ParentRelativePathRule());
        assertTrue(result.text("child/pom.xml").contains("<relativePath>../parent/pom.xml</relativePath>"));
    }

    @Test
    void addsEmptyRelativePathForRepositoryParentWhenParentDirectoryHasAnotherPom() {
        Outcome result = TestProject.create()
                .file("pom.xml", AGGREGATOR.replace("<module>parent</module>", ""))
                .file("child/pom.xml", """
                        <project>
                          <parent>
                            <groupId>org.apache</groupId>
                            <artifactId>apache</artifactId>
                            <version>33</version>
                          </parent>
                          <artifactId>child</artifactId>
                        </project>
                        """)
                .run(new ParentRelativePathRule());
        assertEquals("""
                <project>
                  <parent>
                    <groupId>org.apache</groupId>
                    <artifactId>apache</artifactId>
                    <version>33</version>
                    <relativePath/>
                  </parent>
                  <artifactId>child</artifactId>
                </project>
                """, result.text("child/pom.xml"));
    }

    @Test
    void leavesCorrectDefaultRelativePathAlone() {
        Outcome result = TestProject.create()
                .file("pom.xml", AGGREGATOR.replace("<module>parent</module>", ""))
                .file("child/pom.xml", """
                        <project><parent><groupId>g</groupId><artifactId>agg</artifactId><version>1</version></parent>
                        <artifactId>child</artifactId></project>
                        """)
                .run(new ParentRelativePathRule());
        assertFalse(result.changed("child/pom.xml"));
    }
}
