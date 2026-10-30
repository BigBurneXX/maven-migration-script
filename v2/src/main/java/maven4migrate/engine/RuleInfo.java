package maven4migrate.engine;

import java.util.Optional;
import java.util.Set;
import maven4migrate.settings.Settings;

/**
 * The description of a rule: what it does, why it is safe, and where that knowledge comes from.
 *
 * <p>This metadata is printed by {@code --list-rules}, written to the JSON output and used to build the command
 * line flags, so a new rule needs no change outside its own file and the registry.
 *
 * @param id stable identifier used in logs, JSON and {@code --disable}, e.g. {@code parent-inference}
 * @param kind whether the rule can be disabled
 * @param description one line: what the rule changes
 * @param rationale one line: why the change is needed or safe
 * @param source references into SOURCES.md, e.g. {@code S4, S11b}
 * @param optOutFlag optional dedicated command line flag that disables the rule, e.g. {@code --no-subprojects}
 * @param requires ids of rules that must be enabled for this rule to run
 */
public record RuleInfo(
        String id,
        RuleKind kind,
        String description,
        String rationale,
        String source,
        Optional<String> optOutFlag,
        Set<String> requires) {

    /** Copies the set of required rules. */
    public RuleInfo {
        requires = Set.copyOf(requires);
    }

    /** Metadata of a rule that cannot be disabled. */
    public static RuleInfo required(String id, String description, String rationale, String source) {
        return new RuleInfo(id, RuleKind.REQUIRED, description, rationale, source, Optional.empty(), Set.of());
    }

    /** Metadata of an optional rule without a dedicated flag (it can still be disabled with {@code --disable}). */
    public static RuleInfo optional(String id, String description, String rationale, String source) {
        return new RuleInfo(id, RuleKind.OPTIONAL, description, rationale, source, Optional.empty(), Set.of());
    }

    /** A copy with a dedicated opt-out flag. */
    public RuleInfo withOptOutFlag(String flag) {
        return new RuleInfo(id, kind, description, rationale, source, Optional.of(flag), requires);
    }

    /** A copy that only runs while the given rule is enabled. */
    public RuleInfo requiring(String ruleId) {
        return new RuleInfo(id, kind, description, rationale, source, optOutFlag, Set.of(ruleId));
    }

    /** Whether the rule runs with the given settings (not disabled, and no required rule disabled). */
    public boolean isEnabled(Settings settings) {
        return !settings.disabledRules().contains(id)
                && requires.stream().noneMatch(settings.disabledRules()::contains);
    }
}
