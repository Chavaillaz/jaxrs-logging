package com.chavaillaz.jakarta.rs.filter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@DisplayName("Built-in masking body filters")
class MaskingBodyFilterTest {

    static String filter(LoggedBodyFilter filter, String body) {
        StringBuilder builder = new StringBuilder(body);
        filter.filter(builder);
        return builder.toString();
    }

    @Nested
    @DisplayName("JSON")
    class Json {

        private final LoggedBodyFilter filter = new JsonMaskingBodyFilter("password", "token");

        @Test
        @DisplayName("Check a string value is masked and the rest of the document left untouched")
        void checkStringValueMasked() {
            assertEquals("""
                    {"user":"jane","password":"***"}""", filter(filter, """
                    {"user":"jane","password":"hunter2"}"""));
        }

        @Test
        @DisplayName("Check every occurrence is masked, at any depth")
        void checkEveryOccurrenceMasked() {
            assertEquals("""
                    {"a":{"token":"***"},"b":[{"token":"***"}]}""", filter(filter, """
                    {"a":{"token":"abc"},"b":[{"token":"def"}]}"""));
        }

        @Test
        @DisplayName("Check a non-string value is masked too, and the result is still valid JSON")
        void checkScalarValuesMasked() {
            // A value that must not be logged must not leak through by being sent as a number or a
            // boolean rather than as a string
            assertEquals("""
                    {"password":"***","token":"***"}""", filter(filter, """
                    {"password":1234,"token":true}"""));
        }

        @Test
        @DisplayName("Check an escaped quote inside the value does not end the match early")
        void checkEscapedQuoteHandled() {
            assertEquals("""
                    {"password":"***","user":"jane"}""", filter(filter, """
                    {"password":"a\\"b","user":"jane"}"""));
        }

        @Test
        @DisplayName("Check a long value is masked without overflowing the stack")
        void checkLongValueMasked() {
            // A JWT carrying a handful of claims is easily several thousand characters long, which used to
            // be enough for the regular expression to recurse its way through the whole stack
            String token = "a".repeat(100_000);
            assertEquals("""
                    {"token":"***","user":"jane"}""", filter(filter, """
                    {"token":"%s","user":"jane"}""".formatted(token)));
        }

        @Test
        @DisplayName("Check a long value full of escapes is masked without overflowing the stack")
        void checkLongEscapedValueMasked() {
            // A certificate or a private key sent as JSON escapes each of its line breaks
            String key = "MIIB\\n".repeat(100_000);
            assertEquals("""
                    {"key":"***","user":"jane"}""", filter(new JsonMaskingBodyFilter("key"), """
                    {"key":"%s","user":"jane"}""".formatted(key)));
        }

        @Test
        @DisplayName("Check a value cut short by the body limit is masked too")
        void checkTruncatedValueMasked() {
            // The body a filter receives ends wherever the limit fell, possibly in the middle of a secret,
            // which then lacks its closing quote: the part before the cut must not reach the logs either
            assertEquals("{\"user\":\"jane\",\"password\":\"***\"",
                    filter(filter, "{\"user\":\"jane\",\"password\":\"hun"));
        }

        @Test
        @DisplayName("Check a value cut short in the middle of an escape sequence is masked too")
        void checkValueTruncatedWithinEscapeMasked() {
            assertEquals("{\"password\":\"***\"", filter(filter, "{\"password\":\"hun\\"));
        }

        @Test
        @DisplayName("Check whitespace around the separator is tolerated")
        void checkWhitespaceTolerated() {
            assertEquals("""
                    { "password" : "***" }""", filter(filter, """
                    { "password" : "hunter2" }"""));
        }

        @Test
        @DisplayName("Check a value containing regex replacement syntax is not interpreted")
        void checkReplacementSyntaxNotInterpreted() {
            // $1 and \\ carry meaning in a replacement string, and a payload is free to contain them
            assertEquals("""
                    {"password":"***"}""", filter(filter, """
                    {"password":"$1\\\\x"}"""));
        }

