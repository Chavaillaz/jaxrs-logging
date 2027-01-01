package com.chavaillaz.jakarta.rs.capture;

import static com.chavaillaz.jakarta.rs.capture.CaptureBuffer.MAX_CAPACITY;
import static jakarta.ws.rs.core.MediaType.CHARSET_PARAMETER;
import static java.lang.Math.ceil;
import static java.lang.Math.max;
import static java.lang.Math.min;
import static java.nio.charset.CodingErrorAction.REPLACE;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_16;
import static java.nio.charset.StandardCharsets.UTF_16LE;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.apache.commons.lang3.StringUtils.contains;

import jakarta.ws.rs.core.MediaType;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.jspecify.annotations.Nullable;

import com.chavaillaz.jakarta.rs.filter.LoggedBodyFilter;

/**
 * Default {@link LoggedBodyCapture}, capturing at most a given number of bytes in memory.
 * <p>
 * A text body - of a {@code text/*} type, of an {@code application} one carrying text (JSON, XML, JavaScript,
 * form data, NDJSON, JSON text sequences, YAML, GraphQL), of any type with a {@code +json}, {@code +xml} or
 * {@code +yaml} suffix, or of an unknown one - is decoded with the charset of its media type, UTF-8 when it
 * declares none, and any other body is rendered as lowercase hexadecimal, as a binary payload decoded as text
 * reads as replacement characters.
 * <p>
 * No {@link LoggedBodyFilter} finds what it masks in hexadecimal, which anybody decodes back to the body: one that
 * is not text is therefore dropped when there are filters, its media type and its size being logged instead. So is
 * a text holding null characters, which is one in UTF-16 or UTF-32 whose media type does not say so: JSON parsers
 * recognize it, whereas filters find nothing in it.
 * <p>
 * A body the limit cut short ends with {@link #TRUNCATION_MARKER}, unless a {@link LoggedBodyFilter} failed on it,
 * the body then being {@link #FILTERING_FAILURE_MARKER} alone (see {@link LoggedBodyCapture#getContent}).
 * <p>
 * A capture of the application implements {@link LoggedBodyCapture}, delegating to one of these where it keeps a
 * body in memory.
 */
public final class BoundedBodyCapture implements LoggedBodyCapture {

    /**
     * Appended to a body the limit cut short, so it is not mistaken for a complete, malformed, one.
     */
    public static final String TRUNCATION_MARKER = "...[truncated]";

    /**
     * Written in place of a body a {@link LoggedBodyFilter} failed on, whatever captured it: a filter that threw has
     * not finished redacting, so the body must not be logged.
     */
    public static final String FILTERING_FAILURE_MARKER = "[body dropped: a filter failed]";

    /**
     * The {@code application} subtypes carrying text, in lower case, those with a structured syntax suffix apart
     * (see {@link #hasTextualSuffix(String)}): {@code text/*} is textual by definition, and the other types are
     * not. A token ({@code jwt}) is not one of them on purpose: no filter finds the claims encoded in it.
     */
    private static final Set<String> TEXTUAL_APPLICATION_SUBTYPES = Set.of(
            "json",
            "x-json",
            "xml",
            "javascript",
            "x-www-form-urlencoded",
            "x-ndjson",
            "json-seq",
            "yaml",
            "x-yaml",
            "graphql");

    /**
     * The structured syntax suffixes (RFC 6838) of the subtypes that carry text, in lower case, see
     * {@link #hasTextualSuffix(String)}.
     */
    private static final Set<String> TEXTUAL_SUFFIXES = Set.of(
            "+json",
            "+xml",
            "+yaml");

    /**
     * Where the captured bytes are kept, and the sink the entity stream is teed to.
     */
    private final CaptureBuffer buffer;

