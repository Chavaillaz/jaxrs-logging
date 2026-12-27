package com.chavaillaz.jakarta.rs.internal;

import static java.util.Arrays.stream;
import static java.util.stream.Collectors.toUnmodifiableSet;

import java.util.List;
import java.util.Set;

import org.jspecify.annotations.Nullable;

import com.chavaillaz.jakarta.rs.LoggedFeatureConfiguration;
import com.chavaillaz.jakarta.rs.LoggedField;
import com.chavaillaz.jakarta.rs.LoggedMapping;

/**
 * The names of the headers and query parameters carrying a credential often enough to be kept out of the logs
 * by default: what callers conventionally name their secrets, a floor rather than a guarantee (see
 * {@link LoggedFeatureConfiguration.Builder#sensitiveParameters(java.util.function.BiPredicate)}).
 * <p>
 * Names are compared by their letters alone, whatever their casing, as each API spells them its own way:
 * {@code access_token}, {@code Access-Token}, {@code accessToken} and {@code user[access.token]} are all tokens.
 * What a name ends with tells what it holds, so {@code X-Acme-Token} is one as well, whereas {@code tokenType} is
 * not. A harmless parameter whose name ends like the one of a credential is thus left out of the logs too.
 */
public final class CredentialNames {

    /**
     * What the names of credentials end with, whoever issues them: passwords, the tokens of OAuth flows, sessions and
     * platforms such as GitLab, HashiCorp Vault or AWS, the API keys of Google or Azure, the assertions identity-aware
     * proxies add, and the signature that grants access to whatever a presigned URL points at.
     */
    private static final List<String> ENDINGS = List.of(
            "token",
            "secret",
            "password",
            "passwd",
            "pwd",
            "passphrase",
            "apikey",
            "accesskey",
            "secretkey",
            "privatekey",
            "authkey",
            "subscriptionkey",
            "authorization",
            "assertion",
            "jwt",
            "signature");

    /**
     * What the names of the tokens carrying no credential end with: those telling where to go on in a list, or in the
     * changes made to it, which is worth knowing of a request.
     */
    private static final List<String> PAGING_ENDINGS = List.of(
            "pagetoken",
            "pagingtoken",
            "paginationtoken",
            "nexttoken",
            "previoustoken",
            "cursortoken",
            "continuationtoken",
            "resumetoken",
            "resumptiontoken",
            "skiptoken",
            "synctoken",
            "deltatoken");

    /**
     * Headers an automatic {@link LoggedMapping} leaves out besides those {@link #ENDINGS} recognizes, as it would
     * otherwise copy bearer tokens, session cookies and API keys into the logs. An explicit mapping naming one is a
     * deliberate decision, left alone.
     */
    private static final Set<String> HEADERS = lettersOfEach(
            "Cookie",
            "Set-Cookie",
            "WWW-Authenticate",
            "Proxy-Authenticate",
            // The key of an Azure function, and the claims an AWS load balancer signs
            "X-Functions-Key",
            "X-Amzn-Oidc-Data",
            // The URL of the page calling, and that of the request as a proxy received it, their query included
            "Referer",
            "X-Original-URL",
            "X-Original-URI",
            "X-Forwarded-Uri",
            "X-Rewrite-URL",
            "X-Envoy-Original-Path",
            "X-WAWS-Unencoded-URL");

    /**
     * Query parameters whose value is masked in {@link LoggedField#REQUEST_PARAMETERS}, logged by default, and
     * left out of automatic mappings, besides those {@link #ENDINGS} recognizes: OAuth flows, presigned URLs and
     * many APIs pass credentials in the query string. Names too common for other uses, such as {@code code}, are left
     * to the application.
     */
    private static final Set<String> QUERY_PARAMETERS = lettersOfEach(
            "auth",
            // The signature of an Azure presigned URL, the token of an OpenID Connect logout, and the session a
            // servlet container writes in its URLs
            "sig",
            "id_token_hint",
            "jsessionid");

    private CredentialNames() {
        // Utility class
    }

    /**
     * Indicates whether a header of the given name conventionally carries a credential.
     *
     * @param name The header name, in any spelling, possibly {@code null}
     * @return {@code true} if the header carries a credential, {@code false} otherwise
     */
    public static boolean isHeader(@Nullable String name) {
        return isCredential(name, HEADERS);
    }

    /**
     * Indicates whether a query parameter of the given name conventionally carries a credential.
     *
     * @param name The query parameter name, in any spelling, possibly {@code null}
     * @return {@code true} if the parameter carries a credential, {@code false} otherwise
     */
    public static boolean isQueryParameter(@Nullable String name) {
        return isCredential(name, QUERY_PARAMETERS);
    }

    /**
     * Indicates whether the given name is one of those listed, or ends like the name of a credential.
     *
     * @param name   The name to check, in any spelling, possibly {@code null}
     * @param listed The letters of the names to recognize whatever they end with
     * @return {@code true} if the name is the one of a credential, {@code false} otherwise
     */
    private static boolean isCredential(@Nullable String name, Set<String> listed) {
        if (name == null) {
            return false;
        }
        String letters = lettersOf(name);
        return listed.contains(letters) || (endsWithAny(letters, ENDINGS) && !endsWithAny(letters, PAGING_ENDINGS));
    }

    /**
     * Indicates whether the given name ends with any of the given endings.
     *
     * @param letters The letters of the name to check
     * @param endings The endings to look for
     * @return {@code true} if the name has one of these endings, {@code false} otherwise
     */
    private static boolean endsWithAny(String letters, List<String> endings) {
        // Asked for each parameter of each request, which a stream or a regular expression makes slower
        for (String ending : endings) {
            if (letters.endsWith(ending)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Gets the letters of each of the given names.
     *
     * @param names The names, spelled as they usually are
     * @return The letters of these names, to recognize them in any spelling
     */
    private static Set<String> lettersOfEach(String... names) {
        return stream(names).map(CredentialNames::lettersOf).collect(toUnmodifiableSet());
    }

    /**
     * Gets the letters of the given name, in lower case, leaving out what separates or numbers its words.
     *
     * @param name The name, in any spelling
     * @return Its letters, by which it is compared
     */
    private static String lettersOf(String name) {
        StringBuilder letters = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char character = name.charAt(i);
            if (Character.isLetter(character)) {
                letters.append(Character.toLowerCase(character));
            }
        }
        return letters.toString();
    }

}
