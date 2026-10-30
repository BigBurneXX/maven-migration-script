package maven4migrate.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Optional;
import maven4migrate.testing.Outcome;
import maven4migrate.testing.TestProject;
import org.junit.jupiter.api.Test;

class MavenWrapperRuleTest {

    @Test
    void pointsTheWrapperAtMaven4AndDropsTheStaleChecksum() {
        Outcome result = TestProject.create()
                .file("pom.xml", "<project/>")
                .file(".mvn/wrapper/maven-wrapper.properties", """
                        wrapperVersion=3.2.0
                        distributionUrl=https://mirror.example/maven2/org/apache/maven/apache-maven/3.9.6/apache-maven-3.9.6-bin.zip
                        distributionSha256Sum=abc
                        """)
                .run(new MavenWrapperRule());
        assertEquals(Optional.of("""
                wrapperVersion=3.2.0
                distributionUrl=https://mirror.example/maven2/org/apache/maven/apache-maven/4.0.0-rc-7/apache-maven-4.0.0-rc-7-bin.zip
                """), result.textFile(".mvn/wrapper/maven-wrapper.properties"));
        assertEquals(1, result.warnings().size());
        assertEquals(1, result.infos().size());
    }
}
