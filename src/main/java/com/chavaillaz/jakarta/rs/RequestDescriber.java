package com.chavaillaz.jakarta.rs;

import static com.chavaillaz.jakarta.rs.LoggedField.REQUEST_ID;
import static com.chavaillaz.jakarta.rs.LoggedField.REQUEST_METHOD;
import static com.chavaillaz.jakarta.rs.LoggedField.REQUEST_PARAMETERS;
import static com.chavaillaz.jakarta.rs.LoggedField.REQUEST_URI;
import static com.chavaillaz.jakarta.rs.LoggedField.RESOURCE_CLASS;
import static com.chavaillaz.jakarta.rs.LoggedField.RESOURCE_METHOD;
import static com.chavaillaz.jakarta.rs.LoggedMapping.MappingType.PATH;
import static com.chavaillaz.jakarta.rs.LoggedMapping.MappingType.QUERY;
import static com.chavaillaz.jakarta.rs.filter.MaskingBodyFilter.DEFAULT_MASK;
import static com.chavaillaz.jakarta.rs.internal.Sanitizer.requestIdOf;
import static com.chavaillaz.jakarta.rs.internal.Sanitizer.sanitize;
import static java.lang.Character.isISOControl;
import static java.lang.Character.isLetterOrDigit;
import static java.lang.Character.isSpaceChar;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Map.Entry.comparingByKey;
import static java.util.Objects.requireNonNullElse;
import static java.util.stream.Collectors.joining;
import static org.apache.commons.lang3.StringUtils.EMPTY;
import static org.apache.commons.lang3.StringUtils.containsNone;

import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.PathSegment;
import jakarta.ws.rs.core.UriInfo;
import java.lang.reflect.Method;
import java.util.BitSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.commons.lang3.StringUtils;
import org.jspecify.annotations.Nullable;

import com.chavaillaz.jakarta.rs.LoggedMapping.MappingType;
import com.chavaillaz.jakarta.rs.internal.Sanitizer;

/**
 * Describes a request received and the resource matched for it, as the fields of {@link LoggedField}
 * {@link LoggedFeature} puts in MDC once a request starts.
 * <p>
 * All of it but the resource comes from the client, and is treated as such: whatever reaches the logs is
 * sanitized first (see {@link Sanitizer#sanitize(String)}), the identifier a client supplies is bounded
 * (see {@link Sanitizer#requestIdOf(String)}), and the value of a parameter reported as sensitive is masked, in
 * the query as in the path.
 */
final class RequestDescriber {

    /**
     * Characters escaped in the name of a query parameter: those separating parameters, a name from its value,
     * and the escape character.
     */
    private static final String NAME_SEPARATORS = "%&=";

    /**
     * Characters escaped in the value of a query parameter: those separating parameters, and the escape
     * character. A value may hold {@code =}, a parameter being split at the first one.
     */
    private static final String VALUE_SEPARATORS = "%&";

    /**
     * Matrix parameter of a path, its value ending with the segment it belongs to or where another parameter
     * starts.
     */
    private static final Pattern MATRIX_PARAMETER = Pattern.compile(";([^;/=]*)=([^;/]*)");

    /**
     * All the matrix parameters of a segment of a path.
     */
    private static final Pattern MATRIX_PARAMETERS = Pattern.compile(";[^/]*");

    /**
     * Character ending the value of a matrix parameter, as a client sends it when the value holds it.
     */
    private static final Pattern ENCODED_SEPARATOR = Pattern.compile("%(?:2[Ff]|3[Bb])");

    /**
     * Length up to which the value of a path parameter may well be part of another word of the path, as the
     * {@code 1} of {@code /patients/1/visits/11}.
     */
    private static final int SHORT_VALUE_LENGTH = 3;

    /**
     * Length of the longest path searched for its segments or for the value of a path parameter, a client being
     * able to choose both so that the search takes a time growing with the square of that length.
     */
    private static final int SEARCHED_PATH_LENGTH = 2048;

    private final BiPredicate<MappingType, String> sensitive;

