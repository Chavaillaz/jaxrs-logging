package com.chavaillaz.jakarta.rs.capture;

import static com.chavaillaz.jakarta.rs.capture.BoundedBodyCapture.FILTERING_FAILURE_MARKER;
import static com.chavaillaz.jakarta.rs.capture.BoundedBodyCapture.TRUNCATION_MARKER;
import static com.chavaillaz.jakarta.rs.capture.BoundedBodyCapture.isBinary;
import static com.chavaillaz.jakarta.rs.capture.LoggedBodyCapture.NO_LIMIT;
import static jakarta.ws.rs.core.MediaType.APPLICATION_JSON_TYPE;
import static jakarta.ws.rs.core.MediaType.APPLICATION_OCTET_STREAM_TYPE;
import static jakarta.ws.rs.core.MediaType.APPLICATION_XML_TYPE;
import static jakarta.ws.rs.core.MediaType.TEXT_PLAIN_TYPE;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_16BE;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import jakarta.ws.rs.core.MediaType;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.Charset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.management.ThreadMXBean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.chavaillaz.jakarta.rs.SensitiveBodyFilter;
import com.chavaillaz.jakarta.rs.filter.JsonMaskingBodyFilter;
import com.chavaillaz.jakarta.rs.filter.LoggedBodyFilter;

@DisplayName("Bounded body capture")
class BoundedBodyCaptureTest {

    @Test
    @DisplayName("Check content decodes captured bytes as UTF-8 regardless of the platform default charset")
    void checkContentUsesUtf8() throws IOException {
        // Given
        String text = "Café ☕ résumé";
        BoundedBodyCapture capture = new BoundedBodyCapture(-1);
        capture.getSink().write(text.getBytes(UTF_8));

        // When
        String result = capture.getContent(List.of(), null);

        // Then
        assertEquals(text, result);
    }

    @Test
    @DisplayName("Check an invalid limit is rejected with the message naming what has to be fixed")
    void checkInvalidLimitRejectedWithUsefulMessage() {
        // Sizing the buffer on the limit used to reject it first, with a message about an initial size
        // nobody can trace back to the LoggedBody#limit that actually has to be changed - and, now that
        // a capture failing to be created no longer fails the exchange, that message is all there is
        IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> new BoundedBodyCapture(-2));

