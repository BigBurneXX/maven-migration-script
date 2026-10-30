package maven4migrate.rules.support;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Small helpers for {@code ${...}} expressions and Java levels as they appear in POMs. */
public final class Expressions {

    private static final Pattern SINGLE_EXPRESSION = Pattern.compile("^\\$\\{([^}]+)}$");

    private Expressions() {}

    /** The property name if the whole value is exactly one expression, e.g. {@code ${java.version}}. */
    public static Optional<String> singlePropertyReference(String value) {
        Matcher matcher = SINGLE_EXPRESSION.matcher(value);
        return matcher.matches() ? Optional.of(matcher.group(1)) : Optional.empty();
    }

    /** The reference text for a property name: {@code name -> ${name}}. */
    public static String reference(String propertyName) {
        return "${" + propertyName + "}";
    }

    /**
     * Parses a Java level as used by {@code source}/{@code target}/{@code release}: {@code 1.8 -> 8}, {@code 17 -> 17};
     * empty if it is not a plain number.
     */
    public static Optional<Integer> javaLevel(String value) {
        String text = value.trim();
        if (text.startsWith("1.")) {
            text = text.substring(2);
        }
        try {
            return Optional.of(Integer.parseInt(text));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }
}
