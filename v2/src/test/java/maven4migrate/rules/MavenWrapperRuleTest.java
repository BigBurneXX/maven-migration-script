package maven4migrate.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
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

    @Test
    void alsoUpdatesTheWrappersOfSubprojectsThatAreBuiltOnTheirOwn() {
        Outcome result = TestProject.create()
                .file("pom.xml", "<project><modules><module>a</module><module>b</module></modules></project>")
                .file("a/pom.xml", "<project/>")
                .file("a/.mvn/wrapper/maven-wrapper.properties", """
                        distributionUrl=https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/3.9.9/apache-maven-3.9.9-bin.zip
                        """)
                .file("b/pom.xml", "<project/>")
                .file("other/.mvn/wrapper/maven-wrapper.properties", """
                        distributionUrl=https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/3.9.9/apache-maven-3.9.9-bin.zip
                        """)
                .run(new MavenWrapperRule());
        assertEquals(Optional.of("""
                distributionUrl=https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/4.0.0-rc-7/apache-maven-4.0.0-rc-7-bin.zip
                """), result.textFile("a/.mvn/wrapper/maven-wrapper.properties"));
        assertEquals(
                Optional.of("""
                distributionUrl=https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/3.9.9/apache-maven-3.9.9-bin.zip
                """),
                result.textFile("other/.mvn/wrapper/maven-wrapper.properties"),
                "only wrappers of reactor projects are migrated");
        assertEquals(
                List.of("a/.mvn/wrapper/maven-wrapper.properties: distributionUrl Maven 3.9.9 -> 4.0.0-rc-7"),
                result.report().changes().stream()
                        .map(change -> change.file() + ": " + change.message())
                        .toList());
    }
}
