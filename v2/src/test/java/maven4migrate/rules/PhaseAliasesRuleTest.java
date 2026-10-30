package maven4migrate.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import maven4migrate.testing.Outcome;
import maven4migrate.testing.TestProject;
import org.junit.jupiter.api.Test;

class PhaseAliasesRuleTest {

    @Test
    void replacesPreAndPostPhasesAndReportsTheBehaviourChange() {
        Outcome result = TestProject.create().file("pom.xml", """
                        <project><build><plugins><plugin>
                          <artifactId>maven-antrun-plugin</artifactId>
                          <executions>
                            <execution><id>a</id><phase>pre-integration-test</phase></execution>
                            <execution><id>b</id><phase>post-clean</phase></execution>
                            <execution><id>c</id><phase>generate-sources</phase></execution>
                          </executions>
                        </plugin></plugins></build></project>
                        """).run(new PhaseAliasesRule());
        String text = result.text("pom.xml");
        assertTrue(text.contains("<phase>before:integration-test</phase>"));
        assertTrue(text.contains("<phase>after:clean</phase>"));
        assertTrue(text.contains("<phase>generate-sources</phase>"));
        assertEquals(2, result.changes().size());
        assertEquals(1, result.infos().size());
    }
}
