package maven4migrate.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Optional;
import maven4migrate.testing.Outcome;
import maven4migrate.testing.TestProject;
import org.junit.jupiter.api.Test;

class MavenConfigRuleTest {

    @Test
    void removesUnknownAndRenamesDeprecatedOptions() {
        Outcome result = TestProject.create()
                .file("pom.xml", "<project/>")
                .file(".mvn/maven.config", "-B\r\n-cpu\r\n-gs\r\nglobal.xml\r\n-ep\r\nsecret\r\n-Dx=y\r\n")
                .run(new MavenConfigRule());
        assertEquals(Optional.of("-B\r\n-is\r\nglobal.xml\r\n-Dx=y\r\n"), result.textFile(".mvn/maven.config"));
        assertEquals(3, result.changes().size());
        assertEquals(1, result.warnings().size());
    }
}
