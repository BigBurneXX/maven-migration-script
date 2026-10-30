package maven4migrate.version;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class MavenVersionTest {

    @Test
    void comparesNumericallyAndByQualifier() {
        assertTrue(MavenVersion.isLower("3.9.0", "3.10.0"));
        assertTrue(MavenVersion.isLower("4.0.0-rc-7", "4.0.0"));
        assertTrue(MavenVersion.isLower("4.0.0-beta-4", "4.0.0-rc-1"));
        assertTrue(MavenVersion.isLower("3.0.0-M5", "3.0.0"));
        assertTrue(MavenVersion.isLower("2.22.2", "3.5.2"));
        assertTrue(MavenVersion.isLower("1.8", "17"));
        assertEquals(0, MavenVersion.compare("4", "4.0.0"));
        assertEquals(0, MavenVersion.compare("1.0-final", "1.0"));
    }
}