        // Then
        assertTrue(thrown.getMessage().contains("Limit must be -1 (no limit) or a number of bytes, 0 included"));
    }

    @Test
    @DisplayName("Check content applies every given filter")
    void checkContentAppliesFilters() throws IOException {
        // Given
        BoundedBodyCapture capture = new BoundedBodyCapture(-1);
        capture.getSink().write("{\"secret-code\": \"1234-ABCD\"}".getBytes(UTF_8));

        // When
        String result = capture.getContent(List.of(new SensitiveBodyFilter()), null);

        // Then
        assertEquals("{\"secret-code\": \"masked\"}", result);
    }

    @Test
    @DisplayName("Check content applies the filters in the order of the list, each to what the previous one left")
    void checkContentAppliesFiltersInOrder() throws IOException {
        // Given: filters whose result depends on their order, "4body!" the other way round
        BoundedBodyCapture capture = new BoundedBodyCapture(NO_LIMIT);
        capture.getSink().write("body".getBytes(UTF_8));
        LoggedBodyFilter exclaim = body -> body.append('!');
        LoggedBodyFilter prefixLength = body -> body.insert(0, body.length());

        // When
        String result = capture.getContent(List.of(exclaim, prefixLength), TEXT_PLAIN_TYPE);

        // Then
        assertEquals("5body!", result);
    }

    @Test
    @DisplayName("Check content trims a dangling incomplete UTF-8 character left by the configured limit")
    void checkContentTrimsTruncatedCharacter() throws IOException {
        // Given: "Café" (5 bytes) captured through a sink limited to 4 bytes, cutting right
        // after the lead byte of the trailing 2-byte character (é)
        BoundedBodyCapture capture = new BoundedBodyCapture(4);
        capture.getSink().write("Café".getBytes(UTF_8));

        // When
        String result = capture.getContent(List.of(), null);

        // Then: the dangling half character is gone, and what is left is marked as incomplete rather
        // than reading, in the logs, as the whole body the application actually received
        assertEquals("Caf" + TRUNCATION_MARKER, result);
    }

    @Test
    @DisplayName("Check content of a body exactly as long as the limit is not reported as truncated")
    void checkContentAtExactlyTheLimitIsNotMarkedTruncated() throws IOException {
        // Given: 5 bytes captured through a sink limited to exactly 5 bytes, so nothing was dropped
        BoundedBodyCapture capture = new BoundedBodyCapture(5);
        capture.getSink().write("Hello".getBytes(UTF_8));

        // When
        String result = capture.getContent(List.of(), null);

        // Then
        assertEquals("Hello", result);
    }

    @Test
    @DisplayName("Check content leaves complete content untouched when the limit was not reached")
    void checkContentLeavesUntruncatedContentUntouched() throws IOException {
        // Given
        BoundedBodyCapture capture = new BoundedBodyCapture(100);
        capture.getSink().write("Café".getBytes(UTF_8));

        // When
        String result = capture.getContent(List.of(), null);

        // Then
        assertEquals("Café", result);
        assertFalse(((CaptureBuffer) capture.getSink()).isTruncated());
    }

    @Test
    @DisplayName("Check content waits for what another thread is writing of it")
    void checkContentWaitsForWrite() throws Exception {
        // Given: a request answered while another thread writes what it read of the body, as the lock it holds tells
        BoundedBodyCapture capture = new BoundedBodyCapture(-1);
        OutputStream sink = capture.getSink();
        AtomicReference<String> result = new AtomicReference<>();
        Thread answering = new Thread(() -> result.set(capture.getContent(List.of(), null)));

        // When
        synchronized (sink) {
            answering.start();
            while (answering.isAlive() && answering.getState() != Thread.State.BLOCKED) {
                Thread.onSpinWait();
            }
            sink.write("Café".getBytes(UTF_8));
        }
        answering.join();

        // Then
        assertEquals("Café", result.get());
    }

    @Test
    @DisplayName("Check content without a media type still decodes as UTF-8 text")
    void checkContentWithoutMediaTypeDefaultsToText() throws IOException {
        // Given
        BoundedBodyCapture capture = new BoundedBodyCapture(-1);
        capture.getSink().write("Café".getBytes(UTF_8));

        // When
        String result = capture.getContent(List.of(), null);

        // Then
        assertEquals("Café", result);
    }

    @Test
    @DisplayName("Check content decodes a text body with the charset its media type declares")
    void checkContentDecodesDeclaredCharset() throws IOException {
        // Given
        BoundedBodyCapture capture = new BoundedBodyCapture(-1);
        capture.getSink().write("Café".getBytes(ISO_8859_1));

        // When
        String result = capture.getContent(List.of(), TEXT_PLAIN_TYPE.withCharset("ISO-8859-1"));

        // Then: decoded as UTF-8, the é used to be logged as a replacement character
        assertEquals("Café", result);
    }

    @Test
    @DisplayName("Check content decodes as UTF-8 a body whose declared charset is not supported")
    void checkContentFallsBackToUtf8ForUnsupportedCharset() throws IOException {
        // Given
        BoundedBodyCapture capture = new BoundedBodyCapture(-1);
        capture.getSink().write("Café".getBytes(UTF_8));

        // When
        String result = capture.getContent(List.of(), TEXT_PLAIN_TYPE.withCharset("no-such-charset"));

        // Then
        assertEquals("Café", result);
    }

    @Test
    @DisplayName("Check content trims a character the limit cut in half in a multi-byte charset other than UTF-8")
    void checkContentTrimsTruncatedCharacterOfDeclaredCharset() throws IOException {
        // Given: "Café" in UTF-16 (8 bytes) captured through a sink limited to 7 bytes, cutting the é in half
        BoundedBodyCapture capture = new BoundedBodyCapture(7);
        capture.getSink().write("Café".getBytes(UTF_16BE));

        // When
        String result = capture.getContent(List.of(), TEXT_PLAIN_TYPE.withCharset("UTF-16BE"));

        // Then
        assertEquals("Caf" + TRUNCATION_MARKER, result);
    }

    @Test
    @DisplayName("Check content keeps the last character of a truncated body in a single-byte charset")
    void checkContentKeepsLastCharacterOfSingleByteCharset() throws IOException {
        // Given: "Café!" in ISO-8859-1 (5 bytes) captured through a sink limited to 4 bytes, ending with the
        // byte of the é, which read as UTF-8 is the start of a longer sequence the limit would have cut
        BoundedBodyCapture capture = new BoundedBodyCapture(4);
        capture.getSink().write("Café!".getBytes(ISO_8859_1));

        // When
        String result = capture.getContent(List.of(), TEXT_PLAIN_TYPE.withCharset("ISO-8859-1"));

        // Then: a single-byte charset has no character to cut in half, so the é is complete and kept
        assertEquals("Café" + TRUNCATION_MARKER, result);
    }

    @ParameterizedTest(name = "limit={0}")
    @ValueSource(ints = {2, 3, 4})
    @DisplayName("Check content leaves out a four-byte UTF-8 character the limit cut, wherever it cut it")
    void checkContentTrimsTruncatedFourByteCharacter(int limit) throws IOException {
        // Given: "a😀" in UTF-8 (5 bytes: a, then the emoji on 4 bytes), cut after 1, 2 or 3 of the emoji's bytes
        BoundedBodyCapture capture = new BoundedBodyCapture(limit);
        capture.getSink().write("a😀".getBytes(UTF_8));

        // When
        String result = capture.getContent(List.of(), null);

        // Then
        assertEquals("a" + TRUNCATION_MARKER, result);
    }

    @Test
    @DisplayName("Check content keeps a byte that is not UTF-8 at the cut, replaced as it would be anywhere else")
    void checkContentKeepsMalformedByteAtTheCut() throws IOException {
        // Given: a byte that cannot start a UTF-8 character, right where the limit cut
        BoundedBodyCapture capture = new BoundedBodyCapture(2);
        capture.getSink().write(new byte[]{'a', (byte) 0xFF, 'b'});

        // When
        String result = capture.getContent(List.of(), null);

        // Then: malformed rather than cut in half, it is decoded the way the rest of the body is
        assertEquals("a�" + TRUNCATION_MARKER, result);
    }

    @ParameterizedTest(name = "limit={0}")
    @ValueSource(ints = {2, 3})
    @DisplayName("Check content leaves out a three-byte UTF-8 character the limit cut, wherever it cut it")
    void checkContentTrimsTruncatedThreeByteCharacter(int limit) throws IOException {
        // Given: "a€" in UTF-8 (4 bytes: a, then the euro sign on 3 bytes), cut after 1 or 2 of the sign's bytes
        BoundedBodyCapture capture = new BoundedBodyCapture(limit);
        capture.getSink().write("a€".getBytes(UTF_8));

        // When
        String result = capture.getContent(List.of(), null);

        // Then
        assertEquals("a" + TRUNCATION_MARKER, result);
    }

    @Test
    @DisplayName("Check content keeps continuation bytes no character starts, replaced as they would be anywhere else")
    void checkContentKeepsStrayContinuationBytesAtTheCut() throws IOException {
        // Given: more continuation bytes than a UTF-8 character has, right where the limit cut
        BoundedBodyCapture capture = new BoundedBodyCapture(5);
        capture.getSink().write(new byte[]{'a', (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, 'b'});

        // When
        String result = capture.getContent(List.of(), null);

        // Then: malformed rather than cut in half, they are decoded the way the rest of the body is
        assertEquals("a����" + TRUNCATION_MARKER, result);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({"windows-1252, Café!, 4, Café", "Shift_JIS, 日本語, 3, 日", "UTF-16LE, Café, 7, Caf"})
    @DisplayName("Check content leaves out a character the limit cut in any other charset, and only that one")
    void checkContentTrimsTruncatedCharacterOfOtherCharsets(String charset, String text, int limit, String expected) throws IOException {
        // Given
        BoundedBodyCapture capture = new BoundedBodyCapture(limit);
        capture.getSink().write(text.getBytes(Charset.forName(charset)));

        // When
        String result = capture.getContent(List.of(), TEXT_PLAIN_TYPE.withCharset(charset));

        // Then
        assertEquals(expected + TRUNCATION_MARKER, result);
    }

    @Test
    @DisplayName("Check rendering a large masked body copies it no more than it has to")
    void checkRenderingLargeBodyCopiesLittle() throws IOException {
        // A large body is copied in full each time it is copied: decoded from a copy of the captured bytes,
        // then copied into a builder for the filters, back out of it and into the string logged, a body
        // masked by one filter used to take eight times its size
        ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        assumeTrue(threads.isThreadAllocatedMemorySupported() && threads.isThreadAllocatedMemoryEnabled());

        // Given: 1 MB of JSON carrying a password every hundred bytes or so
        StringBuilder json = new StringBuilder();
        for (int i = 0; json.length() < 1 << 20; i++) {
            json.append("{\"id\":").append(i).append(",\"name\":\"user-").append(i)
                    .append("\",\"password\":\"secret-").append(i).append("\"},");
        }
        byte[] body = json.toString().getBytes(UTF_8);
        BoundedBodyCapture capture = new BoundedBodyCapture(NO_LIMIT);
        capture.getSink().write(body);
        List<LoggedBodyFilter> filters = List.of(new JsonMaskingBodyFilter("password"));
        for (int i = 0; i < 3; i++) {
            // Rendered first, so what is measured below is the rendering rather than loading its classes
            capture.getContent(filters, APPLICATION_JSON_TYPE);
        }

        // When
        long before = threads.getCurrentThreadAllocatedBytes();
        String result = capture.getContent(filters, APPLICATION_JSON_TYPE);
        long allocated = threads.getCurrentThreadAllocatedBytes() - before;

        // Then: decoded once, masked once and turned into a string once, which is about three times its size
        assertFalse(result.contains("secret-"));
        assertTrue(allocated < 4L * body.length, () -> "Allocated " + allocated + " bytes for a body of " + body.length);
    }

    @Test
    @DisplayName("Check content renders a binary media type as hexadecimal instead of decoding it")
    void checkContentRendersBinaryAsHex() throws IOException {
        // Given
        byte[] bytes = {0x00, 0x01, (byte) 0xFF, (byte) 0xCA, (byte) 0xFE};
        BoundedBodyCapture capture = new BoundedBodyCapture(-1);
        capture.getSink().write(bytes);

        // When
        String result = capture.getContent(List.of(), APPLICATION_OCTET_STREAM_TYPE);

        // Then
        assertEquals("0001ffcafe", result);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"application/octet-stream", "application/jwt", "image/png", "multipart/form-data", "*/*"})
    @DisplayName("Check a body its filters cannot read is dropped rather than rendered as hexadecimal")
    void checkContentDropsBodyFiltersCannotRead(String mediaType) throws IOException {
        // Given
        BoundedBodyCapture capture = new BoundedBodyCapture(NO_LIMIT);
        capture.getSink().write("{\"password\":\"hunter2\"}".getBytes(UTF_8));

        // When
        String result = capture.getContent(
                List.of(new JsonMaskingBodyFilter("password")), MediaType.valueOf(mediaType));

        // Then: the filter finds no password in hexadecimal, which anybody decodes back to it
        assertEquals("[body dropped: its filters cannot read " + mediaType + ", 22 bytes]", result);
    }

    @Test
    @DisplayName("Check a body its filters cannot read is said to be larger than the limit cutting it short")
    void checkContentDropsTruncatedBodyFiltersCannotRead() throws IOException {
        // Given
        BoundedBodyCapture capture = new BoundedBodyCapture(10);
        capture.getSink().write("{\"password\":\"hunter2\"}".getBytes(UTF_8));
        MediaType mediaType = new MediaType("multipart", "form-data", Map.of("boundary", "xyz"));

        // When
        String result = capture.getContent(List.of(new JsonMaskingBodyFilter("password")), mediaType);

        // Then: nothing of the body is shown, so no marker of its truncation either
        assertEquals("[body dropped: its filters cannot read multipart/form-data, more than 10 bytes]", result);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"UTF-16LE", "UTF-16BE", "UTF-16", "UTF-32LE", "UTF-32BE"})
    @DisplayName("Check a text in a charset its media type does not tell is dropped, its filters finding nothing in it")
    void checkContentDropsTextOfUnknownCharset(String charset) throws IOException {
        // Given: JSON parsers recognize these charsets without being told
        byte[] body = "{\"password\":\"hunter2\"}".getBytes(Charset.forName(charset));
        BoundedBodyCapture capture = new BoundedBodyCapture(NO_LIMIT);
        capture.getSink().write(body);
        List<LoggedBodyFilter> filters = List.of(new JsonMaskingBodyFilter("password"));

        // When
        String json = capture.getContent(filters, APPLICATION_JSON_TYPE);
        String unknown = capture.getContent(filters, null);
        String declared = capture.getContent(filters, APPLICATION_JSON_TYPE.withCharset(charset));

        // Then
        assertEquals("[body dropped: its filters cannot read application/json with null characters, "
                + body.length + " bytes]", json);
        assertEquals("[body dropped: its filters cannot read an unknown type with null characters, "
                + body.length + " bytes]", unknown);
        assertEquals("{\"password\":\"***\"}", declared);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"UTF-16LE", "UTF-16BE", "x-UTF-16LE-BOM", "UTF-16"})
    @DisplayName("Check a text declared as UTF-16 is filtered whichever byte comes first, with a byte order mark or not")
    void checkContentDecodesUtf16InBothByteOrders(String charset) throws IOException {
        // Given: the first two write no mark, the last two do
        BoundedBodyCapture capture = new BoundedBodyCapture(NO_LIMIT);
        capture.getSink().write("{\"password\":\"hunter2\"}".getBytes(Charset.forName(charset)));

        // When
        String result = capture.getContent(List.of(new JsonMaskingBodyFilter("password")), APPLICATION_JSON_TYPE.withCharset("UTF-16"));

        // Then
        assertEquals("{\"password\":\"***\"}", result);
    }

    @Test
    @DisplayName("Check a text holding null characters is rendered as it is without filters to read it")
    void checkContentKeepsNullCharactersWithoutFilters() throws IOException {
        // Given
        BoundedBodyCapture capture = new BoundedBodyCapture(NO_LIMIT);
        capture.getSink().write("a\0b".getBytes(UTF_8));

        // When, then
        assertEquals("a\0b", capture.getContent(List.of(), APPLICATION_JSON_TYPE));
    }

    @Test
    @DisplayName("Check an empty body is rendered as such whatever its media type and filters")
    void checkContentKeepsEmptyBody() {
        // Given
        BoundedBodyCapture capture = new BoundedBodyCapture(NO_LIMIT);

        // When
        String result = capture.getContent(
                List.of(new JsonMaskingBodyFilter("password")), APPLICATION_OCTET_STREAM_TYPE);

        // Then
        assertEquals("", result);
    }

    @Test
    @DisplayName("Check text-based media types (text/*, JSON, XML) are not treated as binary")
    void checkTextMediaTypesAreNotBinary() {
        assertFalse(isBinary(TEXT_PLAIN_TYPE));
        assertFalse(isBinary(APPLICATION_JSON_TYPE));
        assertFalse(isBinary(APPLICATION_XML_TYPE));
        assertFalse(isBinary(new MediaType("application", "hal+json")));
        assertFalse(isBinary(new MediaType("application", "x-www-form-urlencoded")));
        assertFalse(isBinary(null));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"application/x-ndjson", "application/json-seq", "application/yaml",
            "application/x-yaml", "application/openapi+yaml", "application/graphql", "application/x-json",
            "image/svg+xml", "model/gltf+json", "Image/SVG+XML"})
    @DisplayName("Check the text formats of streaming and configuration APIs are not treated as binary")
    void checkStructuredTextMediaTypesAreNotBinary(String mediaType) {
        // Logged as hexadecimal, a bulk request of newline-delimited JSON is as good as unlogged
        assertFalse(isBinary(MediaType.valueOf(mediaType)));
    }

    @Test
    @DisplayName("Check non-text media types (octet-stream, images, multipart) are treated as binary")
    void checkNonTextMediaTypesAreBinary() {
        assertTrue(isBinary(APPLICATION_OCTET_STREAM_TYPE));
        assertTrue(isBinary(new MediaType("application", "pdf")));
        assertTrue(isBinary(new MediaType("image", "png")));
        assertTrue(isBinary(new MediaType("multipart", "form-data")));
        // Text, but encoded: no filter would find the claims it carries
        assertTrue(isBinary(new MediaType("application", "jwt")));
    }

    @Test
    @DisplayName("Check a filter failing fails the rendering, left to the guard the features give every capture")
    void checkFailingFilterPropagates() throws IOException {
        // Given
        BoundedBodyCapture capture = new BoundedBodyCapture(NO_LIMIT);
        capture.getSink().write("content".getBytes(UTF_8));

        // When / Then: dropped and reported on the logger of the feature by that guard, whatever the capture
        assertThrows(IllegalStateException.class, () -> capture.getContent(List.of(body -> {
            throw new IllegalStateException("Filter bug");
        }), TEXT_PLAIN_TYPE));
    }

    @Test
    @DisplayName("Check a body a filter dropped is not marked as truncated")
    void checkDroppedBodyNotMarkedTruncated() throws IOException {
        // Given: a body the limit cut short
        BoundedBodyCapture capture = new BoundedBodyCapture(4);
        capture.getSink().write("{\"password\":\"hunter2\"}".getBytes(UTF_8));

        // When: dropped, by a filter class that could not be instantiated for instance
        String result = capture.getContent(List.of(body -> {
            body.setLength(0);
            body.append(FILTERING_FAILURE_MARKER);
        }), TEXT_PLAIN_TYPE);

        // Then: nothing of the body is shown, so nothing shown was cut
        assertEquals(FILTERING_FAILURE_MARKER, result);
    }

}
