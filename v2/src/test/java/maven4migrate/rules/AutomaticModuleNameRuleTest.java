package maven4migrate.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import maven4migrate.testing.Outcome;
import maven4migrate.testing.TestProject;
import org.junit.jupiter.api.Test;

class AutomaticModuleNameRuleTest {

    @Test
    void replacesDashesInLiteralNamesAndReportsExpressions() {
        Outcome result = TestProject.create().file("pom.xml", """
                        <project><artifactId>my-lib</artifactId><build><plugins><plugin><configuration>
                          <a><Automatic-Module-Name>com.example.my-lib</Automatic-Module-Name></a>
                          <b><Automatic-Module-Name>${project.artifactId}</Automatic-Module-Name></b>
                        </configuration></plugin></plugins></build></project>
                        """).run(new AutomaticModuleNameRule());
        assertTrue(result.text("pom.xml").contains("<Automatic-Module-Name>com.example.my.lib</"));
        assertEquals(1, result.warnings().size());
    }
}
