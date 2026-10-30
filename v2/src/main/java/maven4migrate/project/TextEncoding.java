package maven4migrate.project;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * How a POM file is encoded on disk, so that it can be written back byte-compatible.
 *
 * @param charset the encoding from the XML declaration (UTF-8 if none)
 * @param byteOrderMark whether the file starts with a UTF-8 byte order mark
 */
public record TextEncoding(Charset charset, boolean byteOrderMark) {

    private static final Pattern DECLARED_ENCODING =
            Pattern.compile("^(?:\\xEF\\xBB\\xBF)?<\\?xml[^>]*encoding=[\"']([A-Za-z0-9._-]+)[\"']");

    /**
     * Detects the encoding of an XML file from its byte order mark and XML declaration.
     *
     * @throws IllegalArgumentException if the declared encoding is not supported by this JVM
     */
    public static TextEncoding detect(byte[] bytes) {
        boolean bom = startsWithUtf8ByteOrderMark(bytes);
        String head = new String(bytes, 0, Math.min(bytes.length, 200), StandardCharsets.ISO_8859_1);
        Matcher matcher = DECLARED_ENCODING.matcher(head);
        if (!matcher.find()) {
            return new TextEncoding(StandardCharsets.UTF_8, bom);
        }
        try {
            return new TextEncoding(Charset.forName(matcher.group(1)), bom);
        } catch (IllegalArgumentException e) { // includes IllegalCharsetNameException, UnsupportedCharsetException
            throw new IllegalArgumentException("unsupported encoding " + matcher.group(1), e);
        }
    }

    private static boolean startsWithUtf8ByteOrderMark(byte[] bytes) {
        byte[] mark = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
        return bytes.length >= mark.length && java.util.Arrays.equals(bytes, 0, mark.length, mark, 0, mark.length);
    }

    /** Decodes strictly (malformed input is an error, never silently replaced). */
    public String decode(byte[] bytes) throws CharacterCodingException {
        int skip = byteOrderMark ? 3 : 0;
        return charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes, skip, bytes.length - skip))
                .toString();
    }

    /** Encodes the text, restoring the byte order mark if the original had one. */
    public byte[] encode(String text) {
        byte[] body = text.getBytes(charset);
        if (!byteOrderMark) {
            return body;
        }
        byte[] withBom = new byte[body.length + 3];
        withBom[0] = (byte) 0xEF;
        withBom[1] = (byte) 0xBB;
        withBom[2] = (byte) 0xBF;
        System.arraycopy(body, 0, withBom, 3, body.length);
        return withBom;
    }

    /** Whether every character of the text can be written in this encoding. */
    public boolean canEncode(String text) {
        return charset.newEncoder().canEncode(text);
    }
}
