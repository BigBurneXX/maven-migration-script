package maven4migrate.xml;

import java.util.Optional;

/** Expanding and creating XML character and entity references. */
public final class XmlEscaping {

    /**
     * The byte order mark character U+FEFF. Written as a number so that the sources stay pure ASCII: JDK 17 reads
     * source files in the platform charset (UTF-8 became the default only in JDK 18, JEP 400).
     */
    public static final char BYTE_ORDER_MARK = 0xFEFF;

    private XmlEscaping() {}

    /**
     * Expands the five predefined entities and numeric character references. Unknown references (which only a DTD
     * could define) are kept literally, so decoding never fails.
     */
    public static String decode(String raw) {
        if (raw.indexOf('&') < 0) {
            return raw;
        }
        StringBuilder sb = new StringBuilder(raw.length());
        int i = 0;
        while (i < raw.length()) {
            char c = raw.charAt(i);
            int semicolon = c == '&' ? raw.indexOf(';', i) : -1;
            Optional<String> replacement =
                    semicolon > i ? reference(raw.substring(i + 1, semicolon)) : Optional.empty();
            if (replacement.isPresent()) {
                sb.append(replacement.get());
                i = semicolon + 1;
            } else {
                sb.append(c);
                i++;
            }
        }
        return sb.toString();
    }

    /** Escapes text content: {@code &}, {@code <} and {@code >}. */
    public static String escapeText(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /** Escapes an attribute value written between double quotes. */
    public static String escapeAttribute(String value) {
        return escapeText(value).replace("\"", "&quot;");
    }

    private static Optional<String> reference(String name) {
        return switch (name) {
            case "lt" -> Optional.of("<");
            case "gt" -> Optional.of(">");
            case "amp" -> Optional.of("&");
            case "quot" -> Optional.of("\"");
            case "apos" -> Optional.of("'");
            default -> numericReference(name);
        };
    }

    private static Optional<String> numericReference(String name) {
        try {
            if (name.startsWith("#x") || name.startsWith("#X")) {
                return Optional.of(Character.toString(Integer.parseInt(name.substring(2), 16)));
            }
            if (name.startsWith("#")) {
                return Optional.of(Character.toString(Integer.parseInt(name.substring(1))));
            }
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        return Optional.empty();
    }
}
