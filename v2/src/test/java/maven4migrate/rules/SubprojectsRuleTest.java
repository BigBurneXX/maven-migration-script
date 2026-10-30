package maven4migrate.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;

import maven4migrate.testing.Outcome;
import maven4migrate.testing.TestProject;
import org.junit.jupiter.api.Test;

class SubprojectsRuleTest {

    @Test
    void renamesModulesInProjectAndProfiles() {
        Outcome result = TestProject.create()
                .file("pom.xml", """
                        <project>
                          <modules>
                            <module>a</module>
                          </modules>
                          <profiles><profile><modules><module>b</module></modules></profile></profiles>
                        </project>
                        """)
                .file("a/pom.xml", "<project><artifactId>a</artifactId></project>")
                .file("b/pom.xml", "<project><artifactId>b</artifactId></project>")
                .run(new SubprojectsRule());
        assertEquals("""
                <project>
                  <subprojects>
                    <subproject>a</subproject>
                  </subprojects>
                  <profiles><profile><subprojects><subproject>b</subproject></subprojects></profile></profiles>
                </project>
                """, result.text("pom.xml"));
        assertEquals(
                "converted /project/modules to <subprojects> (1 entry)",
                result.changes().get(0));
    }
}
