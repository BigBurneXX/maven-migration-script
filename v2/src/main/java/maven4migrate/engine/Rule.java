package maven4migrate.engine;

/**
 * A migration rule: metadata ({@link #info()}) plus detection ({@link RuleStep#detect}); applying the detected plan
 * is done generically by the {@link Engine}.
 *
 * <p>To add a rule: implement this interface in one file under {@code maven4migrate.rules} and add an instance to
 * {@link RuleRegistry#RULES} at the right position. Nothing else needs to change (see docs/ARCHITECTURE.md).
 *
 * <p>A rule that needs several passes (because the second pass must see the result of the first) returns a plan
 * with a follow-up step ({@link RulePlan.Builder#then}).
 */
public interface Rule extends RuleStep {

    /** What the rule does, why, and the source of that knowledge. */
    RuleInfo info();
}
