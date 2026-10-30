package maven4migrate.xml;

import java.util.Optional;

/**
 * A node of a parsed XML document. Every node knows its exact character range in the source text, which is what
 * makes lossless editing possible: edits replace character ranges and leave everything else untouched.
 */
public sealed interface XmlNode permits XmlElement, XmlText, XmlComment, XmlOther {

    /** Offset of the first character of this node in the document text. */
    int start();

    /** Offset just after the last character of this node in the document text. */
    int end();

    /** The enclosing element, or empty for nodes outside the root element. */
    Optional<XmlElement> parent();
}
