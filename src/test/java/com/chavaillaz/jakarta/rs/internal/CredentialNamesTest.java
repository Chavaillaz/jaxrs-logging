package com.chavaillaz.jakarta.rs.internal;

import static com.chavaillaz.jakarta.rs.internal.CredentialNames.isHeader;
import static com.chavaillaz.jakarta.rs.internal.CredentialNames.isQueryParameter;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Locale;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@DisplayName("Credential names")
class CredentialNamesTest {

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"Authorization", "cookie", "X-Api-Key", "X-Amz-Security-Token", "x-goog-api-key",
            "Ocp-Apim-Subscription-Key", "x-functions-key", "Private-Token", "X-Vault-Token", "apikey",
            "Proxy-Authorization", "WWW-Authenticate", "Proxy-Authenticate", "Set-Cookie", "X-Auth-Token",
            "X-Access-Token", "X-CSRF-Token", "X-CSRFToken", "X-XSRF-TOKEN", "X-Auth-Key", "X-Session-Token",
            "X-Gitlab-Token", "X-Shopify-Access-Token", "X-RapidAPI-Key", "X-Hub-Signature-256",
            "X-Serverless-Authorization", "X-Forwarded-Access-Token", "Cf-Access-Jwt-Assertion",
            "X-Goog-Iap-Jwt-Assertion", "X-Amzn-Oidc-Accesstoken", "X-Amzn-Oidc-Data", "X-Ms-Token-Aad-Access-Token"})
    @DisplayName("Check a header conventionally carrying a credential is recognized, those a proxy adds included")
    void checkCredentialHeaderRecognized(String name) {
        assertTrue(isHeader(name));
        assertTrue(isHeader(name.toUpperCase(Locale.ROOT)));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"Referer", "X-Original-URL", "X-Original-URI", "X-Forwarded-Uri", "X-Rewrite-URL",
            "X-Envoy-Original-Path", "X-WAWS-Unencoded-URL"})
    @DisplayName("Check a header giving a URL is recognized, its query holding whatever the caller put there")
    void checkUrlHeaderRecognized(String name) {
        assertTrue(isHeader(name));
        assertTrue(isHeader(name.toLowerCase(Locale.ROOT)));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"access_token", "Password", "client_secret", "X-Amz-Signature",
            "X-Amz-Security-Token", "X-Goog-Signature", "sig", "private_token", "auth", "authorization", "token",
            "refresh_token", "id_token", "id_token_hint", "passwd", "pwd", "secret", "signature", "jwt",
            "passphrase", "authToken", "client_assertion", "subscription-key", "access_key", "secretKey",
            "auth_key", "jsessionid"})
    @DisplayName("Check a query parameter conventionally carrying a credential is recognized")
    void checkCredentialQueryParameterRecognized(String name) {
        // The signature and session token of a presigned URL are what grants access to what it points at
        assertTrue(isQueryParameter(name));
        assertTrue(isQueryParameter(name.toUpperCase(Locale.ROOT)));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"access_token", "access-token", "accessToken", "AccessToken", "access.token",
            "accesstoken", "ACCESS_TOKEN", "access token", "access_token[]", "user[accessToken]", "$accessToken",
            "oauth.access_token", "access_token2"})
    @DisplayName("Check the name of a credential is recognized in every spelling")
    void checkCredentialRecognizedInAnySpelling(String name) {
        assertTrue(isQueryParameter(name));
        assertTrue(isHeader(name));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"pageToken", "nextPageToken", "next_token", "NextToken", "previous_token",
            "pagination_token", "__paging_token", "cursorToken", "continuation-token", "syncToken", "nextSyncToken",
            "resumeToken", "resumptionToken", "$skiptoken", "$deltaToken", "X-Next-Page-Token"})
    @DisplayName("Check a token telling where a list goes on is not mistaken for a credential")
    void checkPagingTokenNotRecognized(String name) {
        assertFalse(isQueryParameter(name));
        assertFalse(isHeader(name));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"topic", "code", "state", "nonce", "scope", "key", "keyword", "sortKey", "partitionKey",
            "publicKey", "Idempotency-Key", "Sec-WebSocket-Key", "X-Request-ID", "User-Agent", "If-None-Match",
            "tokenType", "token_type", "token_type_hint", "token_endpoint", "tokens", "max_tokens", "tokenize",
            "signatureDate", "signature_version", "oauth_signature_method", "X-Amz-SignedHeaders", "X-Amz-Algorithm",
            "X-Amz-Credential", "X-Amz-Expires", "AWSAccessKeyId", "api_key_id", "client_id", "client_assertion_type",
            "secretary", "secret_question", "passwordHint", "password_expired", "passwordless", "passport",
            "compass", "bypass", "author", "authority", "auth_time", "authorizationType", "oauth_nonce",
            "jwt_issuer", "cookieConsent", "design", "sigma", "significance", "insight", "spwdate", "X-Auth-Email",
            "X-Amzn-Oidc-Identity", "X-Ms-Token-Aad-Expires-On", "Referrer-Policy", "Origin", "X-Forwarded-Host",
            "", "_", "42"})
    @DisplayName("Check an ordinary name is left alone, one that merely holds the name of a credential included")
    void checkOrdinaryNameNotRecognized(String name) {
        assertFalse(isQueryParameter(name));
        assertFalse(isHeader(name));
    }

    @Test
    @DisplayName("Check a missing name is not mistaken for a credential")
    void checkMissingNameNotRecognized() {
        assertFalse(isHeader(null));
        assertFalse(isQueryParameter(null));
    }

}
