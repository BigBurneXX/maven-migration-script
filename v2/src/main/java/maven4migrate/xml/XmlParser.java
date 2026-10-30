package maven4migrate.xml;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import maven4migrate.util.Nullable;

/**
 * A small, lossless XML tokenizer for POM-like documents.
 *
 * <p>Why not the JDK's DOM/SAX: they normalise attribute quoting and whitespace, expand character references and
 * reformat the prolog, so a parse/serialise round trip changes untouched parts of a POM (see SOURCES.md, S13).
 * This parser only records where every node starts and ends; edits are applied to the original text.
 *
 * <p>Supported: elements, attributes (single or double quotes), text with entity references, CDATA, comments,
 * processing instructions and a DOCTYPE (kept verbatim; DTD entities are not expanded). Not supported, by design:
 * namespaces as a concept (prefixes are part of the name), DTD validation.
 *
 * <p>Edge cases: a leading byte order mark character is skipped; text outside the root element must be
 * whitespace; any malformation raises {@link XmlParseException} with line and column.
 */
public final class XmlParser {

    private final String text;
    private final Deque<XmlElement> open = new ArrayDeque<>();
    private @Nullable XmlElement root;
    private int pos;

    private XmlParser(String text) {
        this.text = text;
    }

    /** Parses a complete document. */
    public static XmlDocument parse(String text) throws XmlParseException {
        return new XmlParser(text).document();
    }

    private XmlDocument document() throws XmlParseException {
        if (!text.isEmpty() && text.charAt(0) == XmlEscaping.BYTE_ORDER_MARK) {
            pos = 1;
        }
        while (pos < text.length()) {
            if (text.charAt(pos) == '<') {
                markup();
            } else {
                characterData();
            }
        }
        if (!open.isEmpty()) {
            throw error("element <" + open.peek().name() + "> is not closed");
        }
        XmlElement documentElement = root;
        if (documentElement == null) {
            throw error("no root element");
        }
        return new XmlDocument(text, documentElement);
    }

    private void markup() throws XmlParseException {
        if (text.startsWith("<!--", pos)) {
            comment();
        } else if (text.startsWith("<![CDATA[", pos)) {
            cdata();
        } else if (text.startsWith("<?", pos)) {
            processingInstruction();
        } else if (text.startsWith("<!", pos)) {
            declaration();
        } else if (text.startsWith("</", pos)) {
            endTag();
        } else {
            startTag();
        }
    }

    private void comment() throws XmlParseException {
        int end = requireIndexOf("-->", pos + 4, "unterminated comment") + 3;
        attach(new XmlComment(pos, end));
        pos = end;
    }

    private void cdata() throws XmlParseException {
        if (open.isEmpty()) {
            throw error("CDATA outside of the root element");
        }
        int close = requireIndexOf("]]>", pos + 9, "unterminated CDATA section");
        attach(new XmlText(pos, close + 3, text.substring(pos + 9, close), true));
        pos = close + 3;
    }

    private void processingInstruction() throws XmlParseException {
        int end = requireIndexOf("?>", pos + 2, "unterminated processing instruction") + 2;
        attach(new XmlOther(pos, end));
        pos = end;
    }

