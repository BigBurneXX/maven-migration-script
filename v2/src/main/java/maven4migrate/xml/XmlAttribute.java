package maven4migrate.xml;

/**
 * An attribute of a start tag.
 *
 * @param name the attribute name, including a namespace prefix such as {@code xsi:}
 * @param value the value with entity references expanded
 * @param start offset of the first character of the name
 * @param end offset just after the closing quote
 * @param valueStart offset of the first character inside the quotes
 * @param valueEnd offset of the closing quote
 */
public record XmlAttribute(String name, String value, int start, int end, int valueStart, int valueEnd) {}
