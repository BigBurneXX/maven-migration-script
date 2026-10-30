package maven4migrate.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** Invariants every registered rule must satisfy; catches mistakes when a rule is added. */
class RuleRegistryTest {

    private static final Pattern SOURCE = Pattern.compile(".*\\bS\\d+[a-z]?\\b.*|task decision.*");

    @Test
    void idsAndFlagsAreUnique() {
        Set<String> ids = new HashSet<>();
        Set<String> flags = new HashSet<>();
        for (Rule rule : RuleRegistry.RULES) {
            assertTrue(ids.add(rule.info().id()), "duplicate id " + rule.info().id());
            rule.info().optOutFlag().ifPresent(flag -> assertTrue(flags.add(flag), "duplicate flag " + flag));
        }
    }

    @Test
    void everyRuleIsDocumentedWithASource() {
        for (Rule rule : RuleRegistry.RULES) {
            RuleInfo info = rule.info();
            assertTrue(info.id().matches("[a-z][a-z0-9-]*"), info.id());
            assertFalse(info.description().isBlank(), info.id());
            assertFalse(info.rationale().isBlank(), info.id());
            assertTrue(SOURCE.matcher(info.source()).matches(), info.id() + ": " + info.source());
        }
    }

    @Test
    void requiredRulesHaveNoOptOutFlagAndRequirementsExist() {
        for (Rule rule : RuleRegistry.RULES) {
            if (rule.info().kind() == RuleKind.REQUIRED) {
                assertEquals(
                        Optional.empty(), rule.info().optOutFlag(), rule.info().id());
            }
            rule.info()
                    .requires()
                    .forEach(id -> assertTrue(RuleRegistry.find(id).isPresent(), id));
        }
    }

    @Test
    void registryOrderMatchesPhaseOne() {
        List<String> firstRules =
                RuleRegistry.RULES.stream().limit(4).map(r -> r.info().id()).toList();
        assertEquals(
                List.of("duplicate-elements", "duplicate-declarations", "combine-attributes", "model-version"),
                firstRules);
    }
}
