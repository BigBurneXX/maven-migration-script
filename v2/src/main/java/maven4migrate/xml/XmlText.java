package maven4migrate.xml;

import java.util.Optional;
import maven4migrate.util.Nullable;

/** Character data: either plain text (with entity references) or a CDATA section. */
public final class XmlText implements XmlNode {

    private final int start;
    private final int end;
    private final String raw;
    private final boolean cdata;
    private @Nullable XmlElement parent;

    XmlText(int start, int end, String raw, boolean cdata) {
        this.start = start;
        this.end = end;
        this.raw = raw;
        this.cdata = cdata;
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

    void attachTo(XmlElement element) {
        this.parent = element;
    }

    /** The text exactly as written: entity references unexpanded, CDATA content without its delimiters. */
    public String raw() {
        return raw;
    }

    /** Whether this node is a {@code <![CDATA[...]]>} section. */
    public boolean isCdata() {
        return cdata;
    }

    /** The character data with entity references expanded. */
    public String value() {
        return cdata ? raw : XmlEscaping.decode(raw);
    }

    /** Whether this is plain text consisting only of whitespace (indentation and line breaks). */
    public boolean isBlank() {
        return !cdata && raw.isBlank();
    }

    /**
     * Wraps new raw content the same way as this node: CDATA content gets its delimiters back, plain text is
     * returned unchanged (the caller is responsible for escaping).
     */
    public String withRawContent(String newRaw) {
        return cdata ? "<![CDATA[" + newRaw + "]]>" : newRaw;
    }
}