    /**
     * Creates a new bounded, in-memory body capture.
     *
     * @param limit The maximum number of bytes to capture, or {@link LoggedBodyCapture#NO_LIMIT} for no limit
     * @throws IllegalArgumentException if the limit is lower than {@link LoggedBodyCapture#NO_LIMIT}
     */
    public BoundedBodyCapture(int limit) {
        this.buffer = new CaptureBuffer(limit);
    }

    @Override
    public OutputStream getSink() {
        return buffer;
    }

    /**
     * {@inheritDoc}
     * <p>
     * The body is decoded once, from the array it was captured in, and copied by the filters changing it alone
     * (see {@link LoggedBodyFilter#apply(CharSequence)}).
     */
    @Override
    public String getContent(List<LoggedBodyFilter> filters, @Nullable MediaType mediaType) {
        byte[] bytes;
        int size;
        boolean truncated;
        // Between two writes, as another thread may still read the entity: later ones leave these bytes as they are
        synchronized (buffer) {
            bytes = buffer.array();
            size = buffer.size();
            truncated = buffer.isTruncated();
        }
        if (isBinary(mediaType) && !filters.isEmpty() && size > 0) {
            return describeUnreadable(mediaType, "", size, truncated);
        }

        CharSequence body = isBinary(mediaType)
                ? HexFormat.of().formatHex(bytes, 0, size)
                : decode(bytes, size, charsetOf(mediaType, bytes, size), truncated);
        if (!filters.isEmpty() && contains(body, '\0')) {
            return describeUnreadable(mediaType, " with null characters", size, truncated);
        }
        for (LoggedBodyFilter filter : filters) {
            body = filter.apply(body);
        }

        // Appended after filtering, so no filter sees it as part of the payload, and never to a body dropped
        String rendered = body.toString();
        return truncated && !rendered.isEmpty() && !FILTERING_FAILURE_MARKER.equals(rendered)
                ? rendered + TRUNCATION_MARKER
                : rendered;
    }

    /**
     * Describes the captured body in place of it, as its filters cannot read it.
     *
     * @param mediaType The media type of the captured body, or {@code null} if unknown
     * @param reason    What the filters cannot read in a body of that type, empty when it is the type itself
     * @param size      The number of bytes captured
     * @param truncated Whether the limit dropped bytes
     * @return The text to log, telling nothing of the body but its media type and its size
     */
    private static String describeUnreadable(@Nullable MediaType mediaType, String reason, int size, boolean truncated) {
        String type = mediaType == null ? "an unknown type" : mediaType.getType() + "/" + mediaType.getSubtype();
        return "[body dropped: its filters cannot read " + type + reason
                + ", " + (truncated ? "more than " : "") + size + " bytes]";
    }

    /**
     * Gets the charset a text body of the given media type is encoded with: the one its {@code charset}
     * parameter declares, or UTF-8, the default of JAX-RS, when it declares none or one this JVM lacks.
     *
     * @param mediaType The media type of the captured body, or {@code null} if unknown
     * @param bytes     The bytes captured
     * @param size      The number of bytes captured, at the start of the array
     * @return The charset to decode the body with
     */
    private static Charset charsetOf(@Nullable MediaType mediaType, byte[] bytes, int size) {
        String name = mediaType == null ? null : mediaType.getParameters().get(CHARSET_PARAMETER);
        Charset charset = name == null ? UTF_8 : Charset.forName(name, UTF_8);
        // Without a byte order mark, Java takes the high byte to come first, whereas .NET writes the low one first
        return UTF_16.equals(charset) && size > 1 && bytes[0] != 0 && bytes[1] == 0 ? UTF_16LE : charset;
    }

