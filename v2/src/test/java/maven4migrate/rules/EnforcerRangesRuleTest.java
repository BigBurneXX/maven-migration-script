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
    void evaluatesVersionsDefinedByProjectProperties() {
        Outcome result = TestProject.create()
                .file(
                        "pom.xml",
                        enforcer("<requireJavaVersion><version>${jdk}</version></requireJavaVersion>")
                                .replace("<build>", "<properties><jdk>21</jdk></properties><build>"))
                .run(new EnforcerRangesRule());
        assertEquals(0, result.warnings().size());
        assertEquals(0, result.changes().size());
    }

    @Test
    void reportsPropertyVersionsThatExcludeTheTarget() {
        Outcome result = TestProject.create()
                .file(
                        "pom.xml",
                        enforcer("<requireMavenVersion><version>${range}</version></requireMavenVersion>")
                                .replace("<build>", "<properties><range>[3.6,4)</range></properties><build>"))
                .run(new EnforcerRangesRule());
        assertEquals(1, result.warnings().size());
        assertTrue(result.warnings().get(0).contains("resolves to '[3.6,4)'"));
        assertTrue(result.text("pom.xml").contains("<version>${range}</version>"));
    }

    @Test
    void stillReportsUndefinedProperties() {
        Outcome result = TestProject.create()
                .file("pom.xml", enforcer("<requireJavaVersion><version>${undefined}</version></requireJavaVersion>"))
                .run(new EnforcerRangesRule());
        assertEquals(1, result.warnings().size());
        assertTrue(result.warnings().get(0).contains("cannot evaluate"));
    }

    @Test
    void reportsPlainMinimumAboveTheTarget() {
        Outcome result = TestProject.create()
                .file("pom.xml", enforcer("<requireMavenVersion><version>4.1</version></requireMavenVersion>"))
                .run(new EnforcerRangesRule());
        assertEquals(1, result.warnings().size());
    }
}
