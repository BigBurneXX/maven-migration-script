package maven4migrate.xml;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class XmlEditorTest {

    private static XmlEditor editor(String text) throws XmlParseException {
        return new XmlEditor(XmlParser.parse(text));
    }

    @Test
    void removesWholeLinesAndCollapsesDoubleBlankLines() throws XmlParseException {
        String text = "<a>\n  <b/>\n\n  <c/>\n\n  <d/>\n</a>\n";
        XmlEditor editor = editor(text);
        editor.remove(XmlParser.parse(text).root().child("c").orElseThrow());
        assertEquals("<a>\n  <b/>\n\n  <d/>\n</a>\n", editor.apply());
    }

    @Test
    void appendsWithTheDocumentIndentationAndLineSeparator() throws XmlParseException {
        String text = "<a>\r\n\t<b/>\r\n</a>\r\n";
        XmlDocument document = XmlParser.parse(text);
        XmlEditor editor = new XmlEditor(document);
        editor.append(document.root(), "<c>\n\t<d/>\n</c>");
        assertEquals("<a>\r\n\t<b/>\r\n\t<c>\r\n\t\t<d/>\r\n\t</c>\r\n</a>\r\n", editor.apply());
    }

    @Test
    void expandsSelfClosingParentWhenAppending() throws XmlParseException {
        String text = "<a>\n  <b />\n</a>";
        XmlDocument document = XmlParser.parse(text);
        XmlEditor editor = new XmlEditor(document);
        editor.append(document.root().child("b").orElseThrow(), "<c/>");
        assertEquals("<a>\n  <b>\n    <c/>\n  </b>\n</a>", editor.apply());
    }

    @Test
    void setsTrimmedTextAndAttributesWithoutTouchingTheRest() throws XmlParseException {
        String text = "<a x='1'>\n  <v>\n    1.0\n  </v>\n</a>";
        XmlDocument document = XmlParser.parse(text);
        XmlEditor editor = new XmlEditor(document);
        editor.setTrimmedText(document.root().child("v").orElseThrow(), "2.0 & up");
        editor.setAttribute(document.root(), "y", "2");
        editor.rename(document.root().child("v").orElseThrow(), "w");
        assertEquals("<a x='1' y=\"2\">\n  <w>\n    2.0 &amp; up\n  </w>\n</a>", editor.apply());
    }

    @Test
    void rejectsOverlappingEdits() throws XmlParseException {
        XmlEditor editor = editor("<a><b>x</b></a>");
        editor.replace(3, 11, "");
        editor.replace(5, 6, "y");
        assertThrows(IllegalStateException.class, editor::apply);
    }
}