    /**
     * Creates a describer masking the parameters the given predicate reports.
     *
     * @param sensitive Whether the value of the parameter of the given type and name must be kept out of the logs
     */
    RequestDescriber(BiPredicate<MappingType, String> sensitive) {
        this.sensitive = sensitive;
    }

    /**
     * Describes the given request and the resource matched for it, handing each field describing them over
     * to the given output.
     *
     * @param request   The context of the request received
     * @param resource  The resource matched for the request
     * @param requestId The identifier obtained for the request, {@code null} if there is none, made fit to
     *                  be logged here as it may come from the client (see
     *                  {@link Sanitizer#requestIdOf(String)})
     * @param query     What reads the query parameters of the request, by name, once its identifier and its path are
     *                  handed over, for a failure to do so to be logged with them
     * @param output    What to do with each field, given its value
     */
    void describe(ContainerRequestContext request, ResourceInfo resource, @Nullable String requestId,
                  Supplier<Map<String, List<String>>> query, BiConsumer<LoggedField, @Nullable String> output) {
        UriInfo uriInfo = request.getUriInfo();
        output.accept(REQUEST_ID, requestIdOf(requestId));
        output.accept(REQUEST_URI, sanitize(describePath(uriInfo)));
        output.accept(REQUEST_PARAMETERS, sanitize(describeQuery(query.get())));
        output.accept(REQUEST_METHOD, sanitize(request.getMethod()));
        Class<?> resourceClass = resource.getResourceClass();
        if (resourceClass != null) {
            output.accept(RESOURCE_CLASS, resourceClass.getSimpleName());
        }
        Method resourceMethod = resource.getResourceMethod();
        if (resourceMethod != null) {
            output.accept(RESOURCE_METHOD, resourceMethod.getName());
        }
    }

    /**
     * Gets the path of the given request relative to the base URI, starting with a slash, which RESTEasy gives
     * it and Jersey does not, so the lines logging a request read the same whatever implements JAX-RS.
     *
     * @param uriInfo The URI information of the request
     * @return The path of the request, starting with a slash
     */
    private static String pathOf(UriInfo uriInfo) {
        String path = uriInfo.getPath();
        return path.startsWith("/") ? path : "/" + path;
    }

    /**
     * Renders the path of the given request, masking the values of the sensitive parameters it holds. They are
     * looked for in its text, as nothing in JAX-RS tells where a parameter stands in it.
     * <p>
     * The path is decoded, but for the characters that would read as something else once they are (see
     * {@link #markReserved(UriInfo, String, BitSet)}): a blank would end it, and what follows pass for the rest of
     * the line.
     *
     * @param uriInfo The URI information of the request
     * @return The rendered path, starting with a slash
     */
    String describePath(UriInfo uriInfo) {
        String path = pathOf(uriInfo);
        BitSet masked = new BitSet();
        markMatrixParameters(uriInfo, path, masked);
        markPathParameters(uriInfo, path, masked);
        BitSet encoded = new BitSet();
        markReserved(uriInfo, path, encoded);
        if (masked.isEmpty() && encoded.isEmpty()) {
            return path;
        }

        StringBuilder rendered = new StringBuilder(path.length());
        int position = 0;
        while (position < path.length()) {
            if (masked.get(position)) {
                rendered.append(DEFAULT_MASK);
                position = masked.nextClearBit(position);
            } else if (encoded.get(position)) {
                appendEncoded(rendered, path.charAt(position++));
            } else {
                rendered.append(path.charAt(position++));
            }
        }
        return rendered.toString();
    }

