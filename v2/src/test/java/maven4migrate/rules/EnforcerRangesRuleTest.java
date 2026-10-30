package maven4migrate.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import maven4migrate.testing.Outcome;
import maven4migrate.testing.TestProject;
import org.junit.jupiter.api.Test;

class EnforcerRangesRuleTest {

    private static String enforcer(String rules) {
        return "<project><build><plugins><plugin><artifactId>maven-enforcer-plugin</artifactId><configuration>"
                + "<rules>" + rules + "</rules></configuration></plugin></plugins></build></project>";
    }

    @Test
    void widensUpperBoundsThatExcludeTheTargets() {
        Outcome result = TestProject.create()
                .file(
                        "pom.xml",
                        enforcer("<requireMavenVersion><version>[3.6.3,4)</version></requireMavenVersion>"
                                + "<requireJavaVersion><version>[1.8,12)</version></requireJavaVersion>"))
                .run(new EnforcerRangesRule());
        assertTrue(result.text("pom.xml").contains("<version>[3.6.3,5)</version>"));
        assertTrue(result.text("pom.xml").contains("<version>[1.8,)</version>"));
    }

    @Test
    void reportsPlainMinimumAboveTheTarget() {
        Outcome result = TestProject.create()
                .file("pom.xml", enforcer("<requireMavenVersion><version>4.1</version></requireMavenVersion>"))
                .run(new EnforcerRangesRule());
        assertEquals(1, result.warnings().size());
    }
}