    /** {@code <!DOCTYPE ...>}, possibly with an internal subset in brackets. */
    private void declaration() throws XmlParseException {
        int depth = 0;
        int i = pos + 2;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == '[') {
                depth++;
            } else if (c == ']') {
                depth--;
            } else if (c == '>' && depth <= 0) {
                break;
            }
            i++;
        }
        if (i >= text.length()) {
            throw error("unterminated declaration");
        }
        attach(new XmlOther(pos, i + 1));
        pos = i + 1;
    }

    private void characterData() throws XmlParseException {
        int next = text.indexOf('<', pos);
        int end = next < 0 ? text.length() : next;
        XmlText node = new XmlText(pos, end, text.substring(pos, end), false);
        if (open.isEmpty()) {
            if (!node.isBlank()) {
                throw error("text outside of the root element");
            }
        } else {
            attach(node);
        }
        pos = end;
    }

    private void endTag() throws XmlParseException {
        int nameStart = pos + 2;
        int nameEnd = scanName(nameStart);
        String name = text.substring(nameStart, nameEnd);
        int close = skipWhitespace(nameEnd);
        if (close >= text.length() || text.charAt(close) != '>') {
            throw error("malformed end tag </" + name + ">");
        }
        XmlElement element = open.poll();
        if (element == null) {
            throw error("unexpected end tag </" + name + ">");
        }
        if (!element.name().equals(name)) {
            throw error("end tag </" + name + "> does not match <" + element.name() + ">");
        }
        element.close(pos, nameStart, nameEnd, close + 1);
        pos = close + 1;
    }

    private void startTag() throws XmlParseException {
        int nameEnd = scanName(pos + 1);
        if (nameEnd == pos + 1) {
            throw error("malformed start tag");
        }
        String name = text.substring(pos + 1, nameEnd);
        List<XmlAttribute> attributes = new ArrayList<>();
        int i = nameEnd;
        while (true) {
            int next = skipWhitespace(i);
            if (next >= text.length()) {
                throw error("unterminated start tag <" + name + ">");
            }
            if (text.startsWith("/>", next)) {
                addElement(new XmlElement(name, pos, nameEnd, attributes, next + 2, true));
                pos = next + 2;
                return;
            }
            if (text.charAt(next) == '>') {
                addElement(new XmlElement(name, pos, nameEnd, attributes, next + 1, false));
                pos = next + 1;
                return;
            }
            if (next == i) {
                throw error("missing whitespace before attribute in <" + name + ">");
            }
            XmlAttribute attribute = attribute(name, next);
            attributes.add(attribute);
            i = attribute.end();
        }
    }

    private XmlAttribute attribute(String elementName, int start) throws XmlParseException {
        int nameEnd = scanName(start);
        if (nameEnd == start) {
            throw error("malformed attribute in <" + elementName + ">");
        }
        String name = text.substring(start, nameEnd);
        int equals = skipWhitespace(nameEnd);
        if (equals >= text.length() || text.charAt(equals) != '=') {
            throw error("attribute " + name + " without value in <" + elementName + ">");
        }
        int quote = skipWhitespace(equals + 1);
        if (quote >= text.length() || (text.charAt(quote) != '"' && text.charAt(quote) != '\'')) {
            throw error("unquoted attribute " + name + " in <" + elementName + ">");
        }
        int closing = text.indexOf(text.charAt(quote), quote + 1);
        if (closing < 0) {
            throw error("unterminated attribute value in <" + elementName + ">");
        }
        String value = XmlEscaping.decode(text.substring(quote + 1, closing));
        return new XmlAttribute(name, value, start, closing + 1, quote + 1, closing);
    }

    private void addElement(XmlElement element) throws XmlParseException {
        if (open.isEmpty()) {
            if (root != null) {
                throw error("more than one root element");
            }
            root = element;
        } else {
            attach(element);
        }
        if (!element.isSelfClosing()) {
            open.push(element);
        }
    }

    private void attach(XmlNode node) {
        XmlElement parent = open.peek();
        if (parent == null) {
            return;
        }
        parent.addChild(node);
        // Java 17 compatible (no pattern matching for switch).
        if (node instanceof XmlElement e) {
            e.attachTo(parent);
        } else if (node instanceof XmlText t) {
            t.attachTo(parent);
        } else if (node instanceof XmlComment c) {
            c.attachTo(parent);
        } else if (node instanceof XmlOther o) {
            o.attachTo(parent);
        }
    }

    private int scanName(int from) {
        int i = from;
        while (i < text.length() && isNameChar(text.charAt(i))) {
            i++;
        }
        return i;
    }

    private static boolean isNameChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == ':' || c == '-' || c == '.' || c > 0x7f;
    }

    private int skipWhitespace(int from) {
        int i = from;
        while (i < text.length() && Character.isWhitespace(text.charAt(i))) {
            i++;
        }
        return i;
    }

    private int requireIndexOf(String token, int from, String message) throws XmlParseException {
        int index = text.indexOf(token, from);
        if (index < 0) {
            throw error(message);
        }
        return index;
    }

    private XmlParseException error(String message) {
        int line = 1;
        int column = 1;
        for (int i = 0; i < Math.min(pos, text.length()); i++) {
            if (text.charAt(i) == '\n') {
                line++;
                column = 1;
            } else {
                column++;
            }
        }
        return new XmlParseException(message + " (line " + line + ", column " + column + ")");
    }
}
