package maven4migrate.xml;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class XmlParserTest {

    @Test
    void recordsExactOffsetsOfElementsAndAttributes() throws XmlParseException {
        String text = "<?xml version='1.0'?>\n<!-- c -->\n<project a = 'x'><name>A &amp; B</name></project>";
        XmlDocument document = XmlParser.parse(text);
        XmlElement name = document.root().child("name").orElseThrow();
        assertEquals("<name>A &amp; B</name>", document.source(name));
        assertEquals("A & B", name.text());
        XmlAttribute attribute = document.root().attributeNode("a").orElseThrow();
        assertEquals("x", text.substring(attribute.valueStart(), attribute.valueEnd()));
    }

    @Test
    void handlesCdataCommentsAndSelfClosingElements() throws XmlParseException {
        XmlDocument document = XmlParser.parse("<a><b/><!-- x --><c><![CDATA[<raw>]]></c></a>");
        assertTrue(document.root().child("b").orElseThrow().isSelfClosing());
        assertEquals("<raw>", document.root().childText("c").orElseThrow());
        assertTrue(document.root().hasComments());
    }

    @Test
    void skipsByteOrderMark() throws XmlParseException {
        XmlDocument document = XmlParser.parse(XmlEscaping.BYTE_ORDER_MARK + "<a/>");
        assertEquals("a", document.root().name());
    }

    @Test
    void reportsPositionOfMalformedXml() {
        XmlParseException error = assertThrows(XmlParseException.class, () -> XmlParser.parse("<a>\n  <b></a>"));
        String message = String.valueOf(error.getMessage());
        assertTrue(message.contains("line 2"), message);
    }

    @Test
    void rejectsTextOutsideTheRootAndUnclosedElements() {
        assertThrows(XmlParseException.class, () -> XmlParser.parse("x<a/>"));
        assertThrows(XmlParseException.class, () -> XmlParser.parse("<a>"));
        assertThrows(XmlParseException.class, () -> XmlParser.parse("<a/><b/>"));
    }
}
