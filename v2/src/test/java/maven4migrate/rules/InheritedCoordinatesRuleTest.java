package maven4migrate.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;

import maven4migrate.testing.Outcome;
import maven4migrate.testing.TestProject;
import org.junit.jupiter.api.Test;

class InheritedCoordinatesRuleTest {

    @Test
    void removesGroupIdAndVersionEqualToTheParent() {
        Outcome result = TestProject.create().file("pom.xml", """
                        <project>
                          <parent>
                            <groupId>g</groupId>
                            <artifactId>p</artifactId>
                            <version>1</version>
                          </parent>
                          <groupId>g</groupId>
                          <artifactId>a</artifactId>
                          <version>2</version>
                        </project>
                        """).run(new InheritedCoordinatesRule());
        assertEquals("""
                <project>
                  <parent>
                    <groupId>g</groupId>
                    <artifactId>p</artifactId>
                    <version>1</version>
                  </parent>
                  <artifactId>a</artifactId>
                  <version>2</version>
                </project>
                """, result.text("pom.xml"));
    }
}
