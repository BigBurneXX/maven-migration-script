package maven4migrate.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;

import maven4migrate.testing.Outcome;
import maven4migrate.testing.TestProject;
import org.junit.jupiter.api.Test;

class DeprecatedElementsRuleTest {

    @Test
    void removesReportsAndPluginGoalsAndMovesNotifierAddress() {
        Outcome result = TestProject.create().file("pom.xml", """
                        <project>
                          <ciManagement>
                            <notifiers>
                              <notifier>
                                <address>dev@example.org</address>
                              </notifier>
                            </notifiers>
                          </ciManagement>
                          <reports>
                            <report>x</report>
                          </reports>
                          <build>
                            <plugins>
                              <plugin>
                                <artifactId>maven-x-plugin</artifactId>
                                <goals>
                                  <goal>run</goal>
                                </goals>
                              </plugin>
                            </plugins>
                          </build>
                        </project>
                        """).run(new DeprecatedElementsRule());
        assertEquals("""
                <project>
                  <ciManagement>
                    <notifiers>
                      <notifier>
                        <configuration>
                          <address>dev@example.org</address>
                        </configuration>
                      </notifier>
                    </notifiers>
                  </ciManagement>
                  <build>
                    <plugins>
                      <plugin>
                        <artifactId>maven-x-plugin</artifactId>
                      </plugin>
                    </plugins>
                  </build>
                </project>
                """, result.text("pom.xml"));
        assertEquals(3, result.changes().size());
    }
}
