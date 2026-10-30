package maven4migrate.xml;

/**
 * A parsed XML document: the original text plus the element tree with source offsets.
 *
 * @param text the complete document text (including a leading byte order mark character, if present)
 * @param root the document element
 */
public record XmlDocument(String text, XmlElement root) {

    /** The source text covered by the given node. */
    public String source(XmlNode node) {
        return text.substring(node.start(), node.end());
    }
}
