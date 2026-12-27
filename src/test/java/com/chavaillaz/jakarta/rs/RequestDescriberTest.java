package com.chavaillaz.jakarta.rs;

import static com.chavaillaz.jakarta.rs.LoggedField.REQUEST_ID;
import static com.chavaillaz.jakarta.rs.LoggedField.REQUEST_METHOD;
import static com.chavaillaz.jakarta.rs.LoggedField.REQUEST_PARAMETERS;
import static com.chavaillaz.jakarta.rs.LoggedField.REQUEST_URI;
import static com.chavaillaz.jakarta.rs.LoggedField.RESOURCE_CLASS;
import static com.chavaillaz.jakarta.rs.LoggedField.RESOURCE_METHOD;
import static com.chavaillaz.jakarta.rs.LoggedMapping.MappingType.HEADER;
import static com.chavaillaz.jakarta.rs.LoggedMapping.MappingType.PATH;
import static com.chavaillaz.jakarta.rs.LoggedMapping.MappingType.QUERY;
import static java.util.Arrays.asList;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.UriInfo;
import java.lang.reflect.Method;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jboss.resteasy.core.interception.jaxrs.PreMatchContainerRequestContext;
import org.jboss.resteasy.mock.MockHttpRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Exercises {@link RequestDescriber} directly: the request identifier edge cases are covered through a
 * request by {@link LoggedFeatureTest}.
 */
@DisplayName("Request describer")
class RequestDescriberTest {

    final RequestDescriber describer = new RequestDescriber((type, name) -> type == QUERY && "access_token".equals(name));

    interface ArticleResource {

        void find();

    }

    static ResourceInfo resource(Class<?> resourceClass, Method resourceMethod) {
        return new ResourceInfo() {

            @Override
            public Method getResourceMethod() {
                return resourceMethod;
            }

            @Override
            public Class<?> getResourceClass() {
                return resourceClass;
            }

        };
    }

    Map<LoggedField, String> describe(String method, String uri, ResourceInfo resource) throws Exception {
        Map<LoggedField, String> fields = new EnumMap<>(LoggedField.class);
        describer.describe(new PreMatchContainerRequestContext(MockHttpRequest.create(method, uri)), resource, "abc-123", fields::put);
        return fields;
    }

    @Test
    @DisplayName("Check a request is described along with the resource matched for it")
    void checkRequestDescribed() throws Exception {
        Map<LoggedField, String> fields = describe("GET", "/articles/42?topic=news",
                resource(ArticleResource.class, ArticleResource.class.getMethod("find")));

        assertEquals(Map.of(
                REQUEST_ID, "abc-123",
                REQUEST_URI, "/articles/42",
                REQUEST_PARAMETERS, "topic=news",
                REQUEST_METHOD, "GET",
                RESOURCE_CLASS, "ArticleResource",
                RESOURCE_METHOD, "find"), fields);
    }

    @Test
    @DisplayName("Check a request no resource was matched for is described without one")
    void checkRequestDescribedWithoutResource() throws Exception {
        Map<LoggedField, String> fields = describe("GET", "/articles", resource(null, null));

        assertEquals(Set.of(REQUEST_ID, REQUEST_URI, REQUEST_PARAMETERS, REQUEST_METHOD), fields.keySet());
    }

    @ParameterizedTest
    @CsvSource({"articles/42, /articles/42", "'', /"})
    @DisplayName("Check the path of a request starts with a slash, whatever the container gives")
    void checkPathStartsWithSlash(String path, String described) {
        // Given: the path relative to the base URI as Jersey gives it, without the slash RESTEasy starts it with
        UriInfo uriInfo = mock(UriInfo.class);
        doReturn(path).when(uriInfo).getPath();
        doReturn(new MultivaluedHashMap<>()).when(uriInfo).getQueryParameters();
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        doReturn(uriInfo).when(request).getUriInfo();
        doReturn("GET").when(request).getMethod();
        Map<LoggedField, String> fields = new EnumMap<>(LoggedField.class);

        // When
        describer.describe(request, resource(null, null), "abc-123", fields::put);

        // Then
        assertEquals(described, fields.get(REQUEST_URI));
    }

    /**
     * Describes the path of a request, for which a parameter of the path is sensitive when its name says so.
     *
     * @param path       The decoded path, as a container gives it
     * @param parameters The decoded path parameters, as a container gives them
     * @return The path described
     */
    static String describePath(String path, Map<String, List<String>> parameters) {
        MultivaluedMap<String, String> pathParameters = new MultivaluedHashMap<>();
        pathParameters.putAll(parameters);
        UriInfo uriInfo = mock(UriInfo.class);
        doReturn(path).when(uriInfo).getPath();
        doReturn(pathParameters).when(uriInfo).getPathParameters();
        doReturn(new MultivaluedHashMap<>()).when(uriInfo).getQueryParameters();
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        doReturn(uriInfo).when(request).getUriInfo();
        Map<LoggedField, String> fields = new EnumMap<>(LoggedField.class);
        new RequestDescriber((type, name) -> type == PATH && name.startsWith("secret"))
                .describe(request, resource(null, null), "abc-123", fields::put);
        return fields.get(REQUEST_URI);
    }

