package maven4migrate.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import maven4migrate.testing.Outcome;
import maven4migrate.testing.TestProject;
import org.junit.jupiter.api.Test;

class RootMarkerRuleTest {

    @Test
    void marksTheRootPomWhenThereIsNoMvnDirectory() {
        Outcome result = TestProject.create()
                .file("pom.xml", "<project xmlns=\"http://maven.apache.org/POM/4.1.0\"/>")
                .run(new RootMarkerRule());
        assertEquals("<project xmlns=\"http://maven.apache.org/POM/4.1.0\" root=\"true\"/>", result.text("pom.xml"));
    }

    @Test
    void leavesProjectsWithMvnDirectoryAlone() {
        Outcome result = TestProject.create()
                .file("pom.xml", "<project/>")
                .file(".mvn/jvm.config", "-Xmx1g\n")
                .run(new RootMarkerRule());
        assertFalse(result.changed("pom.xml"));
    }
}
