package maven4migrate.xml;

import java.util.Optional;
import maven4migrate.util.Nullable;

/** A processing instruction ({@code <?...?>}) or a declaration such as {@code <!DOCTYPE ...>}; kept verbatim. */
public final class XmlOther implements XmlNode {

    private final int start;
    private final int end;
    private @Nullable XmlElement parent;

    XmlOther(int start, int end) {
        this.start = start;
        this.end = end;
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
}
