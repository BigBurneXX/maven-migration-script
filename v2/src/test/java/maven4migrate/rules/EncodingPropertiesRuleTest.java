package maven4migrate.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import maven4migrate.testing.Outcome;
import maven4migrate.testing.TestProject;
import org.junit.jupiter.api.Test;

class EncodingPropertiesRuleTest {

    @Test
    void removesUtf8PropertiesAndTheEmptyBlock() {
        Outcome result = TestProject.create().file("pom.xml", """
                        <project>
                          <properties>
                            <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
                            <project.reporting.outputEncoding>utf-8</project.reporting.outputEncoding>
                          </properties>
                        </project>
                        """).run(new EncodingPropertiesRule());
        assertEquals("<project>\n</project>\n", result.text("pom.xml"));
    }

    @Test
    void keepsChildOverrideOfDifferentParentEncoding() {
        Outcome result = TestProject.create()
                .file(
                        "pom.xml",
                        "<project><groupId>g</groupId><artifactId>p</artifactId><version>1</version>"
                                + "<packaging>pom</packaging><modules><module>c</module></modules><properties>"
                                + "<project.build.sourceEncoding>ISO-8859-1</project.build.sourceEncoding></properties>"
                                + "</project>")
                .file(
                        "c/pom.xml",
                        "<project><parent><groupId>g</groupId><artifactId>p</artifactId><version>1"
                                + "</version></parent><artifactId>c</artifactId>"
                                + "<properties><project.build.sourceEncoding>"
                                + "UTF-8</project.build.sourceEncoding></properties></project>")
                .run(new EncodingPropertiesRule());
        assertFalse(result.changed("c/pom.xml"));
    }

    @Test
    void keepsPropertiesWhenTheParentIsExternal() {
        Outcome result = TestProject.create()
                .file(
                        "pom.xml",
                        "<project><parent><groupId>x</groupId><artifactId>y</artifactId><version>1"
                                + "</version></parent><properties><project.build.sourceEncoding>UTF-8"
                                + "</project.build.sourceEncoding></properties></project>")
                .run(new EncodingPropertiesRule());
        assertFalse(result.changed("pom.xml"));
    }
}
