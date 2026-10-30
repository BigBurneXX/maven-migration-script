package maven4migrate.xml;

import java.util.Optional;
import maven4migrate.util.Nullable;

/** A {@code <!-- ... -->} comment. Comments are never modified, only kept or (rarely) removed with a container. */
public final class XmlComment implements XmlNode {

    private final int start;
    private final int end;
    private @Nullable XmlElement parent;

    XmlComment(int start, int end) {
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
