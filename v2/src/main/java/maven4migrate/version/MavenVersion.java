package maven4migrate.version;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import maven4migrate.util.Nullable;

/**
 * Compares version strings like Maven's {@code ComparableVersion} does for the versions that occur in practice.
 *
 * <p>A version is split at {@code .}, {@code -}, {@code _} and at digit/letter transitions. Numbers compare
 * numerically; qualifiers compare in the order {@code alpha < beta < milestone < rc < snapshot < "" (release) < sp},
 * unknown qualifiers sort after {@code sp} alphabetically. Trailing zeros and empty qualifiers are ignored, so
 * {@code 4 == 4.0.0} and {@code 4.0.0-rc-7 < 4.0.0}. Aliases: {@code a, b, m, cr, ga, final, release}.
 *
 * <p>Simplification compared to Maven: no list nesting rules; sufficient for plugin and Maven versions.
 */
public final class MavenVersion {

    private static final List<String> QUALIFIER_ORDER =
            List.of("alpha", "beta", "milestone", "rc", "snapshot", "", "sp");

    private MavenVersion() {}

    /** Compares two versions; negative if {@code a < b}, zero if equal, positive if {@code a > b}. */
    public static int compare(String a, String b) {
        List<Object> left = items(a);
        List<Object> right = items(b);
        for (int i = 0; i < Math.max(left.size(), right.size()); i++) {
            int result = compareItems(i < left.size() ? left.get(i) : null, i < right.size() ? right.get(i) : null);
            if (result != 0) {
                return result;
            }
        }
        return 0;
    }

    /** Whether {@code version} is strictly lower than {@code other}. */
    public static boolean isLower(String version, String other) {
        return compare(version, other) < 0;
    }

    private static int compareItems(@Nullable Object a, @Nullable Object b) {
        if (a == null && b == null) {
            return 0;
        }
        if (a == null) {
            return -compareItems(b, null);
        }
        if (b == null) {
            return a instanceof Long number ? Long.signum(number) : compareQualifiers((String) a, "");
        }
        if (a instanceof Long x && b instanceof Long y) {
            return Long.compare(x, y);
        }
        if (a instanceof Long) {
            return 1;
        }
        if (b instanceof Long) {
            return -1;
        }
        return compareQualifiers((String) a, (String) b);
    }

    private static int compareQualifiers(String a, String b) {
        int x = QUALIFIER_ORDER.indexOf(a);
        int y = QUALIFIER_ORDER.indexOf(b);
        if (x >= 0 && y >= 0) {
            return Integer.compare(x, y);
        }
        if (x >= 0) {
            return -1;
        }
        if (y >= 0) {
            return 1;
        }
        return a.compareTo(b);
    }

    private static List<Object> items(String version) {
        List<Object> result = new ArrayList<>();
        String v = version.trim().toLowerCase(Locale.ROOT);
        StringBuilder current = new StringBuilder();
        boolean currentIsDigit = false;
        for (int i = 0; i <= v.length(); i++) {
            char c = i < v.length() ? v.charAt(i) : '.';
            boolean separator = c == '.' || c == '-' || c == '_';
            boolean digit = Character.isDigit(c);
            boolean transition = current.length() > 0 && digit != currentIsDigit;
            if (separator || transition) {
                if (current.length() > 0) {
                    result.add(item(current.toString()));
                    current.setLength(0);
                }
                if (separator) {
                    continue;
                }
            }
            current.append(c);
            currentIsDigit = digit;
        }
        while (!result.isEmpty() && isNullItem(result.get(result.size() - 1))) {
            result.remove(result.size() - 1);
        }
        return result;
    }

    private static boolean isNullItem(Object item) {
        return Objects.equals(item, 0L) || "".equals(item);
    }

    private static Object item(String token) {
        if (Character.isDigit(token.charAt(0))) {
            try {
                return Long.parseLong(token);
            } catch (NumberFormatException e) {
                return Long.MAX_VALUE;
            }
        }
        return switch (token) {
            case "a" -> "alpha";
            case "b" -> "beta";
            case "m" -> "milestone";
            case "cr" -> "rc";
            case "ga", "final", "release" -> "";
            default -> token;
        };
    }
}