    @ParameterizedTest(name = "{0} holding {1}")
    @CsvSource(delimiter = '|', value = {
            "/reset/SECRET         | SECRET              | /reset/***",
            "reset/SEC RET/        | SEC RET             | /reset/***/",
            "/reset/SEC;RET        | SEC;RET             | /reset/***",
            "/reset/$1.*           | $1.*                | /reset/***",
            "/files/SEC/RET        | SEC/RET             | /files/***",
            "/parts/42-SECRET.pdf  | SECRET              | /parts/42-***.pdf",
            // Wherever the path holds it, however often
            "/links/SECRET/xSECRET | SECRET              | /links/***/x***",
            "/links/xSECSECSEC     | SECSEC              | /links/x***",
            // Beside what is encoded in the path, masked itself rather than encoded
            "/reset/SEC RET/a b    | SEC RET             | /reset/***/a%20b",
            // A short one where it stands alone, unless it does nowhere
            "/patients/1/visits/11 | 1                   | /patients/***/visits/11",
            "/bills/42/bill-42.pdf | 42                  | /bills/***/bill-***.pdf",
            "/2/articles/2         | 2                   | /***/articles/***",
            "/articles/v2          | 2                   | /articles/v***",
            "/x123/123             | 123                 | /x123/***",
            "/x1234/1234           | 1234                | /x***/***",
            // Over several segments, whose matrix parameters only Apache CXF leaves in the value
            "files/SEC;v=1/RET;v=2 | SEC;v=1/RET;v=2     | /files/***",
            "/files/SEC;v=1/RET    | SEC/RET             | /***",
            "/files/SEC;v=SEC/RET  | SEC/RET             | /***",
            "/files/SEC/RET;v=1    | SEC/RET             | /files/***;v=1"
    })
    @DisplayName("Check the value of a path parameter reported as sensitive is masked in the path")
    void checkSensitivePathParameterMasked(String path, String secret, String described) {
        assertEquals(described, describePath(path, Map.of("secret", List.of(secret))));
    }

    @Test
    @DisplayName("Check the path parameters reported as sensitive are all masked, and only those")
    void checkSensitivePathParametersMasked() {
        // One value holding another, a parameter matched twice and one matching nothing
        assertEquals("/users/jane/***/***/***", describePath("/users/jane/SECRET/SECRET-2/SECRET-3", Map.of(
                "user", List.of("jane"),
                "secret", List.of("SECRET"),
                "secrets", List.of("SECRET-3", "SECRET-2"),
                "secret-suffix", List.of(""))));
    }

