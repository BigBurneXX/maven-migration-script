package maven4migrate.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import maven4migrate.testing.Outcome;
import maven4migrate.testing.TestProject;
import org.junit.jupiter.api.Test;

class NoHttpAllowlistRuleTest {

    private static final String CONFIG = "<?xml version=\"1.0\"?>\n"
            + "<!DOCTYPE module PUBLIC \"-//Puppy Crawl//DTD Check Configuration 1.2//EN\""
            + " \"https://checkstyle.org/dtds/configuration_1_2.dtd\">\n"
            + "<module name=\"com.puppycrawl.tools.checkstyle.Checker\">\n"
            + "\t<module name=\"io.spring.nohttp.checkstyle.check.NoHttpCheck\"/>\n"
            + "</module>\n";

    private static String pom(String modelVersion, String configLocation) {
        return "<project>\n  <modelVersion>" + modelVersion + "</modelVersion>\n  <build><plugins><plugin>\n"
                + "    <artifactId>maven-checkstyle-plugin</artifactId>\n"
                + "    <dependencies><dependency><groupId>io.spring.nohttp</groupId>"
                + "<artifactId>nohttp-checkstyle</artifactId><version>0.0.11</version></dependency></dependencies>\n"
                + "    <executions><execution><configuration><configLocation>" + configLocation
                + "</configLocation></configuration></execution></executions>\n"
                + "  </plugin></plugins></build>\n</project>\n";
    }

    @Test
    void addsTheAllowlistToTheProjectConfiguration() {
        Outcome result = TestProject.create()
                .file("pom.xml", pom("4.1.0", "src/checkstyle/nohttp.xml"))
                .file("src/checkstyle/nohttp.xml", CONFIG)
                .run(new NoHttpAllowlistRule());
        assertEquals(
                "<?xml version=\"1.0\"?>\n"
                        + "<!DOCTYPE module PUBLIC \"-//Puppy Crawl//DTD Check Configuration 1.2//EN\""
                        + " \"https://checkstyle.org/dtds/configuration_1_2.dtd\">\n"
                        + "<module name=\"com.puppycrawl.tools.checkstyle.Checker\">\n"
                        + "\t<module name=\"io.spring.nohttp.checkstyle.check.NoHttpCheck\">\n"
                        + "\t\t<property name=\"allowlist\" value=\"" + NoHttpAllowlistRule.PATTERN + "\"/>\n"
                        + "\t</module>\n"
                        + "</module>\n",
                result.textFile("src/checkstyle/nohttp.xml").orElseThrow());
        assertEquals(1, result.changes().size());
        assertEquals(0, result.warnings().size());
    }

    @Test
    void isIdempotentAndResolvesBasedirLocations() {
        Outcome first = TestProject.create()
                .file("pom.xml", pom("4.1.0", "${project.basedir}/nohttp.xml"))
                .file("nohttp.xml", CONFIG)
                .run(new NoHttpAllowlistRule());
        String migrated = first.textFile("nohttp.xml").orElseThrow();
        Outcome second = TestProject.create()
                .file("pom.xml", pom("4.1.0", "${project.basedir}/nohttp.xml"))
                .file("nohttp.xml", migrated)
                .run(new NoHttpAllowlistRule());
        assertEquals(1, first.changes().size());
        assertEquals(0, second.changes().size());
        assertEquals(0, second.warnings().size());
    }

    @Test
    void doesNothingForModel400() {
        Outcome result = TestProject.create()
                .file("pom.xml", pom("4.0.0", "nohttp.xml"))
                .file("nohttp.xml", CONFIG)
                .run(new NoHttpAllowlistRule());
        assertEquals(0, result.changes().size());
        assertEquals(0, result.warnings().size());
    }

    @Test
    void reportsExistingAllowlistsAndConfigurationsOutsideTheProject() {
        String secondPlugin = "</plugin>\n<plugin><artifactId>maven-checkstyle-plugin</artifactId>"
                + "<dependencies><dependency><groupId>io.spring.nohttp</groupId>"
                + "<artifactId>nohttp-checkstyle</artifactId></dependency></dependencies>"
                + "<configuration><configLocation>classpath:nohttp.xml</configLocation></configuration></plugin>";
        Outcome result = TestProject.create()
                .file("pom.xml", pom("4.1.0", "nohttp.xml").replace("</plugin>", secondPlugin))
                .file(
                        "nohttp.xml",
                        CONFIG.replace(
                                "NoHttpCheck\"/>",
                                "NoHttpCheck\"><property name=\"allowlistFileName\" value=\"a.txt\"/></module>"))
                .run(new NoHttpAllowlistRule());
        assertEquals(0, result.changes().size());
        assertEquals(2, result.warnings().size());
        assertTrue(result.warnings().stream().anyMatch(w -> w.contains("allowlistFileName")));
        assertTrue(result.warnings().stream().anyMatch(w -> w.contains("classpath:nohttp.xml")));
    }
}