    /**
     * Decodes the given bytes as text, leaving out a character the limit cut in half rather than decoding it to
     * a replacement character: a single-byte charset cuts none, UTF-8 tells from its last bytes where its last
     * character starts (see {@link #completeUtf8Length(byte[], int)}), and any other charset is decoded as if more
     * input were to follow, which stops a decoder in front of an incomplete sequence.
     *
     * @param bytes     The bytes captured, possibly cut in the middle of a character
     * @param size      The number of bytes captured, at the start of the array
     * @param charset   The charset the bytes are encoded with
     * @param truncated Whether the limit dropped bytes, and may therefore have cut a character in half
     * @return The text the bytes decode to, without any character the limit cut in half
     */
    private static CharSequence decode(byte[] bytes, int size, Charset charset, boolean truncated) {
        if (!truncated || ISO_8859_1.equals(charset) || US_ASCII.equals(charset)) {
            return new String(bytes, 0, size, charset);
        } else if (UTF_8.equals(charset)) {
            return new String(bytes, 0, completeUtf8Length(bytes, size), UTF_8);
        }

        CharsetDecoder decoder = charset.newDecoder()
                .onMalformedInput(REPLACE)
                .onUnmappableCharacter(REPLACE);
        // Sized for the most characters the bytes can decode to, so decoding never has to stop and grow it
        CharBuffer decoded = CharBuffer.allocate((int) min(MAX_CAPACITY,
                (long) ceil(size * (double) decoder.maxCharsPerByte())));
        decoder.decode(ByteBuffer.wrap(bytes, 0, size), decoded, false);
        return decoded.flip();
    }

    /**
     * Gets how many of the given UTF-8 bytes form complete characters, from the last byte starting a character,
     * which tells how many bytes it takes. Bytes that are not valid UTF-8 are left for the decoding to replace.
     *
     * @param bytes The bytes captured, encoded in UTF-8
     * @param size  The number of bytes captured, at the start of the array
     * @return The number of leading bytes forming complete characters
     */
    private static int completeUtf8Length(byte[] bytes, int size) {
        for (int i = size - 1; i >= max(0, size - 4); i--) {
            int lead = bytes[i] & 0xFF;
            if ((lead & 0xC0) != 0x80) {
                int length;
                if (lead >= 0xF8 || lead < 0xC0) {
                    length = 1;
                } else if (lead >= 0xF0) {
                    length = 4;
                } else if (lead >= 0xE0) {
                    length = 3;
                } else {
                    length = 2;
                }
                return i + length > size ? i : size;
            }
        }
        // Nothing but continuation bytes at the end: malformed rather than cut, left for the decoding
        return size;
    }

    /**
     * Indicates whether a body of the given media type is binary, rendered as hexadecimal: any but a
     * {@code text/*} type, the {@code application} subtypes carrying text (see {@link #TEXTUAL_APPLICATION_SUBTYPES}),
     * and those with a {@code +json}, {@code +xml} or {@code +yaml} suffix. A missing media type is textual.
     *
     * @param mediaType The media type of the captured body, or {@code null} if unknown
     * @return {@code true} if the body should be treated as binary, {@code false} otherwise
     */
    static boolean isBinary(@Nullable MediaType mediaType) {
        if (mediaType == null || "text".equalsIgnoreCase(mediaType.getType())) {
            return false;
        }
        String subtype = mediaType.getSubtype().toLowerCase(Locale.ROOT);
        return !hasTextualSuffix(subtype)
                && !("application".equalsIgnoreCase(mediaType.getType()) && TEXTUAL_APPLICATION_SUBTYPES.contains(subtype));
    }

    /**
     * Indicates whether the given subtype has a suffix telling that it carries text.
     *
     * @param subtype The subtype to check, already lower cased
     * @return {@code true} if a body of that subtype is text whatever its type, {@code false} otherwise
     */
    private static boolean hasTextualSuffix(String subtype) {
        // A structured syntax suffix (RFC 6838) is what makes a type readable without knowing it:
        // application/hal+json, application/vnd.acme.order+xml and image/svg+xml are text, whatever
        // precedes the suffix
        int suffix = subtype.lastIndexOf('+');
        return suffix >= 0 && TEXTUAL_SUFFIXES.contains(subtype.substring(suffix));
    }

}
