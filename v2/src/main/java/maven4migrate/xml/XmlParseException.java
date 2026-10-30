package maven4migrate.xml;

/** Thrown when a document is not well-formed; the message contains line and column of the problem. */
public final class XmlParseException extends Exception {

    private static final long serialVersionUID = 1L;

    /** Creates an exception with a message that already includes the position. */
    public XmlParseException(String message) {
        super(message);
    }
}