    /**
     * Marks the characters of the given path that only stand for themselves encoded, as the client sent them: white
     * space, control characters, {@code %}, {@code ?}, {@code #}, and the {@code /} and {@code ;} a segment holds.
     * Those a matrix parameter holds are left as they are, no container telling where it stands in the path.
     *
     * @param uriInfo The URI information of the request
     * @param path    The path of the request, decoded
     * @param encoded The characters of the path to encode, completed by this method
     */
    private static void markReserved(UriInfo uriInfo, String path, BitSet encoded) {
        for (int i = 0; i < path.length(); i++) {
            if (isReserved(path.charAt(i))) {
                encoded.set(i);
            }
        }
        if (path.length() > SEARCHED_PATH_LENGTH) {
            return;
        }

        int end = 0;
        for (PathSegment segment : uriInfo.getPathSegments()) {
            int start = path.indexOf("/" + segment.getPath(), end) + 1;
            if (start == 0) {
                return;
            }
            end = start + segment.getPath().length();
            for (int i = start; i < end; i++) {
                if (path.charAt(i) == '/' || path.charAt(i) == ';') {
                    encoded.set(i);
                }
            }
        }
    }

    /**
     * Indicates whether the given character would read as the end of a decoded path, or as an escape sequence, wherever
     * it stands in it.
     *
     * @param character The character of a decoded path
     * @return {@code true} for white space, a control character, {@code %}, {@code ?} or {@code #}, {@code false}
     * otherwise
     */
    private static boolean isReserved(char character) {
        return "%?#".indexOf(character) >= 0 || isSpaceChar(character) || isISOControl(character);
    }

    /**
     * Marks the values of the sensitive matrix parameters ({@code ;name=value}) of the given path. Callers and
     * containers name them as they do query parameters, and they belong to the path: one is sensitive when a
     * parameter of its name would be in either.
     *
     * @param uriInfo The URI information of the request
     * @param path    The path of the request, decoded
     * @param masked  The characters of the path to mask, completed by this method
     */
    private void markMatrixParameters(UriInfo uriInfo, String path, BitSet masked) {
        if (path.indexOf(';') < 0) {
            return;
        }
        boolean separatorEncoded = mayHoldEncodedSeparator(uriInfo);
        Matcher parameter = MATRIX_PARAMETER.matcher(path);
        while (parameter.find()) {
            String name = parameter.group(1);
            if (sensitive.test(QUERY, name) || sensitive.test(PATH, name)) {
                if (separatorEncoded) {
                    // Decoded, one the value holds reads as its end: the value may go on until the end of the path
                    masked.set(parameter.start(2), path.length());
                    return;
                }
                masked.set(parameter.start(2), parameter.end(2));
            }
        }
    }

    /**
     * Indicates whether the client may have encoded a separator in the path of the given request, as part of a
     * value.
     *
     * @param uriInfo The URI information of the request
     * @return {@code true} if it did, or if nothing tells, {@code false} otherwise
     */
    private static boolean mayHoldEncodedSeparator(UriInfo uriInfo) {
        try {
            return ENCODED_SEPARATOR.matcher(uriInfo.getRequestUri().getRawPath()).find();
        } catch (RuntimeException e) {
            // Characters a URI does not allow, which some containers accept until they are asked for one
            return true;
        }
    }

    /**
     * Marks the values of the sensitive path parameters in the given path.
     *
     * @param uriInfo The URI information of the request
     * @param path    The path of the request, decoded
     * @param masked  The characters of the path to mask, completed by this method
     */
    private void markPathParameters(UriInfo uriInfo, String path, BitSet masked) {
        Map<String, List<String>> parameters = uriInfo.getPathParameters();
        if (parameters == null) {
            // Not from a container, but from a test of the application mocking the request
            return;
        }
        parameters.forEach((name, values) -> {
            if (sensitive.test(PATH, name)) {
                values.stream()
                        .filter(StringUtils::isNotEmpty)
                        .forEach(value -> markValue(value, path, masked));
            }
        });
    }

