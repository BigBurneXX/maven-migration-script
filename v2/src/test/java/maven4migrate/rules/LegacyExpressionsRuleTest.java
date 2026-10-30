package maven4migrate.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.LinkedHashSet;
import java.util.Set;
import maven4migrate.testing.Outcome;
import maven4migrate.testing.TestProject;
import org.junit.jupiter.api.Test;

class LegacyExpressionsRuleTest {

    @Test
    void replacesRemovedAndDeprecatedExpressionsInTextCdataAndAttributes() {
        Outcome result = TestProject.create().file("pom.xml", """
                        <project>
                          <description>${pom.version} of ${artifactId}</description>
                          <properties>
                            <dir>${basedir}/x</dir>
                            <root><![CDATA[${maven.multiModuleProjectDirectory}]]></root>
                          </properties>
                          <build><plugins><plugin><configuration>
                            <echo message="${version} ${session.executionRootDirectory}"/>
                          </configuration></plugin></plugins></build>
                        </project>
                        """).run(new LegacyExpressionsRule());
        assertEquals("""
                <project>
                  <description>${project.version} of ${project.artifactId}</description>
                  <properties>
                    <dir>${project.basedir}/x</dir>
                    <root><![CDATA[${project.rootDirectory}]]></root>
                  </properties>
                  <build><plugins><plugin><configuration>
                    <echo message="${project.version} ${session.topDirectory}"/>
                  </configuration></plugin></plugins></build>
                </project>
                """, result.text("pom.xml"));
        assertEquals(4, result.changes().size());
    }

    @Test
    void keepsExpressionsThatNameAUserDefinedProperty() {
        Set<String> applied = new LinkedHashSet<>();
        assertEquals(
                "${version} ${project.basedir}",
                LegacyExpressionsRule.modernize("${version} ${basedir}", Set.of("version"), applied));
        assertEquals(Set.of("${basedir} -> ${project.basedir}"), applied);
    }
}
