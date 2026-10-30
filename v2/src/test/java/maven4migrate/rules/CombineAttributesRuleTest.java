package maven4migrate.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;

import maven4migrate.testing.Outcome;
import maven4migrate.testing.TestProject;
import org.junit.jupiter.api.Test;

class CombineAttributesRuleTest {

    @Test
    void removesOnlyInvalidCombineValues() {
        Outcome result = TestProject.create().file("pom.xml", """
                        <project><build><plugins><plugin>
                          <configuration combine.self="append">
                            <a combine.children="override"/>
                            <b combine.children="append"/>
                            <c combine.self="override"/>
                          </configuration>
                        </plugin></plugins></build></project>
                        """).run(new CombineAttributesRule());
        assertEquals("""
                <project><build><plugins><plugin>
                  <configuration>
                    <a/>
                    <b combine.children="append"/>
                    <c combine.self="override"/>
                  </configuration>
                </plugin></plugins></build></project>
                """, result.text("pom.xml"));
        assertEquals(2, result.changes().size());
    }
}
