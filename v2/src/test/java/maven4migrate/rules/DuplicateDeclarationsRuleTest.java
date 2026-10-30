package maven4migrate.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import maven4migrate.testing.Outcome;
import maven4migrate.testing.TestProject;
import org.junit.jupiter.api.Test;

class DuplicateDeclarationsRuleTest {

    @Test
    void removesIdenticalDuplicateDependency() {
        Outcome result = TestProject.create().file("pom.xml", """
                        <project>
                          <dependencies>
                            <dependency><groupId>g</groupId><artifactId>a</artifactId><version>1</version></dependency>
                            <dependency>
                              <groupId>g</groupId><artifactId>a</artifactId><version>1</version>
                            </dependency>
                          </dependencies>
                        </project>
                        """).run(new DuplicateDeclarationsRule());
        assertEquals("""
                <project>
                  <dependencies>
                    <dependency>
                      <groupId>g</groupId><artifactId>a</artifactId><version>1</version>
                    </dependency>
                  </dependencies>
                </project>
                """, result.text("pom.xml"));
        assertTrue(result.warnings().isEmpty());
    }

    @Test
    void keepsLastConflictingDependencyAndWarns() {
        Outcome result = TestProject.create().file("pom.xml", """
                        <project>
                          <dependencies>
                            <dependency><groupId>g</groupId><artifactId>a</artifactId><version>1</version></dependency>
                            <dependency><groupId>g</groupId><artifactId>a</artifactId><version>2</version></dependency>
                          </dependencies>
                        </project>
                        """).run(new DuplicateDeclarationsRule());
        assertFalse(result.text("pom.xml").contains("<version>1</version>"));
        assertEquals(1, result.warnings().size());
    }

    @Test
    void onlyWarnsAboutConflictingPlugins() {
        String pom = """
                <project><build><plugins>
                  <plugin><artifactId>maven-x-plugin</artifactId><version>1</version></plugin>
                  <plugin><artifactId>maven-x-plugin</artifactId><version>2</version></plugin>
                </plugins></build></project>
                """;
        Outcome result = TestProject.create().file("pom.xml", pom).run(new DuplicateDeclarationsRule());
        assertEquals(pom, result.text("pom.xml"));
        assertTrue(result.warnings().get(0).contains("merge the declarations manually"));
    }
}
