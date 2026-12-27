package com.chavaillaz.jakarta.rs.filter;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Arrays.asList;
import static java.util.regex.Pattern.quote;
import static java.util.stream.Collectors.joining;

import java.util.Collection;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * Masks the value of the named parameters of an {@code application/x-www-form-urlencoded} body.
 * <pre>{@code
 * new FormMaskingBodyFilter("password", "client_secret");
 * // grant_type=password&username=jane&password=hunter2
 * // -> grant_type=password&username=jane&password=***
 * }</pre>
 * A value equal to a masked name is left alone, as {@code grant_type=password} is above. Names are matched
 * exactly, whether the body percent-encodes some of their characters (as UTF-8) or not: browsers send
 * {@code user[password]} as {@code user%5Bpassword%5D}. An empty value is masked too.
 */
public class FormMaskingBodyFilter extends MaskingBodyFilter {

    /**
     * Creates a filter masking the given parameters with {@link #DEFAULT_MASK}.
     *
     * @param parameters The names of the form parameters whose value must be masked
     */
    public FormMaskingBodyFilter(String... parameters) {
        this(DEFAULT_MASK, asList(parameters));
    }

    /**
     * Creates a filter masking the given parameters.
     *
     * @param mask       The replacement to write in place of each masked value
     * @param parameters The names of the form parameters whose value must be masked
     */
    public FormMaskingBodyFilter(String mask, Collection<String> parameters) {
        super(pattern(parameters), 2, mask);
    }

    /**
     * Builds the pattern matching the value of any of the given parameters.
     *
     * @param parameters The names of the form parameters whose value must be masked
     * @return The pattern, capturing the value to mask as its second group
     */
    protected static Pattern pattern(Collection<String> parameters) {
        if (parameters.isEmpty()) {
            throw new IllegalArgumentException("At least one parameter name is required to mask anything");
        }
        String names = parameters.stream()
                .map(FormMaskingBodyFilter::inAnySpelling)
                .collect(joining("|"));
        // The first group anchors the name where a parameter begins, and is kept by the replacement
        return Pattern.compile("(\\A|[&?])(?:" + names + ")=([^&]*)");
    }

    /**
     * Builds the pattern matching the given name however a body spells it, each of its characters as it is or
     * percent-encoded, and a space as a plus sign too.
     *
     * @param name The name of a form parameter
     * @return The pattern, without any capturing group
     */
    private static String inAnySpelling(String name) {
        HexFormat percentEncoded = HexFormat.of().withPrefix("%");
        return name.codePoints()
                .mapToObj(Character::toString)
                .map(character -> "(?:" + quote(character) + "|(?i:" + percentEncoded.formatHex(character.getBytes(UTF_8)) + ")"
                        + (" ".equals(character) ? "|\\+" : "") + ")")
                .collect(joining());
    }

}
