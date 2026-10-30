package maven4migrate.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import maven4migrate.testing.Outcome;
import maven4migrate.testing.TestProject;
import org.junit.jupiter.api.Test;

class FlattenPluginRuleTest {

    @Test
    void removesCiFriendlySetupWithItsVersionPropertyAndEmptyContainers() {
        Outcome result = TestProject.create().file("pom.xml", """
                        <project>
                          <properties>
                            <flatten.version>1.6.0</flatten.version>
                          </properties>
                          <build>
                            <plugins>
                              <!-- needed for CI-friendly versions -->
                              <plugin>
                                <groupId>org.codehaus.mojo</groupId>
                                <artifactId>flatten-maven-plugin</artifactId>
                                <version>${flatten.version}</version>
                                <configuration>
                                  <flattenMode>resolveCiFriendliesOnly</flattenMode>
                                </configuration>
                              </plugin>
                            </plugins>
                          </build>
                        </project>
                        """).run(new FlattenPluginRule());
        assertEquals("<project>\n</project>\n", result.text("pom.xml"));
        assertEquals(Optional.empty(), result.textFile(".mvn/maven-user.properties"));
    }

    @Test
    void enablesConsumerPomFlatteningForOtherModes() {
        Outcome result = TestProject.create()
                .file(
                        "pom.xml",
                        "<project><build><plugins><plugin><groupId>org.codehaus.mojo</groupId>"
                                + "<artifactId>flatten-maven-plugin</artifactId>"
                                + "<configuration><flattenMode>ossrh</flattenMode>"
                                + "</configuration></plugin></plugins></build></project>")
                .run(new FlattenPluginRule());
        assertTrue(result.textFile(".mvn/maven-user.properties")
                .orElseThrow()
                .contains("maven.consumer.pom.flatten=true"));
    }

    @Test
    void keepsCustomizedPlugin() {
        Outcome result = TestProject.create()
                .file(
                        "pom.xml",
                        "<project><build><plugins><plugin><groupId>org.codehaus.mojo</groupId>"
                                + "<artifactId>flatten-maven-plugin</artifactId>"
                                + "<configuration><pomElements/></configuration>"
                                + "</plugin></plugins></build></project>")
                .run(new FlattenPluginRule());
        assertFalse(result.changed("pom.xml"));
        assertEquals(1, result.warnings().size());
    }
}
