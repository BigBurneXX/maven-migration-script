package maven4migrate.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import maven4migrate.testing.Outcome;
import maven4migrate.testing.TestProject;
import org.junit.jupiter.api.Test;

class MavenPropertiesFileRuleTest {

    @Test
    void renamesTheDeprecatedFile() {
        Outcome result = TestProject.create()
                .file("pom.xml", "<project/>")
                .file(".mvn/maven.properties", "a=b\n")
                .run(new MavenPropertiesFileRule());
        assertEquals(Optional.of("a=b\n"), result.textFile(".mvn/maven-user.properties"));
        assertEquals(Optional.empty(), result.textFile(".mvn/maven.properties"));
    }

    @Test
    void warnsWhenBothFilesExist() {
        Outcome result = TestProject.create()
                .file("pom.xml", "<project/>")
                .file(".mvn/maven.properties", "a=b\n")
                .file(".mvn/maven-user.properties", "c=d\n")
                .run(new MavenPropertiesFileRule());
        assertTrue(result.changes().isEmpty());
        assertEquals(1, result.warnings().size());
    }
}
