package maven4migrate.rules;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import maven4migrate.testing.Outcome;
import maven4migrate.testing.TestProject;
import org.junit.jupiter.api.Test;

class BomPackagingRuleTest {

    private static final String MANAGED = "<dependencyManagement><dependencies><dependency><groupId>x</groupId>"
            + "<artifactId>y</artifactId><version>1</version></dependency></dependencies></dependencyManagement>";

    @Test
    void usesBomPackagingForABillOfMaterials() {
        Outcome result = TestProject.create()
                .file(
                        "pom.xml",
                        "<project><artifactId>demo-bom</artifactId><packaging>pom</packaging>" + MANAGED + "</project>")
                .run(new BomPackagingRule());
        assertTrue(result.text("pom.xml").contains("<packaging>bom</packaging>"));
    }

    @Test
    void keepsParentsAndPomsWithABuild() {
        Outcome result = TestProject.create()
                .file(
                        "pom.xml",
                        "<project><artifactId>demo-bom</artifactId><packaging>pom</packaging>" + MANAGED
                                + "<build/></project>")
                .run(new BomPackagingRule());
        assertFalse(result.changed("pom.xml"));
    }

    @Test
    void requiresARecognisableBom() {
        Outcome result = TestProject.create()
                .file(
                        "pom.xml",
                        "<project><artifactId>dependencies</artifactId><packaging>pom</packaging>" + MANAGED
                                + "</project>")
                .run(new BomPackagingRule());
        assertFalse(result.changed("pom.xml"));
    }
}
