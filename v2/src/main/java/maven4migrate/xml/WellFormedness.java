package maven4migrate.xml;

import java.io.IOException;
import java.io.StringReader;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParserFactory;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

/**
 * Independent well-formedness check with the JDK's SAX parser.
 *
 * <p>Used only to verify results before they are written (a second opinion next to {@link XmlParser}); the SAX
 * parser is never used to produce output. External entities are disabled.
 */
public final class WellFormedness {

    private WellFormedness() {}

    /** Whether the JDK SAX parser accepts the document. */
    public static boolean isWellFormed(String document) {
        boolean bom = !document.isEmpty() && document.charAt(0) == XmlEscaping.BYTE_ORDER_MARK;
        String body = bom ? document.substring(1) : document;
        try {
            SAXParserFactory factory = SAXParserFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.newSAXParser().parse(new InputSource(new StringReader(body)), new DefaultHandler());
            return true;
        } catch (ParserConfigurationException | SAXException | IOException e) {
            return false;
        }
    }
}
