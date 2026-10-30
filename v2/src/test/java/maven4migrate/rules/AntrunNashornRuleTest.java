package maven4migrate.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import maven4migrate.testing.Outcome;
import maven4migrate.testing.TestProject;
import org.junit.jupiter.api.Test;

class AntrunNashornRuleTest {

    @Test
    void addsNashornBeforeTheConfiguration() {
        Outcome result = TestProject.create().file("pom.xml", """
                        <project>
                          <build>
                            <plugins>
                              <plugin>
                                <artifactId>maven-antrun-plugin</artifactId>
                                <configuration>
                                  <target><script language="JavaScript">print(1)</script></target>
                                </configuration>
                              </plugin>
                            </plugins>
                          </build>
                        </project>
                        """).run(new AntrunNashornRule());
        assertEquals("""
                <project>
                  <build>
                    <plugins>
                      <plugin>
                        <artifactId>maven-antrun-plugin</artifactId>
                        <dependencies>
                          <dependency>
                            <groupId>org.openjdk.nashorn</groupId>
                            <artifactId>nashorn-core</artifactId>
                            <version>15.7</version>
                          </dependency>
                        </dependencies>
                        <configuration>
                          <target><script language="JavaScript">print(1)</script></target>
                        </configuration>
                      </plugin>
                    </plugins>
                  </build>
                </project>
                """, result.text("pom.xml"));
    }

    @Test
    void ignoresAntrunWithoutJavaScript() {
        Outcome result = TestProject.create()
                .file(
                        "pom.xml",
                        "<project><build><plugins><plugin><artifactId>maven-antrun-plugin</artifactId>"
                                + "<configuration><target><echo message=\"x\"/></target></configuration></plugin>"
                                + "</plugins></build></project>")
                .run(new AntrunNashornRule());
        assertFalse(result.changed("pom.xml"));
    }
}
