package maven4migrate.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import maven4migrate.testing.Outcome;
import maven4migrate.testing.TestProject;
import org.junit.jupiter.api.Test;

/** One test per report-only check rule; checks never modify files. */
class ChecksTest {

    @Test
    void extensionsCheckReportsCoreAndBuildExtensions() {
        Outcome result = TestProject.create()
                .file(
                        "pom.xml",
                        "<project><build><extensions><extension><groupId>a</groupId>"
                                + "<artifactId>b</artifactId></extension></extensions></build></project>")
                .file(
                        ".mvn/extensions.xml",
                        "<extensions><extension><groupId>c</groupId><artifactId>d</artifactId>"
                                + "<version>1</version></extension></extensions>")
                .run(new ExtensionsCheck());
        assertEquals(2, result.infos().size());
        assertTrue(result.changes().isEmpty());
    }

    @Test
    void encryptedPasswordsCheckFindsMaven3Secrets() {
        Outcome result = TestProject.create()
                .file("pom.xml", "<project/>")
                .file(
                        "ci/settings.xml",
                        "<settings><servers><server><password>{abcdefgh12345678=}</password>"
                                + "</server></servers></settings>")
                .file("target/settings.xml", "<settings><password>{abcdefgh12345678=}</password></settings>")
                .run(new EncryptedPasswordsCheck());
        assertEquals(1, result.warnings().size());
        assertEquals("ci/settings.xml", result.report().findings().get(0).file());
    }

    @Test
    void reactorBomImportCheckReportsImportsOfReactorProjects() {
        Outcome result = TestProject.create()
                .file(
                        "pom.xml",
                        "<project><groupId>g</groupId><artifactId>root</artifactId><version>1</version>"
                                + "<packaging>pom</packaging><modules><module>bom</module></modules>"
                                + "<dependencyManagement>"
                                + "<dependencies><dependency><groupId>g</groupId><artifactId>bom</artifactId><version>1"
                                + "</version><type>pom</type><scope>import</scope></dependency></dependencies>"
                                + "</dependencyManagement></project>")
                .file(
                        "bom/pom.xml",
                        "<project><groupId>g</groupId><artifactId>bom</artifactId><version>1</version>"
                                + "<packaging>pom</packaging></project>")
                .run(new ReactorBomImportCheck());
        assertEquals(1, result.warnings().size());
    }

    @Test
    void jdkProfilesCheckReportsProfilesForOldJdks() {
        Outcome result = TestProject.create()
                .file(
                        "pom.xml",
                        "<project><profiles>"
                                + "<profile><id>old</id><activation><jdk>1.8</jdk></activation></profile>"
                                + "<profile><id>range</id><activation><jdk>[1.8,11)</jdk></activation></profile>"
                                + "<profile><id>new</id><activation><jdk>[17,)</jdk></activation></profile>"
                                + "<profile><id>prefix</id><activation><jdk>2</jdk></activation></profile>"
                                + "</profiles></project>")
                .run(new JdkProfilesCheck());
        assertEquals(2, result.infos().size());
    }

    @Test
    void legacyLayoutCheckReportsMaven1Repositories() {
        Outcome result = TestProject.create()
                .file(
                        "pom.xml",
                        "<project><repositories><repository><id>m1</id><layout>legacy</layout>"
                                + "</repository></repositories></project>")
                .run(new LegacyLayoutCheck());
        assertEquals(1, result.warnings().size());
    }

    @Test
    void filteredResourcesCheckFindsBinaryFiles() {
        Outcome result = TestProject.create()
                .file(
                        "pom.xml",
                        "<project><build><resources><resource><directory>res</directory>"
                                + "<filtering>true</filtering></resource></resources></build></project>")
                .file("res/ok.txt", "plain text")
                .file("res/blob.bin", new byte[] {0, (byte) 0xff, (byte) 0xfe})
                .file("res/logo.png", new byte[] {(byte) 0x89, 'P', 'N', 'G'})
                .run(new FilteredResourcesCheck());
        assertEquals(1, result.warnings().size());
        assertTrue(result.warnings().get(0).contains("(blob.bin)"));
    }

    @Test
    void unresolvedParentCheckReportsInferredParentWithoutPom() {
        Outcome result = TestProject.create()
                .file("pom.xml", "<project><parent/><artifactId>a</artifactId></project>")
                .run(new UnresolvedParentCheck());
        assertEquals(1, result.warnings().size());
    }
}