    /**
     * Marks the given value wherever the given path holds it. The whole path is marked when it is too long to be
     * searched, or does not hold the value as it is: a value going over several segments comes without the matrix
     * parameters between them, except from Apache CXF.
     * <p>
     * A short value is only marked where it stands alone, provided it does somewhere: marked as well in the
     * words of the path, which are no secret, it would be given away by them.
     *
     * @param value  The value to mask, decoded
     * @param path   The path of the request, decoded
     * @param masked The characters of the path to mask, completed by this method
     */
    private static void markValue(String value, String path, BitSet masked) {
        // Without the matrix parameters, a copy of the value in one of them not being where it stands
        String segments = value.indexOf(';') < 0 ? MATRIX_PARAMETERS.matcher(path).replaceAll(";") : path;
        if (path.length() > SEARCHED_PATH_LENGTH || !segments.contains(value)) {
            masked.set(1, path.length());
            return;
        }

        BitSet everywhere = new BitSet();
        BitSet alone = new BitSet();
        for (int start = path.indexOf(value); start >= 0; start = path.indexOf(value, start + 1)) {
            int end = start + value.length();
            everywhere.set(start, end);
            if (value.length() <= SHORT_VALUE_LENGTH && isAlone(path, start, end)) {
                alone.set(start, end);
            }
        }
        masked.or(alone.isEmpty() ? everywhere : alone);
    }

    /**
     * Indicates whether a part of the given path stands alone, neither preceded nor followed by a letter or a
     * digit.
     *
     * @param path  The path of the request, decoded
     * @param start The index of the first character of the part
     * @param end   The index following its last character
     * @return {@code true} if the part stands alone, {@code false} otherwise
     */
    private static boolean isAlone(String path, int start, int end) {
        return (start == 0 || !isLetterOrDigit(path.charAt(start - 1)))
                && (end == path.length() || !isLetterOrDigit(path.charAt(end)));
    }

    /**
     * Renders the given query parameters as a single, deterministically ordered string, masking the value
     * of those carrying a credential.
     * <p>
     * The parameter name is kept even when its value is masked, as the name is what is useful for
     * troubleshooting (knowing an {@code access_token} was supplied at all) and is not itself the secret.
     * <p>
     * Names and values are decoded, so the characters separating them are escaped (see {@link #escape}): a
     * value holding {@code &access_token=forged} would otherwise read as a parameter of its own.
     *
     * @param parameters The query parameters of the request, by name
     * @return The rendered query parameters, empty if the request has none
     */
    String describeQuery(Map<String, List<String>> parameters) {
        if (parameters.isEmpty()) {
            // Short-circuits the sorted stream below for the (very common) case of a request without
            // any query parameter, this method being on the path of every single request
            return EMPTY;
        }
        return parameters.entrySet()
                .stream()
                .sorted(comparingByKey())
                .map(entry -> escape(entry.getKey(), NAME_SEPARATORS) + "=" + (sensitive.test(QUERY, entry.getKey())
                        ? DEFAULT_MASK
                        // Apache CXF gives null for a parameter sent without a value, which would read as this text
                        : entry.getValue().stream().map(value -> escape(requireNonNullElse(value, EMPTY), VALUE_SEPARATORS)).collect(joining(","))))
                .collect(joining("&"));
    }

    /**
     * Percent-encodes the given characters of a decoded name or value, so the rendered query reads back as it
     * was sent. Left as it is in the common case, where there are none of them.
     *
     * @param decoded    The decoded name or value
     * @param separators The characters to encode
     * @return The name or value, its separators encoded
     */
    private static String escape(String decoded, String separators) {
        if (containsNone(decoded, separators)) {
            return decoded;
        }
        StringBuilder escaped = new StringBuilder(decoded.length() + 8);
        for (char character : decoded.toCharArray()) {
            if (separators.indexOf(character) >= 0) {
                appendEncoded(escaped, character);
            } else {
                escaped.append(character);
            }
        }
        return escaped.toString();
    }

    /**
     * Appends the given character to the given text, percent-encoded as a URI holds it.
     *
     * @param text      The text to complete
     * @param character The character to encode
     */
    private static void appendEncoded(StringBuilder text, char character) {
        for (byte octet : String.valueOf(character).getBytes(UTF_8)) {
            text.append('%').append(HexFormat.of().withUpperCase().toHexDigits(octet));
        }
    }

}