        @Test
        @DisplayName("Check a property whose name only contains a masked one is left alone")
        void checkPartialNameNotMasked() {
            assertEquals("""
                    {"password_hint":"pet name"}""", filter(filter, """
                    {"password_hint":"pet name"}"""));
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"contraseña/\uD83D\uDD11", "contrase\\u00f1a/\uD83D\uDD11", "contrase\\u00F1a\\/\\uD83D\\udd11",
                "\\u0063ontraseña\\u002f\uD83D\uDD11"})
        @DisplayName("Check a property is masked whichever characters of its name the body escapes")
        void checkEscapedNameMasked(String name) {
            // Given: a name with a character many clients escape, one PHP escapes, and one escaped as two
            LoggedBodyFilter filter = new JsonMaskingBodyFilter("token", "contraseña/\uD83D\uDD11");

            // Then
            assertEquals("{\"" + name + "\":\"***\",\"user\":\"jane\"}",
                    filter(filter, "{\"" + name + "\":\"hunter2\",\"user\":\"jane\"}"));
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"pass\\\\u0077ord", "pass\\u0057ord", "\\u0070assword2", "\\t"})
        @DisplayName("Check a property whose escaped name is not a masked one is left alone")
        void checkOtherEscapedNameNotMasked(String name) {
            // The first one is an escaped backslash followed by text, not the escape sequence of a letter
            String body = "{\"" + name + "\":\"visible\"}";
            assertEquals(body, filter(filter, body));
        }

        @Test
        @DisplayName("Check a body without any masked property is returned untouched")
        void checkUnaffectedBodyUntouched() {
            String body = """
                    {"user":"jane"}""";
            assertEquals(body, filter(filter, body));
        }

        @Test
        @DisplayName("Check declaring no property to mask is rejected")
        void checkNoPropertyRejected() {
            assertThrows(IllegalArgumentException.class, () -> new JsonMaskingBodyFilter(List.of().toArray(String[]::new)));
        }

    }

    @Nested
    @DisplayName("Form")
    class Form {

        private final LoggedBodyFilter filter = new FormMaskingBodyFilter("password", "client_secret");

        @Test
        @DisplayName("Check a parameter value is masked and its neighbours left untouched")
        void checkValueMasked() {
            assertEquals("username=jane&password=***&scope=read",
                    filter(filter, "username=jane&password=hunter2&scope=read"));
        }

        @Test
        @DisplayName("Check the first parameter of the body is masked too")
        void checkFirstParameterMasked() {
            assertEquals("password=***&username=jane",
                    filter(filter, "password=hunter2&username=jane"));
        }

        @Test
        @DisplayName("Check a value equal to a masked parameter name is not mistaken for one")
        void checkValueEqualToNameNotMasked() {
            // An OAuth token request carries both, so this is not a hypothetical case
            assertEquals("grant_type=password&password=***",
                    filter(filter, "grant_type=password&password=hunter2"));
        }

        @Test
        @DisplayName("Check an empty value is still masked")
        void checkEmptyValueMasked() {
            assertEquals("password=***&username=jane",
                    filter(filter, "password=&username=jane"));
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"new contraseña[1]", "new+contrase%C3%B1a%5B1%5D", "new%20contrase%c3%b1a%5b1%5d",
                "%6Eew+contraseña[%31]"})
        @DisplayName("Check a parameter is masked whichever characters of its name the body encodes")
        void checkEncodedNameMasked(String name) {
            LoggedBodyFilter filter = new FormMaskingBodyFilter("password", "new contraseña[1]");
            assertEquals("username=jane&" + name + "=***&scope=read",
                    filter(filter, "username=jane&" + name + "=hunter2&scope=read"));
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"pass%2577ord", "pass%57ord", "%70assword2", "pass+word", "pass+ord"})
        @DisplayName("Check a parameter whose encoded name is not a masked one is left alone")
        void checkOtherEncodedNameNotMasked(String name) {
            assertEquals(name + "=visible", filter(filter, name + "=visible"));
        }

        @Test
        @DisplayName("Check declaring no parameter to mask is rejected")
        void checkNoParameterRejected() {
            assertThrows(IllegalArgumentException.class, () -> new FormMaskingBodyFilter(List.of().toArray(String[]::new)));
        }

    }

    @Nested
    @DisplayName("Regex")
    class Regex {

        @Test
        @DisplayName("Check only the captured group is replaced")
        void checkOnlyGroupReplaced() {
            LoggedBodyFilter filter = new RegexMaskingBodyFilter("(?i)Bearer (\\S+)", 1);
            assertEquals("Authorization: Bearer *** and more",
                    filter(filter, "Authorization: Bearer abc.def.ghi and more"));
        }

        @Test
        @DisplayName("Check every match is replaced")
        void checkEveryMatchReplaced() {
            LoggedBodyFilter filter = new RegexMaskingBodyFilter("id=(\\d+)", 1);
            assertEquals("id=***&id=***", filter(filter, "id=12&id=34"));
        }

        @Test
        @DisplayName("Check a group the pattern does not have is rejected when the filter is created")
        void checkMissingGroupRejected() {
            // Accepted, it failed on the first match of every body filtered, which drops the body: every
            // payload the filter was declared for ended up out of the logs, one error at a time
            assertThrows(IllegalArgumentException.class, () -> new RegexMaskingBodyFilter("id=(\\d+)", 2));
            assertThrows(IllegalArgumentException.class, () -> new RegexMaskingBodyFilter("id=(\\d+)", -1));
        }

    }

    @Nested
    @DisplayName("Composition")
    class Composition {

        @Test
        @DisplayName("Check filters declared in order run in that order on the same body")
        void checkFiltersComposed() {
            StringBuilder body = new StringBuilder("""
                    {"password":"hunter2","token":"abc"}""");
            new JsonMaskingBodyFilter("password").filter(body);
            new JsonMaskingBodyFilter("token").filter(body);
            assertEquals("""
                    {"password":"***","token":"***"}""", body.toString());
        }

        @Test
        @DisplayName("Check a body with nothing to mask is handed back as it is, without being copied")
        void checkUnaffectedBodyNotCopied() {
            // Every filter declared runs on every body logged, and most bodies carry none of the values a
            // masking filter looks for: copying each of them for nothing is a copy of every payload
            CharSequence body = """
                    {"user":"jane"}""";
            assertSame(body, new JsonMaskingBodyFilter("password").apply(body));
        }

        @Test
        @DisplayName("Check masking a body produces a masked copy and leaves the body given as it was")
        void checkMaskingLeavesBodyGivenUntouched() {
            StringBuilder body = new StringBuilder("""
                    {"password":"hunter2","user":"jane"}""");

            CharSequence masked = new JsonMaskingBodyFilter("password").apply(body);

            assertEquals("""
                    {"password":"***","user":"jane"}""", masked.toString());
            assertEquals("""
                    {"password":"hunter2","user":"jane"}""", body.toString());
        }

        @Test
        @DisplayName("Check a filter leaving a body untouched does not replace its content")
        void checkUntouchedBodyKeepsItsBuilder() {
            // The filter must be able to run on every request without allocating a copy of a payload it
            // has nothing to mask in
            StringBuilder body = new StringBuilder("""
                    {"user":"jane"}""");
            StringBuilder same = body;
            new JsonMaskingBodyFilter("password").filter(body);
            assertSame(same, body);
            assertEquals("""
                    {"user":"jane"}""", body.toString());
        }

    }

}
