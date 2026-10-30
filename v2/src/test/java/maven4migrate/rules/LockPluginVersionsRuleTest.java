package maven4migrate.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import maven4migrate.testing.Outcome;
import maven4migrate.testing.TestProject;
import org.junit.jupiter.api.Test;

class LockPluginVersionsRuleTest {

    @Test
    void locksUnlockedDefaultPluginsOfThePackaging() {
        Outcome result = TestProject.create().file("pom.xml", """
                        <project>
                          <artifactId>a</artifactId>
                          <packaging>pom</packaging>
                        </project>
                        """).run(new LockPluginVersionsRule());
        assertEquals("""
                <project>
                  <artifactId>a</artifactId>
                  <packaging>pom</packaging>
                  <build>
                    <pluginManagement>
                      <plugins>
                        <plugin>
                          <groupId>org.apache.maven.plugins</groupId>
                          <artifactId>maven-clean-plugin</artifactId>
                          <version>3.5.0</version>
                        </plugin>
                        <plugin>
                          <groupId>org.apache.maven.plugins</groupId>
                          <artifactId>maven-install-plugin</artifactId>
                          <version>3.2.0</version>
                        </plugin>
                        <plugin>
                          <groupId>org.apache.maven.plugins</groupId>
                          <artifactId>maven-deploy-plugin</artifactId>
                          <version>3.2.0</version>
                        </plugin>
                      </plugins>
                    </pluginManagement>
                  </build>
                </project>
                """, result.text("pom.xml"));
    }

    @Test
    void doesNotLockPluginsAlreadyLockedInTheProject() {
        Outcome result = TestProject.create()
                .file(
                        "pom.xml",
                        "<project><packaging>pom</packaging><build><plugins>"
                                + "<plugin><artifactId>maven-clean-plugin</artifactId><version>3.4.0</version></plugin>"
                                + "</plugins></build></project>")
                .run(new LockPluginVersionsRule());
        assertFalse(result.text("pom.xml").contains("<version>3.5.0</version>"));
        assertTrue(result.text("pom.xml").contains("maven-deploy-plugin"));
    }

    @Test
    void skipsFamiliesWithAnExternalParent() {
        Outcome result = TestProject.create()
                .file(
                        "pom.xml",
                        "<project><parent><groupId>x</groupId><artifactId>y</artifactId><version>1"
                                + "</version></parent><artifactId>a</artifactId></project>")
                .run(new LockPluginVersionsRule());
        assertFalse(result.changed("pom.xml"));
    }
}
