package maven4migrate.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import maven4migrate.testing.Outcome;
import maven4migrate.testing.TestProject;
import org.junit.jupiter.api.Test;

class DependencyInferenceRuleTest {

    private static TestProject project(String dependencies) {
        return TestProject.create()
                .file(
                        "pom.xml",
                        "<project><groupId>g</groupId><artifactId>root</artifactId><version>1.0</version>"
                                + "<packaging>pom</packaging>"
                                + "<modules><module>a</module><module>b</module></modules></project>")
                .file(
                        "a/pom.xml",
                        "<project><parent><groupId>g</groupId><artifactId>root</artifactId>"
                                + "<version>1.0</version></parent><artifactId>a</artifactId></project>")
                .file(
                        "b/pom.xml",
                        "<project><parent><groupId>g</groupId><artifactId>root</artifactId>"
                                + "<version>1.0</version></parent><artifactId>b</artifactId>" + dependencies
                                + "</project>");
    }

    @Test
    void removesVersionOfReactorDependency() {
        Outcome result = project("<dependencies><dependency><groupId>g</groupId><artifactId>a</artifactId>"
                        + "<version>${project.version}</version></dependency></dependencies>")
                .run(new DependencyInferenceRule());
        assertFalse(result.text("b/pom.xml").contains("<version>${project.version}</version>"));
        assertEquals(1, result.changes().size());
    }

    @Test
    void keepsVersionThatDiffersFromTheReactorVersion() {
        Outcome result = project("<dependencies><dependency><groupId>g</groupId><artifactId>a</artifactId>"
                        + "<version>0.9</version></dependency></dependencies>")
                .run(new DependencyInferenceRule());
        assertFalse(result.changed("b/pom.xml"));
    }

    @Test
    void ignoresProfileDependenciesWhichMavenDoesNotInfer() {
        Outcome result = project("<profiles><profile><dependencies><dependency><groupId>g</groupId>"
                        + "<artifactId>a</artifactId><version>1.0</version></dependency></dependencies></profile>"
                        + "</profiles>")
                .run(new DependencyInferenceRule());
        assertTrue(result.changes().isEmpty());
    }
}
