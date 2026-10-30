package maven4migrate.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import maven4migrate.testing.Outcome;
import maven4migrate.testing.TestProject;
import org.junit.jupiter.api.Test;

class DuplicateElementsRuleTest {

    @Test
    void keepsTheLastOfDuplicateScalarElements() {
        Outcome result = TestProject.create().file("pom.xml", """
                        <project>
                          <artifactId>a</artifactId>
                          <name>first</name>
                          <name>second</name>
                        </project>
                        """).run(new DuplicateElementsRule());
        assertEquals("""
                <project>
                  <artifactId>a</artifactId>
                  <name>second</name>
                </project>
                """, result.text("pom.xml"));
        assertEquals(List.of("removed duplicate <name> in /project (kept the last occurrence)"), result.changes());
    }

    @Test
    void leavesListEntriesAndPluginConfigurationAlone() {
        String pom = """
                <project>
                  <modules>
                    <module>a</module>
                    <module>b</module>
                  </modules>
                  <build><plugins><plugin><configuration>
                    <arg>x</arg>
                    <arg>y</arg>
                  </configuration></plugin></plugins></build>
                </project>
                """;
        Outcome result = TestProject.create().file("pom.xml", pom).run(new DuplicateElementsRule());
        assertEquals(pom, result.text("pom.xml"));
        assertEquals(List.of(), result.changes());
    }
}
