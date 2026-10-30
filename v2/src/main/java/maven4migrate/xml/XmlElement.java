package maven4migrate.xml;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import maven4migrate.util.Nullable;

/**
 * An element of a parsed document, with the offsets of its start tag, name and end tag.
 *
 * <p>Instances are created by {@link XmlParser} and are effectively immutable once parsing has finished: rules
 * never change a tree, they describe text edits with {@link XmlEditor} and the document is parsed again.
 */
public final class XmlElement implements XmlNode {

    private final String name;
    private final int start;
    private final int nameEnd;
    private final List<XmlAttribute> attributes;
    private final int startTagEnd;
    private final boolean selfClosing;
    private final List<XmlNode> children = new ArrayList<>();
    private int end;
    private int endTagStart = -1;
    private int endNameStart = -1;
    private int endNameEnd = -1;
    private @Nullable XmlElement parent;

    XmlElement(
            String name, int start, int nameEnd, List<XmlAttribute> attributes, int startTagEnd, boolean selfClosing) {
        this.name = name;
        this.start = start;
        this.nameEnd = nameEnd;
        this.attributes = List.copyOf(attributes);
        this.startTagEnd = startTagEnd;
        this.selfClosing = selfClosing;
        this.end = startTagEnd;
    }

    void close(int endTagStartOffset, int endNameStartOffset, int endNameEndOffset, int endOffset) {
        this.endTagStart = endTagStartOffset;
        this.endNameStart = endNameStartOffset;
        this.endNameEnd = endNameEndOffset;
        this.end = endOffset;
    }

    void addChild(XmlNode node) {
        children.add(node);
    }

    void attachTo(XmlElement element) {
        this.parent = element;
    }

    /** The element name exactly as written (POM elements have no namespace prefix). */
    public String name() {
        return name;
    }

    @Override
    public int start() {
        return start;
    }

    @Override
    public int end() {
        return end;
    }

    @Override
    public Optional<XmlElement> parent() {
        return Optional.ofNullable(parent);
    }

    /** Offset of the first character of the name in the start tag. */
    public int nameStart() {
        return start + 1;
    }

    /** Offset just after the name in the start tag. */
    public int nameEnd() {
        return nameEnd;
    }

    /** Offset just after the {@code >} (or {@code />}) that ends the start tag. */
    public int startTagEnd() {
        return startTagEnd;
    }

    /** Offset of the {@code <} of the end tag; only meaningful if not {@link #isSelfClosing()}. */
    public int endTagStart() {
        return endTagStart;
    }

    /** Offset of the name in the end tag; only meaningful if not {@link #isSelfClosing()}. */
    public int endNameStart() {
        return endNameStart;
    }

    /** Offset just after the name in the end tag; only meaningful if not {@link #isSelfClosing()}. */
    public int endNameEnd() {
        return endNameEnd;
    }

    /** Whether the element is written as {@code <name/>}. */
    public boolean isSelfClosing() {
        return selfClosing;
    }

    /** The attributes in document order. */
    public List<XmlAttribute> attributes() {
        return attributes;
    }

    /** All child nodes (elements, text, comments) in document order. */
    public List<XmlNode> children() {
        return Collections.unmodifiableList(children);
    }

    /** The child elements in document order. */
    public List<XmlElement> elements() {
        List<XmlElement> result = new ArrayList<>();
        for (XmlNode node : children) {
            if (node instanceof XmlElement element) {
                result.add(element);
            }
        }
        return result;
    }

    /** The first child element with the given name. */
    public Optional<XmlElement> child(String childName) {
        for (XmlNode node : children) {
            if (node instanceof XmlElement element && element.name.equals(childName)) {
                return Optional.of(element);
            }
        }
        return Optional.empty();
    }

    /** All child elements with the given name, in document order. */
    public List<XmlElement> children(String childName) {
        return elements().stream().filter(e -> e.name.equals(childName)).toList();
    }

    /** The last child element with the given name (Maven's "last one wins" for duplicates). */
    public Optional<XmlElement> lastChild(String childName) {
        List<XmlElement> matches = children(childName);
        return matches.isEmpty() ? Optional.empty() : Optional.of(matches.get(matches.size() - 1));
    }

    /** Follows a chain of child names, e.g. {@code path("build", "pluginManagement", "plugins")}. */
    public Optional<XmlElement> path(String... names) {
        Optional<XmlElement> current = Optional.of(this);
        for (String childName : names) {
            current = current.flatMap(e -> e.child(childName));
        }
        return current;
    }

    /** The trimmed character data directly inside this element (text and CDATA, entities expanded). */
    public String text() {
        StringBuilder sb = new StringBuilder();
        for (XmlNode node : children) {
            if (node instanceof XmlText textNode) {
                sb.append(textNode.value());
            }
        }
        return sb.toString().trim();
    }

    /** The trimmed text of the first child element with the given name. */
    public Optional<String> childText(String childName) {
        return child(childName).map(XmlElement::text);
    }

    /** The value of the attribute with the given name. */
    public Optional<String> attribute(String attributeName) {
        return attributeNode(attributeName).map(XmlAttribute::value);
    }

    /** The attribute with the given name, including its offsets. */
    public Optional<XmlAttribute> attributeNode(String attributeName) {
        return attributes.stream().filter(a -> a.name().equals(attributeName)).findFirst();
    }

    /** Whether any direct child is a comment. */
    public boolean hasComments() {
        return children.stream().anyMatch(XmlComment.class::isInstance);
    }

    /** Whether the content consists of nothing but whitespace text. */
    public boolean hasOnlyWhitespace() {
        return children.stream().allMatch(n -> n instanceof XmlText t && t.isBlank());
    }

    /** This element and all descendant elements, depth first in document order. */
    public Stream<XmlElement> descendantsAndSelf() {
        return Stream.concat(Stream.of(this), elements().stream().flatMap(XmlElement::descendantsAndSelf));
    }

    /** Whether {@code other} is this element or one of its descendants. */
    public boolean contains(XmlElement other) {
        for (Optional<XmlElement> e = Optional.of(other);
                e.isPresent();
                e = e.get().parent()) {
            if (e.get() == this) {
                return true;
            }
        }
        return false;
    }

    /** A readable location such as {@code /project/build/plugins}, used in log messages. */
    public String pathString() {
        Deque<String> names = new ArrayDeque<>();
        for (Optional<XmlElement> e = Optional.of(this);
                e.isPresent();
                e = e.get().parent()) {
            names.addFirst(e.get().name);
        }
        return "/" + String.join("/", names);
    }
}
