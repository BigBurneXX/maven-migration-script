package maven4migrate.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Set;
import maven4migrate.settings.OutputFormat;
import maven4migrate.settings.Settings;
import maven4migrate.testing.Outcome;
import maven4migrate.testing.TestProject;
import org.junit.jupiter.api.Test;

class PluginUpgradesRuleTest {

    private static String plugins(String content) {
        return "<project><build><plugins>" + content + "</plugins></build></project>";
    }

    @Test
    void raisesLiteralVersionsToMaven4Defaults() {
        Outcome result = TestProject.create()
                .file(
                        "pom.xml",
                        plugins("<plugin><artifactId>maven-surefire-plugin</artifactId>"
                                + "<version>2.22.2</version></plugin>"))
                .run(new PluginUpgradesRule());
        assertTrue(result.text("pom.xml").contains("<version>3.6.0</version>"));
    }

    @Test
    void minimalUpgradesStopAtTheMaven4Minimum() {
        Settings minimal = new Settings(
                Path.of("/project"),
                false,
                OutputFormat.TEXT,
                Settings.DEFAULT_MAVEN_VERSION,
                21,
                false,
                true,
                Set.of());
        Outcome result = TestProject.create()
                .file(
                        "pom.xml",
                        plugins("<plugin><artifactId>maven-surefire-plugin</artifactId>"
                                + "<version>2.22.2</version></plugin>"))
                .run(new PluginUpgradesRule(), minimal);
        assertTrue(result.text("pom.xml").contains("<version>3.5.2</version>"));
    }

    @Test
    void raisesTheVersionPropertyWhereItIsDefined() {
        Outcome result = TestProject.create()
                .file(
                        "pom.xml",
                        "<project><properties><enforcer.version>3.0.0</enforcer.version></properties>"
                                + "<build><plugins><plugin><artifactId>maven-enforcer-plugin</artifactId>"
                                + "<version>${enforcer.version}</version></plugin></plugins></build></project>")
                .run(new PluginUpgradesRule());
        assertTrue(result.text("pom.xml").contains("<enforcer.version>3.5.0</enforcer.version>"));
    }

    @Test
    void replacesPreReleaseByLatestPreReleaseOrStableVersion() {
        Outcome result = TestProject.create()
                .file(
                        "pom.xml",
                        plugins("<plugin><artifactId>maven-install-plugin</artifactId><version>4.0.0-beta-1"
                                + "</version></plugin><plugin><artifactId>maven-resources-plugin</artifactId>"
                                + "<version>4.0.0-beta-1</version></plugin>"))
                .run(new PluginUpgradesRule());
        assertTrue(result.text("pom.xml").contains("<version>4.0.0-beta-2</version>"));
        assertTrue(result.text("pom.xml").contains("<version>3.5.0</version>"));
    }

    @Test
    void skipsShadePluginWithCustomTransformers() {
        String pom = plugins("<plugin><artifactId>maven-shade-plugin</artifactId><version>3.2.4</version>"
                + "<configuration><transformers><transformer implementation=\"x.Custom\"/></transformers>"
                + "</configuration></plugin>");
        Outcome result = TestProject.create().file("pom.xml", pom).run(new PluginUpgradesRule());
        assertFalse(result.changed("pom.xml"));
        assertEquals(1, result.warnings().size());
    }

    @Test
    void replacesTheUnmaintainedScalaPlugin() {
        Outcome result = TestProject.create()
                .file(
                        "pom.xml",
                        plugins("<plugin><groupId>org.scala-tools</groupId><artifactId>maven-scala-plugin"
                                + "</artifactId><version>2.15.2</version></plugin>"))
                .run(new PluginUpgradesRule());
        assertTrue(result.text("pom.xml")
                .contains("<groupId>net.alchim31.maven</groupId><artifactId>"
                        + "scala-maven-plugin</artifactId><version>4.9.5</version>"));
    }
}
