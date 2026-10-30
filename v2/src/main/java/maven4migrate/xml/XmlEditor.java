package maven4migrate.xml;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * Collects text edits against one parsed document and produces the edited text.
 *
 * <p>Every operation replaces a character range of the original text; nothing else is touched, so comments,
 * attribute quoting, entity references, line endings and indentation outside the edited ranges survive byte for
 * byte. Inserted fragments are written with the document's own indentation unit and line separator.
 *
 * <p>Fragments passed to {@link #append} and {@link #insertBefore} use {@code '\n'} between lines and one
 * {@code '\t'} per indentation level relative to the insertion point; {@link #render} converts them.
 *
 * <p>Edits must not overlap (an element cannot be removed and edited inside at the same time); {@link #apply()}
 * throws {@link IllegalStateException} if they do, because that is a bug in the calling rule.
 */
public final class XmlEditor {

    private record Splice(int start, int end, String replacement, int sequence) {}

    private final String text;
    private final XmlElement root;
    private final List<Splice> splices = new ArrayList<>();
    private final String lineSeparator;
    private final String indentUnit;

    /** Creates an editor for the given document. */
    public XmlEditor(XmlDocument document) {
        this.text = document.text();
        this.root = document.root();
        this.lineSeparator = text.contains("\r\n") ? "\r\n" : "\n";
        this.indentUnit = detectIndentUnit();
    }

    /** Whether no edit has been recorded. */
    public boolean isEmpty() {
        return splices.isEmpty();
    }

    /** The line separator of the document ({@code \r\n} if it contains any, else {@code \n}). */
    public String lineSeparator() {
        return lineSeparator;
    }

    /** Replaces the characters {@code [start, end)} of the original text. */
    public void replace(int start, int end, String replacement) {
        splices.add(new Splice(start, end, replacement, splices.size()));
    }

    /** Returns the original text with all recorded edits applied. */
    public String apply() {
        List<Splice> sorted = new ArrayList<>(splices);
        sorted.sort(Comparator.comparingInt(Splice::start).thenComparingInt(Splice::sequence));
        for (int i = 1; i < sorted.size(); i++) {
            if (sorted.get(i).start() < sorted.get(i - 1).end()) {
                throw new IllegalStateException(
                        "overlapping edits at offset " + sorted.get(i).start());
            }
        }
        StringBuilder sb = new StringBuilder(text.length() + 256);
        int position = 0;
        for (Splice splice : sorted) {
            sb.append(text, position, splice.start()).append(splice.replacement());
            position = splice.end();
        }
        return sb.append(text, position, text.length()).toString();
    }

    /** Replaces the whole content of an element by escaped text (a self-closing element is expanded). */
    public void setText(XmlElement element, String value) {
        String escaped = XmlEscaping.escapeText(value);
        if (element.isSelfClosing()) {
            replace(element.start(), element.end(), openingTagOf(element) + escaped + "</" + element.name() + ">");
        } else {
            replace(element.startTagEnd(), element.endTagStart(), escaped);
        }
    }

    /**
     * Replaces the trimmed text of an element, keeping whitespace around it (e.g. a value on its own line).
     * Falls back to {@link #setText} for elements that contain anything but a single plain text node.
     */
    public void setTrimmedText(XmlElement element, String value) {
        List<XmlNode> content = element.children();
        if (element.isSelfClosing()
                || content.size() != 1
                || !(content.get(0) instanceof XmlText textNode)
                || textNode.isCdata()) {
            setText(element, value);
            return;
        }
        String raw = textNode.raw();
        int lead = 0;
        while (lead < raw.length() && Character.isWhitespace(raw.charAt(lead))) {
            lead++;
        }
        int trail = raw.length();
        while (trail > lead && Character.isWhitespace(raw.charAt(trail - 1))) {
            trail--;
        }
        replace(textNode.start() + lead, textNode.start() + trail, XmlEscaping.escapeText(value));
    }

    /** Renames an element (start and end tag). */
    public void rename(XmlElement element, String newName) {
        replace(element.nameStart(), element.nameEnd(), newName);
        if (!element.isSelfClosing()) {
            replace(element.endNameStart(), element.endNameEnd(), newName);
        }
    }

    /**
     * Removes a node. If the node is alone on its line(s), the whole line goes; if it was surrounded by blank lines,
     * one of them goes too, so no double blank line is left behind.
     */
    public void remove(XmlNode node) {
        int start = node.start();
        int end = node.end();
        int lineStart = start;
        while (lineStart > 0 && isBlank(text.charAt(lineStart - 1))) {
            lineStart--;
        }
        int lineEnd = end;
        while (lineEnd < text.length() && isBlank(text.charAt(lineEnd))) {
            lineEnd++;
        }
        boolean aloneOnLine = (lineStart == 0 || isNewline(text.charAt(lineStart - 1)))
                && (lineEnd == text.length() || isNewline(text.charAt(lineEnd)));
        if (aloneOnLine) {
            start = lineStart;
            end = skipNewline(lineEnd);
            int nextBlankLineEnd = blankLineEnd(end);
            if (nextBlankLineEnd > end && previousLineBlank(start)) {
                end = nextBlankLineEnd;
            }
        }
        replace(start, end, "");
    }

    /** Replaces an element by the given (already formatted) XML. */
    public void replaceElement(XmlElement element, String xml) {
        replace(element.start(), element.end(), xml);
    }

    /** Sets an attribute value, adding the attribute after the last existing one if necessary. */
    public void setAttribute(XmlElement element, String name, String value) {
        Optional<XmlAttribute> existing = element.attributeNode(name);
        if (existing.isPresent()) {
            replace(existing.get().valueStart(), existing.get().valueEnd(), XmlEscaping.escapeAttribute(value));
            return;
        }
        List<XmlAttribute> attributes = element.attributes();
        int position = attributes.isEmpty()
                ? element.nameEnd()
                : attributes.get(attributes.size() - 1).end();
        replace(position, position, " " + name + "=\"" + XmlEscaping.escapeAttribute(value) + "\"");
    }

    /** Removes an attribute together with the whitespace before it. */
    public void removeAttribute(XmlElement element, String name) {
        Optional<XmlAttribute> attribute = element.attributeNode(name);
        if (attribute.isEmpty()) {
            return;
        }
        int start = attribute.get().start();
        while (start > 0 && Character.isWhitespace(text.charAt(start - 1))) {
            start--;
        }
        replace(start, attribute.get().end(), "");
    }

    /** Appends a fragment as the last child of {@code parent} (a self-closing parent is expanded). */
    public void append(XmlElement parent, String fragment) {
        String body = render(fragment, childIndent(parent));
        if (parent.isSelfClosing()) {
            replace(
                    parent.start(),
                    parent.end(),
                    openingTagOf(parent) + lineSeparator + body + lineSeparator + indentOf(parent) + "</"
                            + parent.name() + ">");
            return;
        }
        Optional<XmlNode> last = parent.children().stream()
                .filter(n -> !(n instanceof XmlText t && t.isBlank()))
                .reduce((first, second) -> second);
        if (last.isEmpty()) {
            replace(
                    parent.startTagEnd(),
                    parent.endTagStart(),
                    lineSeparator + body + lineSeparator + indentOf(parent));
        } else {
            replace(last.get().end(), last.get().end(), lineSeparator + body);
        }
    }

    /** Inserts a fragment on its own line(s) directly before {@code sibling}. */
    public void insertBefore(XmlNode sibling, String fragment) {
        if (!atLineStart(sibling)) {
            replace(sibling.start(), sibling.start(), render(fragment, "") + " ");
            return;
        }
        String indent = indentOf(sibling);
        int lineStart = sibling.start() - indent.length();
        replace(lineStart, lineStart, render(fragment, indent) + lineSeparator);
    }

    /**
     * Converts a fragment ({@code '\n'} line breaks, one {@code '\t'} per level) to document style: every line is
     * prefixed with {@code baseIndent} plus the document's indentation unit per tab.
     */
    public String render(String fragment, String baseIndent) {
        String[] lines = fragment.split("\n", -1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            int tabs = 0;
            while (tabs < lines[i].length() && lines[i].charAt(tabs) == '\t') {
                tabs++;
            }
            if (i > 0) {
                sb.append(lineSeparator);
            }
            sb.append(baseIndent).append(indentUnit.repeat(tabs)).append(lines[i].substring(tabs));
        }
        return sb.toString();
    }

    /** The whitespace between the start of the node's line and the node, or "" if other text precedes it. */
    public String indentOf(XmlNode node) {
        int i = node.start();
        while (i > 0 && isBlank(text.charAt(i - 1))) {
            i--;
        }
        return i == 0 || isNewline(text.charAt(i - 1)) ? text.substring(i, node.start()) : "";
    }

    private boolean atLineStart(XmlNode node) {
        int i = node.start();
        while (i > 0 && isBlank(text.charAt(i - 1))) {
            i--;
        }
        return i == 0 || isNewline(text.charAt(i - 1));
    }

    private String childIndent(XmlElement parent) {
        List<XmlElement> elements = parent.elements();
        if (!elements.isEmpty()) {
            String indent = indentOf(elements.get(elements.size() - 1));
            if (!indent.isEmpty()) {
                return indent;
            }
        }
        return indentOf(parent) + indentUnit;
    }

    private String openingTagOf(XmlElement selfClosing) {
        return text.substring(selfClosing.start(), selfClosing.startTagEnd() - 2)
                        .stripTrailing() + ">";
    }

    private String detectIndentUnit() {
        String rootIndent = indentOf(root);
        for (XmlElement child : root.elements()) {
            String indent = indentOf(child);
            if (indent.length() > rootIndent.length() && indent.startsWith(rootIndent)) {
                return indent.substring(rootIndent.length());
            }
        }
        return "  ";
    }

    private int skipNewline(int i) {
        int j = i;
        if (j < text.length() && text.charAt(j) == '\r') {
            j++;
        }
        if (j < text.length() && text.charAt(j) == '\n') {
            j++;
        }
        return j;
    }

    /** If the line starting at {@code i} is blank, the offset after its line break; otherwise -1. */
    private int blankLineEnd(int i) {
        int j = i;
        while (j < text.length() && isBlank(text.charAt(j))) {
            j++;
        }
        return j < text.length() && isNewline(text.charAt(j)) ? skipNewline(j) : -1;
    }

    /** Whether the line before the line that starts at {@code lineStart} is blank. */
    private boolean previousLineBlank(int lineStart) {
        int i = lineStart - 1;
        if (i < 0) {
            return false;
        }
        if (text.charAt(i) == '\n') {
            i--;
        }
        if (i >= 0 && text.charAt(i) == '\r') {
            i--;
        }
        while (i >= 0 && isBlank(text.charAt(i))) {
            i--;
        }
        return i >= 0 && isNewline(text.charAt(i));
    }

    private static boolean isBlank(char c) {
        return c == ' ' || c == '\t';
    }

    private static boolean isNewline(char c) {
        return c == '\n' || c == '\r';
    }
}