    @Test
    @DisplayName("Check a path too long to be searched is masked as a whole when it holds a sensitive parameter")
    void checkLongPathMasked() {
        String token = "SECRET".repeat(400);

        assertEquals("/***", describePath("/reset/" + token, Map.of("secret", List.of(token))));
        assertEquals("/reset/" + token, describePath("/reset/" + token, Map.of("token", List.of(token))));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "/list;access_token=SECRET              | /list;access_token=***",
            "/list;topic=news;access_token=SECRET/  | /list;topic=news;access_token=***/",
            "/a;access_token=SECRET;b/list;c=1;c=2  | /a;access_token=***;b/list;c=1;c=2",
            "/list;access_token=A;access_token=B=C  | /list;access_token=***;access_token=***",
            "/list;access%5Ftoken=SECRET            | /list;access_token=***",
            "/list;access_token=;topic=news         | /list;access_token=;topic=news",
            // Nothing tells where the value ends once decoded
            "/list;access_token=SEC%2FRET%3bX/42    | /list;access_token=***",
            "/list;access_token=SEC%2FRET/42        | /list;access_token=***",
            "/list;access_token=%3BSECRET;topic=news | /list;access_token=***",
            "/list;topic=a%2Fb/42                   | /list;topic=a/b/42"
    })
    @DisplayName("Check the value of a matrix parameter reported as sensitive is masked in the path")
    void checkSensitiveMatrixParameterMasked(String uri, String described) throws Exception {
        assertEquals(described, describe("GET", uri, resource(null, null)).get(REQUEST_URI));
    }

    @Test
    @DisplayName("Check a sensitive matrix parameter is masked when the container cannot give the URI of the request")
    void checkMatrixParameterMaskedWithoutUri() {
        // Given: characters a URI does not allow, which the container only finds out about once asked for one
        UriInfo uriInfo = mock(UriInfo.class);
        doReturn("/list;access_token=SEC|RET/42").when(uriInfo).getPath();
        doThrow(new IllegalArgumentException("Illegal character")).when(uriInfo).getRequestUri();

        // When, then: up to the end, nothing telling which separators the client encoded
        assertEquals("/list;access_token=***", describer.describePath(uriInfo));
    }

    @Test
    @DisplayName("Check a matrix parameter is masked when a path parameter of its name would be")
    void checkMatrixParameterMaskedAsPathParameter() throws Exception {
        RequestDescriber pathOnly = new RequestDescriber((type, name) -> type == PATH && "code".equals(name));
        Map<LoggedField, String> fields = new EnumMap<>(LoggedField.class);

        pathOnly.describe(new PreMatchContainerRequestContext(MockHttpRequest.get("/list;code=SECRET?code=1")),
                resource(null, null), "abc-123", fields::put);

        assertEquals("/list;code=***", fields.get(REQUEST_URI));
        assertEquals("code=1", fields.get(REQUEST_PARAMETERS));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "/files/x%20with%20status%20200%20in%201ms | /files/x%20with%20status%20200%20in%201ms",
            "/files/x%C2%A0with%E3%80%80status%09200   | /files/x%C2%A0with%E3%80%80status%09200",
            "/files/a%3Fadmin=true%23top               | /files/a%3Fadmin=true%23top",
            "/files/100%25%20%253F                     | /files/100%25%20%253F",
            // Only the separators a segment holds, wherever another reads the same
            "/a/b/a%2Fb//a%2Fb%3Bv=1/                  | /a/b/a%2Fb//a%2Fb%3Bv=1/",
            "/a;v=1/b%3Bv=1;v=2/c                      | /a;v=1/b%3Bv=1;v=2/c",
            // Everything else is easier to read decoded
            "/files/%C3%A9t%C3%A9%F0%9F%8C%9E%26a%3D+; | /files/\u00E9t\u00E9\uD83C\uDF1E&a=+;"
    })
    @DisplayName("Check a path cannot read as the rest of the line, a query or another path once decoded")
    void checkReservedCharactersOfPathEncoded(String uri, String described) throws Exception {
        assertEquals(described, describe("GET", uri, resource(null, null)).get(REQUEST_URI));
    }

    @Test
    @DisplayName("Check control characters the client sent are removed from the description")
    void checkDescriptionSanitized() throws Exception {
        Map<LoggedField, String> fields = describe("GET", "/articles/%0D%0A42?topic=a%E2%80%A8b", resource(null, null));

        assertEquals("/articles/%0D%0A42", fields.get(REQUEST_URI));
        assertEquals("topic=a b", fields.get(REQUEST_PARAMETERS));
    }

    @Test
    @DisplayName("Check a query parameter cannot read as several, the characters separating them escaped")
    void checkQuerySeparatorsEscaped() throws Exception {
        // A decoded value holding "&access_token=forged" was rendered as a parameter of its own, unmasked
        Map<LoggedField, String> fields = describe("GET", "/articles?q=a%26access_token%3Dforged&odd%3Dname=100%25", resource(null, null));

        assertEquals("odd%3Dname=100%25&q=a%26access_token=forged", fields.get(REQUEST_PARAMETERS));
    }

    @Test
    @DisplayName("Check query parameters are rendered in name order, with credentials masked")
    void checkQueryDescribed() {
        Map<String, List<String>> parameters = new LinkedHashMap<>();
        parameters.put("topic", List.of("news", "sport"));
        parameters.put("access_token", List.of("secret-token"));
        parameters.put("page", List.of("2"));

        assertEquals("access_token=***&page=2&topic=news,sport", describer.describeQuery(parameters));
        assertEquals("", describer.describeQuery(Map.of()));
    }

    @Test
    @DisplayName("Check a query parameter sent without a value is rendered without one, not as null")
    void checkQueryParameterWithoutValueDescribed() {
        // As Apache CXF gives them, the other containers giving an empty value
        Map<String, List<String>> parameters = Map.of("debug", singletonList(null), "page", asList(null, "2"));

        assertEquals("debug=&page=,2", describer.describeQuery(parameters));
    }

    @Test
    @DisplayName("Check only the query parameters the predicate reports for queries are masked")
    void checkQueryMaskingFollowsPredicate() {
        RequestDescriber headersOnly = new RequestDescriber((type, name) -> type == HEADER);

        assertEquals("access_token=secret-token", headersOnly.describeQuery(Map.of("access_token", List.of("secret-token"))));
    }

}
