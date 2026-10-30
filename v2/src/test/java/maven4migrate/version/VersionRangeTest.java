package maven4migrate.version;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class VersionRangeTest {

    @Test
    void evaluatesRangesAndPlainMinimums() {
        VersionRange range = VersionRange.parse("[1.8,9),[11,)").orElseThrow();
        assertTrue(range.contains("1.8"));
        assertFalse(range.contains("10"));
        assertTrue(range.contains("21"));
        assertTrue(VersionRange.parse("3.6.3").orElseThrow().contains("4.0.0-rc-7"));
        assertFalse(VersionRange.parse("(,4.0.0)").orElseThrow().contains("4.0.0"));
    }

    @Test
    void replacesTheLastUpperBound() {
        assertEquals("[3.6.3,5)", VersionRange.parse("[3.6.3,4)").orElseThrow().withLastUpperBound("5", false));
        assertEquals(
                "[1,2),[3,)", VersionRange.parse("[1,2),[3,4]").orElseThrow().withLastUpperBound("", false));
    }

    @Test
    void rejectsExpressionsAndGarbage() {
        assertTrue(VersionRange.parse("${maven.version}").isEmpty());
        assertTrue(VersionRange.parse("[1,").isEmpty());
        assertTrue(VersionRange.parse("").isEmpty());
    }
}
