package maven4migrate.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import maven4migrate.engine.RuleRegistry;
import maven4migrate.settings.OutputFormat;
import maven4migrate.settings.Settings;
import org.junit.jupiter.api.Test;

class CommandLineTest {

    private final CommandLine commandLine = new CommandLine(RuleRegistry.RULES);

    private Settings settings(String... args) throws UsageException {
        return assertInstanceOf(Command.Migrate.class, commandLine.parse(args)).settings();
    }

    @Test
    void parsesOptionsAndOptOutFlags() throws UsageException {
        Settings settings = settings(
                "--dry-run",
                "--format=json",
                "--java-version",
                "17",
                "--no-subprojects",
                "--disable",
                "check-jdk-profiles,bom-packaging",
                "dir");
        assertTrue(settings.dryRun());
        assertEquals(OutputFormat.JSON, settings.format());
        assertEquals(17, settings.javaVersion());
        assertEquals(Set.of("subprojects", "check-jdk-profiles", "bom-packaging"), settings.disabledRules());
    }

    @Test
    void appliesDefaults() throws UsageException {
        Settings settings = settings("dir");
        assertEquals(Settings.DEFAULT_MAVEN_VERSION, settings.mavenVersion());
        assertEquals(21, settings.javaVersion());
    }

    @Test
    void rejectsRequiredRulesUnknownOptionsAndBadValues() {
        assertThrows(UsageException.class, () -> commandLine.parse(new String[] {"--disable", "model-version", "d"}));
        assertThrows(UsageException.class, () -> commandLine.parse(new String[] {"--bogus", "d"}));
        assertThrows(UsageException.class, () -> commandLine.parse(new String[] {"--maven-version", "3.9.9", "d"}));
        assertThrows(UsageException.class, () -> commandLine.parse(new String[] {"--java-version", "x", "d"}));
        assertThrows(UsageException.class, () -> commandLine.parse(new String[] {}));
    }

    @Test
    void usageListsEveryOptOutFlag() {
        String usage = commandLine.usage("migrate_v2.java");
        RuleRegistry.RULES.forEach(
                rule -> rule.info().optOutFlag().ifPresent(flag -> assertTrue(usage.contains(flag))));
    }
}
