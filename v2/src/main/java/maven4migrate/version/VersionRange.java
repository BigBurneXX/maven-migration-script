package maven4migrate.version;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * A Maven / enforcer version requirement: a plain minimum such as {@code 3.6.3}, or one or more ranges such as
 * {@code [3.6.3,4)} or {@code [1.8,9),[11,)}.
 *
 * <p>A plain version means "at least this version", which is how the enforcer rules interpret it.
 */
public final class VersionRange {

    /**
     * One bracketed range.
     *
     * @param lowerInclusive {@code [} rather than {@code (}
     * @param lower lower bound, or "" for unbounded
     * @param upper upper bound, or "" for unbounded
     * @param upperInclusive {@code ]} rather than {@code )}
     * @param start offset of the opening bracket in the specification
     * @param end offset just after the closing bracket
     */
    public record Part(boolean lowerInclusive, String lower, String upper, boolean upperInclusive, int start, int end) {

        boolean contains(String version) {
            boolean lowerOk = lower.isEmpty()
                    || (lowerInclusive
                            ? MavenVersion.compare(version, lower) >= 0
                            : MavenVersion.compare(version, lower) > 0);
            boolean upperOk = upper.isEmpty()
                    || (upperInclusive
                            ? MavenVersion.compare(version, upper) <= 0
                            : MavenVersion.compare(version, upper) < 0);
            return lowerOk && upperOk;
        }
    }

    private final String specification;
    private final List<Part> parts;
    private final boolean plainMinimum;

    private VersionRange(String specification, List<Part> parts, boolean plainMinimum) {
        this.specification = specification;
        this.parts = List.copyOf(parts);
        this.plainMinimum = plainMinimum;
    }

    /** Parses a specification; empty if it is blank, contains an expression or is malformed. */
    public static Optional<VersionRange> parse(String specification) {
        String spec = specification.trim();
        if (spec.isEmpty() || spec.contains("${")) {
            return Optional.empty();
        }
        if (spec.charAt(0) != '[' && spec.charAt(0) != '(') {
            return spec.matches("[0-9A-Za-z._-]+")
                    ? Optional.of(new VersionRange(spec, List.of(), true))
                    : Optional.empty();
        }
        return parseRanges(spec);
    }

    private static Optional<VersionRange> parseRanges(String spec) {
        List<Part> parts = new ArrayList<>();
        int i = 0;
        while (i < spec.length()) {
            Optional<Part> part = parsePart(spec, i);
            if (part.isEmpty()) {
                return Optional.empty();
            }
            parts.add(part.get());
            i = part.get().end();
            while (i < spec.length() && (spec.charAt(i) == ',' || Character.isWhitespace(spec.charAt(i)))) {
                i++;
            }
        }
        return parts.isEmpty() ? Optional.empty() : Optional.of(new VersionRange(spec, parts, false));
    }

    /** Parses one bracketed range starting at {@code start}; empty if it is malformed. */
    private static Optional<Part> parsePart(String spec, int start) {
        char open = spec.charAt(start);
        if (open != '[' && open != '(') {
            return Optional.empty();
        }
        int close = start + 1;
        while (close < spec.length() && spec.charAt(close) != ']' && spec.charAt(close) != ')') {
            close++;
        }
        if (close >= spec.length()) {
            return Optional.empty();
        }
        String inner = spec.substring(start + 1, close);
        int comma = inner.indexOf(',');
        String lower = comma < 0 ? inner.trim() : inner.substring(0, comma).trim();
        String upper = comma < 0 ? inner.trim() : inner.substring(comma + 1).trim();
        return Optional.of(new Part(open == '[', lower, upper, spec.charAt(close) == ']', start, close + 1));
    }

    /** Whether the requirement is a plain minimum version rather than bracketed ranges. */
    public boolean isPlainMinimum() {
        return plainMinimum;
    }

    /** The bracketed ranges in order (empty for a plain minimum). */
    public List<Part> parts() {
        return parts;
    }

    /** The (trimmed) specification text. */
    public String specification() {
        return specification;
    }

    /** Whether the version satisfies the requirement. */
    public boolean contains(String version) {
        if (plainMinimum) {
            return MavenVersion.compare(version, specification) >= 0;
        }
        return parts.stream().anyMatch(part -> part.contains(version));
    }

    /**
     * The specification with the upper bound of the last range replaced. An empty {@code newUpper} makes the range
     * unbounded. Must not be called for a plain minimum.
     */
    public String withLastUpperBound(String newUpper, boolean inclusive) {
        Part last = parts.get(parts.size() - 1);
        String rebuilt = (last.lowerInclusive() ? "[" : "(") + last.lower() + "," + newUpper
                + (inclusive && !newUpper.isEmpty() ? "]" : ")");
        return specification.substring(0, last.start()) + rebuilt + specification.substring(last.end());
    }
}
