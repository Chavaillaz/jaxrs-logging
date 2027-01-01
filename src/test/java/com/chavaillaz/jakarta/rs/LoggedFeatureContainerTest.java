package com.chavaillaz.jakarta.rs;

import static com.chavaillaz.jakarta.rs.LoggedBody.Direction.REQUEST;
import static com.chavaillaz.jakarta.rs.LoggedBody.Direction.RESPONSE;
import static com.chavaillaz.jakarta.rs.LoggedBody.LogType.LOG;
import static com.chavaillaz.jakarta.rs.LoggedFeature.REQUEST_ID_HEADER;
import static com.chavaillaz.jakarta.rs.LoggedField.DURATION;
import static com.chavaillaz.jakarta.rs.LoggedField.REQUEST_ID;
import static com.chavaillaz.jakarta.rs.LoggedField.REQUEST_METHOD;
import static com.chavaillaz.jakarta.rs.LoggedField.REQUEST_URI;
import static com.chavaillaz.jakarta.rs.LoggedField.RESPONSE_STATUS;
import static com.chavaillaz.jakarta.rs.LoggedMapping.MappingType.HEADER;
import static com.chavaillaz.jakarta.rs.LoggedMapping.MappingType.PATH;
import static com.chavaillaz.jakarta.rs.LoggedMapping.MappingType.QUERY;
import static com.chavaillaz.jakarta.rs.RequestState.START_PROPERTY;
import static com.chavaillaz.jakarta.rs.internal.BodyCapturer.WAITING_FAILURE;
import static jakarta.ws.rs.RuntimeType.SERVER;
import static jakarta.ws.rs.core.MediaType.SERVER_SENT_EVENTS;
import static jakarta.ws.rs.core.MediaType.TEXT_PLAIN;
import static jakarta.ws.rs.core.MediaType.TEXT_XML;
import static java.lang.Thread.State.TIMED_WAITING;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.CompletableFuture.runAsync;
import static java.util.concurrent.TimeUnit.MINUTES;
import static org.apache.commons.lang3.StringUtils.LF;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Timeout.ThreadMode.SEPARATE_THREAD;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

import jakarta.annotation.Priority;
import jakarta.ws.rs.ConstrainedTo;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.container.AsyncResponse;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.container.Suspended;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Feature;
import jakarta.ws.rs.core.FeatureContext;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import jakarta.ws.rs.ext.ContextResolver;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.MessageBodyReader;
import jakarta.ws.rs.ext.Provider;
import jakarta.ws.rs.sse.Sse;
import jakarta.ws.rs.sse.SseEventSink;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.io.Reader;
import java.io.StreamTokenizer;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Scanner;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.stream.Stream;
import javax.xml.transform.Source;
import javax.xml.transform.stream.StreamSource;

import org.apache.logging.log4j.core.LogEvent;
import org.jboss.resteasy.core.SynchronousDispatcher;
import org.jboss.resteasy.core.SynchronousExecutionContext;
import org.jboss.resteasy.mock.MockDispatcherFactory;
import org.jboss.resteasy.mock.MockHttpRequest;
import org.jboss.resteasy.mock.MockHttpResponse;
import org.jboss.resteasy.specimpl.ResteasyUriInfo;
import org.jboss.resteasy.spi.Dispatcher;
import org.jboss.resteasy.spi.ResteasyProviderFactory;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.slf4j.event.Level;

import com.chavaillaz.jakarta.rs.capture.DelegatingBodyCapture;
import com.chavaillaz.jakarta.rs.capture.LoggedBodyCapture;
import com.chavaillaz.jakarta.rs.filter.LoggedBodyFilter;
import com.chavaillaz.jakarta.rs.mdc.MdcPropagation;

/**
 * Runs the providers inside a real container rather than against mocked contexts: RESTEasy's in-memory
 * dispatcher, which matches, filters, intercepts and writes a request the way it does behind a server.
 * <p>
 * What only a container shows is what it actually hands a provider - which contexts it injects, which
 * callbacks it invokes and in which order, which property map they share. A provider depending on
 * anything beyond the JAX-RS contract passes every test built on mocks, and fails here.
 * <p>
 * The dispatcher waits for a suspended response to be resumed without any bound: a test whose response never is fails
 * once timed out, on a thread of its own as nothing says that wait gives in to an interruption, rather than hanging
 * the whole run.
 */
@DisplayName("Feature in a container")
@Timeout(value = 10, threadMode = SEPARATE_THREAD)
class LoggedFeatureContainerTest extends AbstractFilterTest {

    Dispatcher dispatcher;

    @BeforeEach
    void setupDispatcher() {
        dispatcher = MockDispatcherFactory.createDispatcher();
        dispatcher.getProviderFactory().registerProvider(LoggedFeature.class);
        dispatcher.getProviderFactory().registerProvider(RejectingFilter.class);
        dispatcher.getProviderFactory().registerProvider(ParsingReader.class);
        dispatcher.getRegistry().addPerRequestResource(ArticleResource.class);
        dispatcher.getRegistry().addPerRequestResource(NoteResource.class);
        dispatcher.getRegistry().addPerRequestResource(DraftResource.class);
        dispatcher.getRegistry().addPerRequestResource(ResumedResource.class);
        dispatcher.getRegistry().addPerRequestResource(ClearingResource.class);
        dispatcher.getRegistry().addPerRequestResource(SingleBodyResource.class);
        dispatcher.getRegistry().addPerRequestResource(MappedResource.class);
        dispatcher.getRegistry().addPerRequestResource(PlainResource.class);
        dispatcher.getRegistry().addPerRequestResource(ConcreteResource.class);
        dispatcher.getRegistry().addPerRequestResource(UploadResource.class);
        dispatcher.getRegistry().addPerRequestResource(SecretResource.class);
        dispatcher.getRegistry().addPerRequestResource(DirectionResource.class);
    }

    /**
     * Creates a dispatcher serving the given resources through a feature configured as given, rather than
     * through the default one the other tests share.
     *
     * @param configuration The configuration of the feature
     * @param resources     The resources to serve
     * @return The dispatcher created
     */
    static Dispatcher dispatcherWith(LoggedFeatureConfiguration configuration, Class<?>... resources) {
        Dispatcher configured = MockDispatcherFactory.createDispatcher();
        configured.getProviderFactory().registerProviderInstance(new LoggedFeature(configuration));
        for (Class<?> resource : resources) {
            configured.getRegistry().addPerRequestResource(resource);
        }
        return configured;
    }

    static MockHttpResponse invoke(Dispatcher dispatcher, MockHttpRequest request) {
        MockHttpResponse response = new MockHttpResponse();
        dispatcher.invoke(request, response);
        return response;
    }

    MockHttpResponse invoke(MockHttpRequest request) {
        return invoke(dispatcher, request);
    }

    @Test
    @DisplayName("Check a request is served, described in MDC and answered with its identifier")
    void checkRequestServedAndLogged() throws Exception {
        // When
        MockHttpResponse response = invoke(MockHttpRequest.get("/article?topic=news"));

        // Then
        assertEquals(200, response.getStatus());
        assertEquals("article", response.getContentAsString());

        LogEvent event = processed();
        assertEquals(Level.INFO.name(), event.getLevel().name());
        Map<String, String> mdc = event.getContextData().toMap();
        assertEquals("GET", mdc.get("request-method"));
        assertEquals("/article", mdc.get("request-uri"));
        assertEquals("topic=news", mdc.get("request-parameters"));
        assertEquals("ArticleResource", mdc.get("resource-class"));
        assertEquals("get", mdc.get("resource-method"));
        assertEquals("200", mdc.get("response-status"));
        assertNotNull(mdc.get("duration"));
        assertNotNull(mdc.get("request-id"));
        assertEquals(mdc.get("request-id"), response.getOutputHeaders().getFirst(REQUEST_ID_HEADER));
    }

    @Test
    @DisplayName("Check the request and response bodies are logged")
    void checkBodiesLogged() throws Exception {
        // Given
        MockHttpRequest request = MockHttpRequest.post("/article")
                .contentType(TEXT_PLAIN)
                .content("hello".getBytes(UTF_8));

        // When
        MockHttpResponse response = invoke(request);

        // Then
        assertEquals(200, response.getStatus());
        assertEquals("Received POST /article" + LF + "hello", received().getMessage().getFormattedMessage());
        assertTrue(processed().getMessage().getFormattedMessage().endsWith(LF + "created hello"));
    }

    @Test
    @DisplayName("Check the response of a method logging the body of its requests alone is written whole")
    void checkResponseWrittenWhenRequestBodyLoggedAlone() throws Exception {
        // When: the response goes through the interceptor capturing bodies, which captures none of it
        MockHttpResponse response = invoke(MockHttpRequest.post("/directions/request")
                .contentType(TEXT_PLAIN)
                .content("hello".getBytes(UTF_8)));

        // Then
        assertEquals(200, response.getStatus());
        assertEquals("request hello", response.getContentAsString());
        assertEquals("Received POST /directions/request" + LF + "hello", received().getMessage().getFormattedMessage());
        assertFalse(processed().getMessage().getFormattedMessage().contains(LF));
    }

    @Test
    @DisplayName("Check the request of a method logging the body of its responses alone is read whole")
    void checkRequestReadWhenResponseBodyLoggedAlone() throws Exception {
        // When: the request goes through the interceptor capturing bodies, which captures none of it
        MockHttpResponse response = invoke(MockHttpRequest.post("/directions/response")
                .contentType(TEXT_PLAIN)
                .content("hello".getBytes(UTF_8)));

        // Then
        assertEquals(200, response.getStatus());
        assertEquals("response hello", response.getContentAsString());
        assertNull(listAppender.findFirstMessage("Received"));
        assertTrue(processed().getMessage().getFormattedMessage().endsWith(LF + "response hello"));
    }

    @Test
    @DisplayName("Check the identifier a client sent is the one logged and returned")
    void checkClientRequestIdKept() throws Exception {
        // When
        MockHttpResponse response = invoke(MockHttpRequest.get("/article").header(REQUEST_ID_HEADER, "abc-123"));

        // Then
        assertEquals("abc-123", processed().getContextData().getValue("request-id"));
        assertEquals("abc-123", response.getOutputHeaders().getFirst(REQUEST_ID_HEADER));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/constant", "/constant/thrown"})
    @DisplayName("Check requests answered with the same response each get their own identifier")
    void checkOwnIdentifierReturnedWithSameResponse(String path) throws Exception {
        // Given
        Dispatcher constant = dispatcherWith(LoggedFeatureConfiguration.defaults(), ConstantResource.class);

        for (String requestId : List.of("first", "second")) {
            // When
            MockHttpResponse response = invoke(constant, MockHttpRequest.get(path).header(REQUEST_ID_HEADER, requestId));

            // Then
            assertEquals(List.of(requestId), response.getOutputHeaders().get(REQUEST_ID_HEADER));
        }
    }

    @Test
    @DisplayName("Check a HEAD request is logged once, as itself")
    void checkHeadRequestLogged() throws Exception {
        // When: answered by the GET method of the resource
        MockHttpResponse response = invoke(MockHttpRequest.create("HEAD", "/article"));

        // Then
        assertEquals(200, response.getStatus());
        assertEquals(1, lines("Processed"));
        assertTrue(processed().getMessage().getFormattedMessage().startsWith("Processed HEAD /article with status 200"));
        Map<String, String> left = MDC.getCopyOfContextMap();
        assertTrue(left == null || left.isEmpty(), () -> "Left in MDC: " + left);
    }

    @Test
    @DisplayName("Check a response without entity is logged")
    void checkEmptyResponseLogged() throws Exception {
        // When
        MockHttpResponse response = invoke(MockHttpRequest.delete("/article"));

        // Then
        assertEquals(204, response.getStatus());
        assertEquals("204", processed().getContextData().getValue("response-status"));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({"status, 403", "entity, 404"})
    @DisplayName("Check a response is logged as the client gets it, even when a filter running after this one changes its status or removes its entity")
    void checkResponseChangedByLaterFilterLogged(String change, int status) throws Exception {
        // Given
        dispatcher.getProviderFactory().registerProvider(RefusingFilter.class);

        // When
        MockHttpResponse response = invoke(MockHttpRequest.get("/article").header("X-Refuse", change));

        // Then
        assertEquals(status, response.getStatus());
        assertEquals(1, lines("Processed"));
        LogEvent event = processed();
        String line = event.getMessage().getFormattedMessage();
        assertTrue(line.startsWith("Processed GET /article with status " + status), line);
        assertEquals(Level.WARN.name(), event.getLevel().name());
        assertEquals(String.valueOf(status), event.getContextData().getValue("response-status"));
        Map<String, String> left = MDC.getCopyOfContextMap();
        assertTrue(left == null || left.isEmpty(), () -> "Left in MDC: " + left);
    }

    @Test
    @DisplayName("Check a request rejected by a filter running before this one is still described")
    void checkRequestAbortedBeforeFilterDescribed() throws Exception {
        // When
        MockHttpResponse response = invoke(MockHttpRequest.get("/article").header("X-Reject", "true"));

        // Then
        assertEquals(401, response.getStatus());
        LogEvent event = processed();
        assertEquals(Level.WARN.name(), event.getLevel().name());
        assertEquals("GET", event.getContextData().getValue("request-method"));
        assertEquals("/article", event.getContextData().getValue("request-uri"));
    }

    @ParameterizedTest(name = "rejected: {0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("Check the duration of a request covers the filters running before this one, whether they reject it or not")
    void checkDurationCoversEarlierFilters(boolean rejected) throws Exception {
        // Given
        dispatcher.getProviderFactory().registerProvider(SlowFilter.class);
        MockHttpRequest request = MockHttpRequest.get("/article");
        if (rejected) {
            request.header("X-Reject", "true");
        }

        // When
        MockHttpResponse response = invoke(request);

        // Then
        assertEquals(rejected ? 401 : 200, response.getStatus());
        long duration = Long.parseLong(processed().getContextData().getValue("duration"));
        assertTrue(duration >= 60_000 && duration < 120_000, () -> "Duration: " + duration);
    }

    @Test
    @DisplayName("Check the body logging a generic interface declares applies to the resource implementing it")
    void checkGenericInterfaceConfigurationApplied() throws Exception {
        // When: the container matches create(String), which implements the interface's create(T)
        MockHttpResponse response = invoke(MockHttpRequest.post("/notes")
                .contentType(TEXT_PLAIN)
                .content("hello".getBytes(UTF_8)));

        // Then
        assertEquals(200, response.getStatus());
        assertEquals("Received POST /notes" + LF + "hello", received().getMessage().getFormattedMessage());
    }

    @Test
    @DisplayName("Check a method repeating @LoggedBody without @Logged is logged, the compiler wrapping them in it")
    void checkRepeatedLoggedBodyActivatesLogging() throws Exception {
        // When
        MockHttpResponse response = invoke(MockHttpRequest.post("/drafts")
                .contentType(TEXT_PLAIN)
                .content("hello".getBytes(UTF_8)));

        // Then
        assertEquals(200, response.getStatus());
        assertEquals("Received POST /drafts" + LF + "hello", received().getMessage().getFormattedMessage());
        assertTrue(processed().getMessage().getFormattedMessage().endsWith(LF + "drafted hello"));
    }

    @Test
    @DisplayName("Check a method declaring a single @LoggedBody is logged, as one repeating it is")
    void checkSingleLoggedBodyActivatesLogging() throws Exception {
        // When
        MockHttpResponse response = invoke(MockHttpRequest.post("/single")
                .contentType(TEXT_PLAIN)
                .content("hello".getBytes(UTF_8)));

        // Then
        assertEquals(200, response.getStatus());
        assertEquals("Received POST /single" + LF + "hello", received().getMessage().getFormattedMessage());
        assertTrue(processed().getMessage().getFormattedMessage().endsWith(LF + "single hello"));
    }

    @Test
    @DisplayName("Check the body logging an abstract base resource declares applies to the resource extending it")
    void checkBaseResourceConfigurationApplied() throws Exception {
        // When: the container matches the method overriding the one the base resource declares
        MockHttpResponse response = invoke(MockHttpRequest.post("/concrete")
                .contentType(TEXT_PLAIN)
                .content("hello".getBytes(UTF_8)));

        // Then
        assertEquals(200, response.getStatus());
        assertEquals("Received POST /concrete" + LF + "hello", received().getMessage().getFormattedMessage());
        assertTrue(processed().getMessage().getFormattedMessage().endsWith(LF + "concrete hello"));
    }

    @Test
    @DisplayName("Check a resource declaring a mapping alone is logged, the mapping applied")
    void checkLoggedMappingActivatesLogging() throws Exception {
        // When
        MockHttpResponse response = invoke(MockHttpRequest.get("/mapped").header("X-Tenant", "acme"));

        // Then
        assertEquals(200, response.getStatus());
        assertEquals("acme", processed().getContextData().getValue("tenant"));
    }

    @Test
    @DisplayName("Check a resource carrying no annotation of this library is served without being logged")
    void checkUnannotatedResourceNotLogged() throws Exception {
        // When: the feature configures every resource method
        MockHttpResponse response = invoke(MockHttpRequest.post("/plain")
                .contentType(TEXT_PLAIN)
                .content("hello".getBytes(UTF_8)));

        // Then
        assertEquals(200, response.getStatus());
        assertEquals("plain hello", response.getContentAsString());
        assertNull(listAppender.findFirstMessage("Received"));
        assertNull(listAppender.findFirstMessage("Processed"));
        assertNull(response.getOutputHeaders().getFirst(REQUEST_ID_HEADER));
        Map<String, String> left = MDC.getCopyOfContextMap();
        assertTrue(left == null || left.isEmpty(), () -> "Left in MDC: " + left);
    }

    /**
     * Leaves the entries of a request on this thread: its response is completed there by MdcPropagation, which
     * restores after the context map it saved before, the entries of the request included.
     *
     * @param dispatcher The dispatcher serving the request
     */
    private static void leaveEntriesOnThread(Dispatcher dispatcher) throws Exception {
        MockHttpResponse response = serveAsynchronously(dispatcher, MockHttpRequest.get("/resumed")
                .header(REQUEST_ID_HEADER, "abc-123")
                .header("X-Tenant", "acme"));
        assertEquals(200, response.getStatus());
        assertEquals("abc-123", MDC.get("request-id"));
        assertEquals("acme", MDC.get("header-X-Tenant"));
    }

    @ParameterizedTest(name = "{0} {1} answered with {4}")
    @CsvSource({
            "GET, /plain/mdc, text/plain, , 200",
            "GET, /nowhere, text/plain, , 404",
            "DELETE, /plain, text/plain, , 405",
            "GET, /plain/mdc, image/png, , 406",
            "POST, /plain, text/plain, image/png, 415"
    })
    @DisplayName("Check a request no feature logs is served without what a request logged left on the thread, matching a resource method or not")
    void checkLeftoversSweptBeforeUnloggedRequest(String method, String path, String accept, String contentType, int status) throws Exception {
        // Given
        dispatcher.getProviderFactory().registerProvider(TellingMapper.class);
        leaveEntriesOnThread(dispatcher);

        // When: a request follows on the thread, answered with the context map it is served with
        MockHttpRequest request = MockHttpRequest.create(method, path).accept(accept);
        if (contentType != null) {
            request.contentType(contentType).content("hello".getBytes(UTF_8));
        }
        MockHttpResponse response = invoke(request);

        // Then: served without them
        assertEquals(status, response.getStatus());
        assertTrue(response.getContentAsString().matches("null|\\{}"), response.getContentAsString());
    }

    @Test
    @DisplayName("Check a filter running before the one of the feature sees nothing a request logged left on the thread")
    void checkLeftoversSweptBeforeAuthentication() throws Exception {
        // Given
        dispatcher.getProviderFactory().registerProvider(TellingFilter.class);
        leaveEntriesOnThread(dispatcher);

        // When: an authentication filter answers with the context map it runs with
        MockHttpResponse response = invoke(MockHttpRequest.get("/article").header("X-Tell", "true"));

        // Then
        assertEquals(403, response.getStatus());
        assertTrue(response.getContentAsString().matches("null|\\{}"), response.getContentAsString());
    }

    @Test
    @DisplayName("Check an entry the application puts before the request is matched is kept, even equal to one left on the thread")
    void checkEntryPutBeforeMatchingKept() throws Exception {
        // Given: a request logged with a tenant, which a filter of the application puts itself for the next one
        leaveEntriesOnThread(dispatcher);
        dispatcher.getProviderFactory().registerProvider(TenantFilter.class);

        // When
        MockHttpResponse response = invoke(MockHttpRequest.get("/plain/mdc").header("X-Tenant", "acme"));

        // Then
        assertEquals("{header-X-Tenant=acme}", response.getContentAsString());
    }

    @Test
    @DisplayName("Check the identifier strategy sees the one the application put in MDC, and none of an earlier request")
    void checkRequestIdReadFromMdc() throws Exception {
        // Given
        Dispatcher tracing = dispatcherWith(LoggedFeatureConfiguration.builder()
                .requestId(request -> MDC.get("request-id"))
                .build(), ResumedResource.class);

        // When: a servlet filter puts the one of two requests of the same caller, and a third request has none, each
        // leaving its entries on the thread
        MDC.put("request-id", "abc-123");
        MockHttpResponse first = serveAsynchronously(tracing, MockHttpRequest.get("/resumed"));
        MDC.put("request-id", "abc-123");
        MockHttpResponse second = serveAsynchronously(tracing, MockHttpRequest.get("/resumed"));
        assertEquals("abc-123", MDC.get("request-id"));
        MockHttpResponse third = serveAsynchronously(tracing, MockHttpRequest.get("/resumed"));

        // Then
        assertEquals("abc-123", first.getOutputHeaders().getFirst(REQUEST_ID_HEADER));
        assertEquals("abc-123", second.getOutputHeaders().getFirst(REQUEST_ID_HEADER));
        assertNotEquals("abc-123", third.getOutputHeaders().getFirst(REQUEST_ID_HEADER));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("registrations")
    @DisplayName("Check what a request logged left on the thread is swept however the application registers the feature")
    void checkLeftoversSweptHoweverRegistered(String way, Consumer<ResteasyProviderFactory> registration) throws Exception {
        // Given
        Dispatcher registering = MockDispatcherFactory.createDispatcher();
        registration.accept(registering.getProviderFactory());
        registering.getProviderFactory().registerProvider(TellingMapper.class);
        registering.getRegistry().addPerRequestResource(ResumedResource.class);
        leaveEntriesOnThread(registering);
        assertEquals(1, lines("Processed"));

        // When
        MockHttpResponse response = invoke(registering, MockHttpRequest.get("/nowhere"));

        // Then
        assertEquals(404, response.getStatus());
        assertTrue(response.getContentAsString().matches("null|\\{}"), response.getContentAsString());
    }

    static Stream<Arguments> registrations() {
        return Stream.of(
                registration("class", factory -> factory.registerProvider(LoggedFeature.class)),
                registration("instance", factory -> factory.registerProviderInstance(new LoggedFeature(LoggedFeatureConfiguration.defaults()))),
                registration("feature of the application", factory -> factory.registerProvider(ApplicationFeature.class)),
                registration("subclass repeating its annotations", factory -> factory.registerProvider(AnnotatedFeature.class)));
    }

    private static Arguments registration(String way, Consumer<ResteasyProviderFactory> registration) {
        return Arguments.of(way, registration);
    }

    @Test
    @DisplayName("Check a request is described with the entries of the application, which the annotations of its resource drive")
    void checkApplicationEntriesLogged() throws Exception {
        // Given: an application declaring its configuration, entries of its own included
        Dispatcher describing = MockDispatcherFactory.createDispatcher();
        describing.getProviderFactory().registerProvider(UserLoggingConfiguration.class);
        describing.getProviderFactory().registerProvider(LoggedFeature.class);
        describing.getRegistry().addPerRequestResource(UserResource.class);

        // When
        MockHttpResponse response = invoke(describing, MockHttpRequest.post("/user")
                .header("User-Agent", "JUnit")
                .contentType(TEXT_PLAIN)
                .content("hello".getBytes(UTF_8)));

        // Then: described the way the application asks, with the body its resource logs
        assertEquals(200, response.getStatus());
        assertEquals("Received POST /user" + LF + "hello", received().getMessage().getFormattedMessage());
        assertEquals("Doe", processed().getContextData().getValue("user-id"));
        assertEquals("JUnit", processed().getContextData().getValue("user-agent"));
        assertNotNull(processed().getContextData().getValue("request-identifier"));
        Map<String, String> left = MDC.getCopyOfContextMap();
        assertTrue(left == null || left.isEmpty(), () -> "Left in MDC: " + left);
    }

    @Test
    @DisplayName("Check a path parameter configured as sensitive is masked in every line and in MDC")
    void checkSensitivePathParameterMasked() throws Exception {
        // Given
        Dispatcher configured = dispatcherWith(LoggedFeatureConfiguration.builder()
                .sensitiveParameters((type, name) -> type == PATH && "token".equals(name))
                .build(), ResetResource.class);

        // When
        MockHttpResponse response = invoke(configured, MockHttpRequest.post("/reset/SEC%52ET%20TOKEN/steps/2")
                .contentType(TEXT_PLAIN)
                .content("hello".getBytes(UTF_8)));

        // Then
        assertEquals("reset SECRET TOKEN", response.getContentAsString());
        assertEquals("Received POST /reset/***/steps/2" + LF + "hello", received().getMessage().getFormattedMessage());
        assertTrue(processed().getMessage().getFormattedMessage().startsWith("Processed POST /reset/***/steps/2 with status 200"));
        assertEquals("/reset/***/steps/2", processed().getContextData().getValue("request-uri"));
    }

    @Test
    @DisplayName("Check a request whose query the container fails to read is logged without it, and without the URI the failure quotes")
    void checkUnreadableQueryNotLogged() throws Exception {
        // Given: brackets a browser sends as they are in a path, which RESTEasy only refuses once asked for the query
        Dispatcher serving = dispatcherWith(LoggedFeatureConfiguration.defaults(), FilesResource.class);
        MockHttpRequest request = spy(MockHttpRequest.get("/files"));
        doReturn(new ResteasyUriInfo("http://localhost/files/report[1].pdf?access_token=secret", "")).when(request).getUri();

        // When
        MockHttpResponse response = invoke(serving, request);

        // Then
        assertEquals("file report[1].pdf", response.getContentAsString());
        assertTrue(processed().getMessage().getFormattedMessage().startsWith("Processed GET /files/report[1].pdf with status 200"));
        assertEquals("report[1].pdf", processed().getContextData().getValue("file"));
        assertEquals("FilesResource", processed().getContextData().getValue("resource-class"));
        assertNull(processed().getContextData().getValue("request-parameters"));
        // The failure tells which request it is about
        assertEquals("/files/report[1].pdf", listAppender.findFirstMessage("Unable to read the query").getContextData().getValue("request-uri"));
        listAppender.getMessages().forEach(event -> {
            assertFalse(event.getMessage().getFormattedMessage().contains("secret"));
            assertNull(event.getThrown());
        });
    }

    @Test
    @DisplayName("Check a body the resource reads as a stream is logged once read, and its capture released")
    void checkStreamedBodyLogged() throws Exception {
        // Given: captures counting what reaches them once released
        AtomicLong bytesAfterRelease = new AtomicLong();
        AtomicInteger releases = new AtomicInteger();
        Dispatcher streaming = dispatcherWith(LoggedFeatureConfiguration.builder()
                .bodyCapture(limit -> new ReleaseTrackingCapture(limit, bytesAfterRelease, releases))
                .build(), UploadResource.class);

        // When: the resource method reads its entity once the interceptors are done with it
        MockHttpResponse response = invoke(streaming, MockHttpRequest.post("/upload")
                .contentType(TEXT_PLAIN)
                .content("hello".getBytes(UTF_8)));

        // Then: logged as the resource method read it, from captures all released, which nothing reached after
        assertEquals(200, response.getStatus());
        assertEquals("read 5", response.getContentAsString());
        assertEquals("Received POST /upload" + LF + "hello", received().getMessage().getFormattedMessage());
        assertEquals(2, releases.get());
        assertEquals(0, bytesAfterRelease.get());
    }

    @Test
    @DisplayName("Check a body the resource reads in part as a stream is logged as far as it read it, once answered")
    void checkStreamedBodyReadInPartLogged() throws Exception {
        // When: the resource method reads the first bytes of its entity only, and leaves the stream open
        MockHttpResponse response = invoke(MockHttpRequest.post("/upload/head")
                .contentType(TEXT_PLAIN)
                .content("hello world".getBytes(UTF_8)));

        // Then
        assertEquals(200, response.getStatus());
        assertEquals("head hello", response.getContentAsString());
        assertEquals("Received POST /upload/head" + LF + "hello", received().getMessage().getFormattedMessage());
    }

    @Test
    @DisplayName("Check a body still filtered as another thread answers its request is waited for, and logged")
    void checkBodyFilteredWhileAnsweringLogged() throws Exception {
        // When: its filters only end once the thread answering waits for them
        MockHttpResponse response = answerWhileFiltering(LoggedFeatureContainerTest::waitingFor);

        // Then
        assertEquals("late", response.getContentAsString());
        assertEquals("Received POST /suspended" + LF + "hello", received().getMessage().getFormattedMessage());
        assertEquals("hello", processed().getContextData().getValue("request-body"));
    }

    @Test
    @DisplayName("Check a body whose filters wait for the answer to its request is left out of the logs, and the request answered")
    void checkBodyFilteredUntilAnsweredLeftOut() throws Exception {
        // When: its filters only end once the thread answering is done
        MockHttpResponse response = answerWhileFiltering(answer -> runAsync(answer).join());

        // Then
        assertEquals("late", response.getContentAsString());
        assertEquals("Received POST /suspended", received().getMessage().getFormattedMessage());
        assertNull(processed().getContextData().getValue("request-body"));
        assertEquals(1, lines(WAITING_FAILURE));
    }

    @Test
    @DisplayName("Check an answer interrupted as it waits for the body goes on waiting for it, and is left interrupted")
    void checkInterruptedAnswerWaiting() throws Exception {
        // Given
        CompletableFuture<Boolean> interrupted = new CompletableFuture<>();

        // When: the filters of the body still run a while after the interruption
        MockHttpResponse response = answerWhileFiltering(answer -> {
            Thread answering = waitingFor(() -> {
                answer.run();
                interrupted.complete(Thread.currentThread().isInterrupted());
            });
            answering.interrupt();
            assertDoesNotThrow(() -> answering.join(100));
        });

        // Then
        assertEquals("late", response.getContentAsString());
        assertEquals("Received POST /suspended" + LF + "hello", received().getMessage().getFormattedMessage());
        assertTrue(interrupted.join());
    }

    @Test
    @DisplayName("Check a body is logged without waiting for another thread to release its capture")
    void checkCaptureReleasedWhileAnsweringNotWaitedFor() throws Exception {
        // Given: a capture only released once the request is answered
        SuspendedResource resource = new SuspendedResource();

        // When
        MockHttpResponse response = serveSuspended(resource, limit -> new DelegatingBodyCapture(limit) {
            @Override
            public void close() {
                runAsync(resource::answer).join();
            }
        });

        // Then
        assertEquals("late", response.getContentAsString());
        assertEquals("Received POST /suspended" + LF + "hello", received().getMessage().getFormattedMessage());
        assertEquals(0, lines(WAITING_FAILURE));
    }

    /**
     * Runs the given action in another thread, until that thread waits or is done.
     *
     * @param action The action to run
     * @return The thread running it
     */
    private static Thread waitingFor(Runnable action) {
        Thread thread = new Thread(action);
        thread.start();
        while (thread.isAlive() && thread.getState() != TIMED_WAITING) {
            Thread.onSpinWait();
        }
        return thread;
    }

    /**
     * Serves a request answered while its body is filtered.
     *
     * @param filtering What to do with the action answering the request, which another thread has to run, as the body
     *                  is being filtered
     * @return The response
     */
    private static MockHttpResponse answerWhileFiltering(Consumer<Runnable> filtering) throws Exception {
        SuspendedResource resource = new SuspendedResource();
        return serveSuspended(resource, limit -> new DelegatingBodyCapture(limit) {
            @Override
            public @Nullable String getContent(List<LoggedBodyFilter> filters, @Nullable MediaType mediaType) {
                filtering.accept(resource::answer);
                return super.getContent(filters, mediaType);
            }
        });
    }

    /**
     * Serves a request the given resource leaves to another thread to answer.
     *
     * @param resource The resource serving the request
     * @param captures The creation of the capture of its body, which has that thread answer
     * @return The response
     */
    private static MockHttpResponse serveSuspended(SuspendedResource resource, IntFunction<LoggedBodyCapture> captures) throws Exception {
        Dispatcher suspending = dispatcherWith(LoggedFeatureConfiguration.builder()
                .bodyCapture(captures)
                .build());
        suspending.getRegistry().addSingletonResource(resource);
        return serveAsynchronously(suspending, MockHttpRequest.post("/suspended")
                .contentType(TEXT_PLAIN)
                .content("hello".getBytes(UTF_8)));
    }

    @Test
    @DisplayName("Check the secrets of bodies without a content type are not logged, no filter being able to mask them")
    void checkSecretsOfUntypedBodiesNotLogged() throws Exception {
        // Given: a client sending no content type, to a resource declaring none
        MockHttpRequest request = MockHttpRequest.post("/secrets")
                .content("{\"secret-code\": \"hunter2\"}".getBytes(UTF_8));

        // When
        MockHttpResponse response = invoke(request);

        // Then: dropped, rather than logged as the hexadecimal they are rendered as without a filter
        assertEquals("{\"secret-code\": \"hunter2\"}", response.getContentAsString());
        assertNotNull(listAppender.findFirstMessage(
                "Received POST /secrets" + LF + "[body dropped: its filters cannot read */*, 26 bytes]"));
        assertTrue(processed().getMessage().getFormattedMessage()
                .endsWith(LF + "[body dropped: its filters cannot read application/octet-stream, 26 bytes]"));
    }

    @Test
    @DisplayName("Check a body the resource reads through a reader is logged")
    void checkBodyReadThroughReaderLogged() throws Exception {
        // When
        MockHttpResponse response = invoke(MockHttpRequest.post("/upload/text")
                .contentType(TEXT_PLAIN)
                .content("hello".getBytes(UTF_8)));

        // Then
        assertEquals(200, response.getStatus());
        assertEquals("Received POST /upload/text" + LF + "hello", received().getMessage().getFormattedMessage());
    }

    @ParameterizedTest
    @CsvSource({"source, text/xml", "document, text/xml", "words, text/plain", "tokens, text/plain"})
    @DisplayName("Check a body the resource goes on reading after the provider of its entity is logged whole")
    void checkBodyReadAfterProviderLogged(String path, String mediaType) throws Exception {
        // Given: more than the provider reads by itself
        String body = "word ".repeat(1_000);

        // When
        MockHttpResponse response = invoke(MockHttpRequest.post("/upload/" + path)
                .contentType(mediaType)
                .content(body.getBytes(UTF_8)));

        // Then
        assertEquals("words 1000", response.getContentAsString());
        assertEquals("Received POST /upload/" + path + LF + body, received().getMessage().getFormattedMessage());
    }

    static Stream<Arguments> callbacksFailingWithError() {
        return Stream.of(
                arguments("mdcEntries", LoggedFeatureConfiguration.builder().mdcEntries((request, resource) -> overflow())),
                arguments("requestId", LoggedFeatureConfiguration.builder().requestId(request -> overflow())),
                arguments("sensitiveParameters", LoggedFeatureConfiguration.builder().sensitiveParameters((type, name) -> overflow())),
                arguments("responseLevel", LoggedFeatureConfiguration.builder().responseLevel(status -> overflow())),
                arguments("bodyCapture", LoggedFeatureConfiguration.builder().bodyCapture(limit -> overflow())));
    }

    static <T> T overflow() {
        throw new StackOverflowError();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("callbacksFailingWithError")
    @DisplayName("Check a request is served and logged when a callback of the application fails with an error")
    void checkRequestServedWhenCallbackFailsWithError(String callback, LoggedFeatureConfiguration.Builder configuration) throws Exception {
        // Given
        Dispatcher failing = dispatcherWith(configuration.build(), UploadResource.class);

        // When
        MockHttpResponse response = invoke(failing, MockHttpRequest.post("/upload/text?topic=news")
                .contentType(TEXT_PLAIN)
                .content("hello".getBytes(UTF_8)));

        // Then
        assertEquals("text 104", response.getContentAsString());
        assertNotNull(received());
        assertNotNull(processed());
    }

    @Test
    @DisplayName("Check a request is logged in full and at the level of its status whatever MDC leaves out")
    void checkLinesIndependentOfMdcFields() throws Exception {
        // Given
        Dispatcher bare = dispatcherWith(LoggedFeatureConfiguration.builder()
                .withoutField(REQUEST_METHOD)
                .withoutField(REQUEST_URI)
                .withoutField(RESPONSE_STATUS)
                .withoutField(DURATION)
                .build(), FailingResource.class);

        // When
        MockHttpResponse response = invoke(bare, MockHttpRequest.get("/failing"));

        // Then
        assertEquals(500, response.getStatus());
        LogEvent event = processed();
        assertTrue(event.getMessage().getFormattedMessage().matches("Processed GET /failing with status 500 in \\d+ms"),
                event.getMessage().getFormattedMessage());
        assertEquals(Level.ERROR.name(), event.getLevel().name());
        assertNull(event.getContextData().getValue("response-status"));
    }

    @Test
    @DisplayName("Check a request is logged in full even once the application cleared MDC")
    void checkLinesIndependentOfMdcCleared() throws Exception {
        // When
        MockHttpResponse response = invoke(MockHttpRequest.get("/clearing"));

        // Then
        assertEquals(200, response.getStatus());
        String line = processed().getMessage().getFormattedMessage();
        assertTrue(line.matches("Processed GET /clearing with status 200 in \\d+ms"), line);
    }

    @Test
    @DisplayName("Check the feature a container instantiates is configured the way the application declares")
    void checkConfigurationDeclaredByApplication() throws Exception {
        // Given: an application declaring its configuration, next to a feature it does not instantiate itself
        Dispatcher declaring = MockDispatcherFactory.createDispatcher();
        declaring.getProviderFactory().registerProvider(TraceConfiguration.class);
        declaring.getProviderFactory().registerProvider(LoggedFeature.class);
        declaring.getRegistry().addPerRequestResource(ArticleResource.class);

        // When
        MockHttpResponse response = invoke(declaring, MockHttpRequest.get("/article").header("X-Trace-ID", "abc-123"));

        // Then
        assertEquals(200, response.getStatus());
        assertEquals("abc-123", processed().getContextData().getValue("trace-id"));
        assertEquals("abc-123", response.getOutputHeaders().getFirst("X-Trace-ID"));
        assertNull(response.getOutputHeaders().getFirst(REQUEST_ID_HEADER));
    }

    @Test
    @DisplayName("Check a request is logged with its MDC entries even once the application cleared MDC")
    void checkEntriesLoggedIndependentOfMdcCleared() throws Exception {
        // When
        MockHttpResponse response = invoke(MockHttpRequest.get("/clearing").header(REQUEST_ID_HEADER, "abc-123"));

        // Then: the line completing the request can still be correlated with the other lines of it
        assertEquals(200, response.getStatus());
        LogEvent event = processed();
        assertEquals("abc-123", event.getContextData().getValue("request-id"));
        assertEquals("/clearing", event.getContextData().getValue("request-uri"));
        Map<String, String> left = MDC.getCopyOfContextMap();
        assertTrue(left == null || left.isEmpty(), () -> "Left in MDC: " + left);
    }

    @Test
    @DisplayName("Check the identifier of a request is returned even once the application cleared MDC")
    void checkRequestIdReturnedIndependentOfMdcCleared() throws Exception {
        // When
        MockHttpResponse response = invoke(MockHttpRequest.get("/clearing").header(REQUEST_ID_HEADER, "abc-123"));

        // Then
        assertEquals(200, response.getStatus());
        assertEquals("abc-123", response.getOutputHeaders().getFirst(REQUEST_ID_HEADER));
    }

    @Test
    @DisplayName("Check nothing is left in MDC once a request has been served")
    void checkNothingLeftInMdc() throws Exception {
        // When
        invoke(MockHttpRequest.post("/article").contentType(TEXT_PLAIN).content("hello".getBytes(UTF_8)));
        invoke(MockHttpRequest.get("/article").header("X-Reject", "true"));
        invoke(MockHttpRequest.delete("/article"));

        // Then: the dispatcher runs each request on this very thread, as a pooled server thread would
        Map<String, String> left = MDC.getCopyOfContextMap();
        assertTrue(left == null || left.isEmpty(), () -> "Left in MDC: " + left);
    }

    @Test
    @DisplayName("Check nothing of a request completed within a context restored after is left for the next one")
    void checkNothingLeftByCompletionInRestoredContext() throws Exception {
        // Given: a request whose response MdcPropagation completes on the thread serving it, restoring after the
        // context map it saved before - the entries of the request included
        MockHttpRequest resumed = MockHttpRequest.get("/resumed").header("X-Tenant", "acme");
        MockHttpResponse response = new MockHttpResponse();
        resumed.setAsynchronousContext(new SynchronousExecutionContext((SynchronousDispatcher) dispatcher, resumed, response));
        dispatcher.invoke(resumed, response);
        assertEquals(200, response.getStatus());

        // When
        invoke(MockHttpRequest.get("/article"));

        // Then: neither the next request nor the thread once it is done carries anything of it
        LogEvent next = listAppender.findFirstMessage("Processed GET /article");
        assertNotNull(next, "The next request was not logged");
        assertNull(next.getContextData().getValue("header-X-Tenant"));
        Map<String, String> left = MDC.getCopyOfContextMap();
        assertTrue(left == null || left.isEmpty(), () -> "Left in MDC: " + left);
    }

    @Test
    @DisplayName("Check a response failing to be written is logged once, as failed, whatever the application answers then")
    void checkWriteFailureLoggedOnce() throws Exception {
        // Given: an application answering the failure itself, which goes through the filters as any response does
        Dispatcher answering = dispatcherWith(LoggedFeatureConfiguration.defaults(), BrokenResource.class);
        answering.getProviderFactory().registerProvider(UnavailableMapper.class);

        // When
        MockHttpResponse response = invoke(answering, MockHttpRequest.get("/broken").header(REQUEST_ID_HEADER, "abc-123"));

        // Then
        assertEquals(503, response.getStatus());
        assertEquals("abc-123", response.getOutputHeaders().getFirst(REQUEST_ID_HEADER));
        assertEquals(1, lines("Processed"));
        LogEvent event = processed();
        String line = event.getMessage().getFormattedMessage();
        assertTrue(line.matches("Processed GET /broken with status 500 in \\d+ms, "
                + "writing the response failed: java.lang.IllegalStateException: Not loaded"), line);
        assertEquals(Level.ERROR.name(), event.getLevel().name());
        assertEquals("500", event.getContextData().getValue("response-status"));
        Map<String, String> left = MDC.getCopyOfContextMap();
        assertTrue(left == null || left.isEmpty(), () -> "Left in MDC: " + left);
    }

    @Test
    @DisplayName("Check a range of a file is logged with the status it is answered with, and as no failure")
    void checkFileRangeLogged(@TempDir File directory) throws Exception {
        // Given: a file, a range of which RESTEasy answers by throwing the response to send as the file is written
        File file = new File(directory, "digits.txt");
        Files.writeString(file.toPath(), "0123456789");
        Dispatcher serving = dispatcherWith(LoggedFeatureConfiguration.defaults());
        serving.getRegistry().addSingletonResource(new FileResource(file));

        // When
        MockHttpResponse response = invoke(serving, MockHttpRequest.get("/file").header("Range", "bytes=0-3"));

        // Then
        assertEquals(206, response.getStatus());
        assertEquals("0123", response.getContentAsString());
        assertEquals(1, lines("Processed"));
        LogEvent event = processed();
        String line = event.getMessage().getFormattedMessage();
        assertTrue(line.matches("Processed GET /file with status 206 in \\d+ms"), line);
        assertEquals(Level.INFO.name(), event.getLevel().name());
    }

    @Test
    @DisplayName("Check a method sending events keeps the entries of its request until it is done, but for those of the response")
    void checkEntriesKeptWhileSendingEvents() throws Exception {
        // Given: a method recording the context map it goes on with after each event
        Dispatcher sending = dispatcherWith(LoggedFeatureConfiguration.defaults(), PlainResource.class);
        EventResource resource = new EventResource();
        sending.getRegistry().addSingletonResource(resource);

        // When
        MockHttpResponse response = serveAsynchronously(sending, MockHttpRequest.get("/events")
                .header(REQUEST_ID_HEADER, "abc-123")
                .header("X-Tenant", "acme"));

        // Then: the request is logged with its first event, and the following ones are sent as part of it still
        assertEquals(200, response.getStatus());
        assertEquals("data: first\n\ndata: second", response.getContentAsString().strip());
        assertEquals("abc-123", response.getOutputHeaders().getFirst(REQUEST_ID_HEADER));
        assertEquals(1, lines("Processed"));
        LogEvent event = processed();
        String line = event.getMessage().getFormattedMessage();
        assertTrue(line.matches("Processed GET /events with status 200 in \\d+ms, later events not included"), line);
        assertEquals("200", event.getContextData().getValue("response-status"));
        assertNotNull(event.getContextData().getValue("duration"));
        Map<String, String> entries = Map.of("request-id", "abc-123", "request-method", "GET", "request-uri", "/events",
                "resource-class", "EventResource", "resource-method", "send", "tenant", "acme");
        assertEquals(List.of(entries, entries), resource.contexts);

        // And: nothing of it is left for the next request
        assertTrue(invoke(sending, MockHttpRequest.get("/plain/mdc")).getContentAsString().matches("null|\\{}"));
    }

    @Test
    @DisplayName("Check an error a method answers instead of sending events is logged as any other")
    void checkErrorInsteadOfEventsLogged() throws Exception {
        // Given
        Dispatcher sending = dispatcherWith(LoggedFeatureConfiguration.defaults(), EventResource.class);

        // When
        MockHttpResponse response = serveAsynchronously(sending, MockHttpRequest.get("/events/refused"));

        // Then
        assertEquals(409, response.getStatus());
        String line = processed().getMessage().getFormattedMessage();
        assertTrue(line.matches("Processed GET /events/refused with status 409 in \\d+ms"), line);

        // And: its entries are removed with it, the method being done
        assertNull(MDC.get("request-id"));
    }

    /**
     * Serves a request suspended by its resource method, on this thread.
     */
    private static MockHttpResponse serveAsynchronously(Dispatcher dispatcher, MockHttpRequest request) {
        MockHttpResponse response = new MockHttpResponse();
        request.setAsynchronousContext(new SynchronousExecutionContext((SynchronousDispatcher) dispatcher, request, response));
        dispatcher.invoke(request, response);
        return response;
    }

    LogEvent processed() {
        LogEvent event = listAppender.findFirstMessage("Processed");
        assertNotNull(event, "No Processed line was logged");
        return event;
    }

    LogEvent received() {
        LogEvent event = listAppender.findFirstMessage("Received");
        assertNotNull(event, "No Received line was logged");
        return event;
    }

    long lines(String start) {
        return listAppender.getMessages().stream()
                .filter(event -> event.getMessage().getFormattedMessage().startsWith(start))
                .count();
    }

    @Path("/article")
    @Logged(@LoggedBody(LOG))
    public static class ArticleResource {

        @GET
        @Produces(TEXT_PLAIN)
        public String get() {
            return "article";
        }

        @POST
        @Consumes(TEXT_PLAIN)
        @Produces(TEXT_PLAIN)
        public String create(String article) {
            return "created " + article;
        }

        @DELETE
        public void delete() {
            // Answered with 204 No Content, which has no entity to write
        }

    }

    @Path("/upload")
    @Logged(@LoggedBody(LOG))
    public static class UploadResource {

        @POST
        @Consumes(TEXT_PLAIN)
        @Produces(TEXT_PLAIN)
        public String upload(InputStream upload) throws IOException {
            return "read " + upload.readAllBytes().length;
        }

        @POST
        @Path("/head")
        @Consumes(TEXT_PLAIN)
        @Produces(TEXT_PLAIN)
        public String head(InputStream upload) throws IOException {
            return "head " + new String(upload.readNBytes(5), UTF_8);
        }

        @POST
        @Path("/text")
        @Consumes(TEXT_PLAIN)
        @Produces(TEXT_PLAIN)
        public String text(Reader upload) throws IOException {
            try (upload) {
                return "text " + upload.read();
            }
        }

        @POST
        @Path("/source")
        @Consumes(TEXT_XML)
        @Produces(TEXT_PLAIN)
        public String source(Source upload) {
            return words(new Scanner(((StreamSource) upload).getInputStream(), UTF_8));
        }

        @POST
        @Path("/document")
        @Consumes(TEXT_XML)
        @Produces(TEXT_PLAIN)
        public String document(StreamSource upload) {
            return source(upload);
        }

        @POST
        @Path("/words")
        @Consumes(TEXT_PLAIN)
        @Produces(TEXT_PLAIN)
        public String words(Scanner upload) {
            return "words " + upload.tokens().count();
        }

        @POST
        @Path("/tokens")
        @Consumes(TEXT_PLAIN)
        @Produces(TEXT_PLAIN)
        public String tokens(StreamTokenizer upload) throws IOException {
            int words = 0;
            while (upload.nextToken() != StreamTokenizer.TT_EOF) {
                words++;
            }
            return "words " + words;
        }

    }

    /**
     * Reads its entity by itself, and leaves it to another thread to answer its request.
     */
    @Path("/suspended")
    @Logged(@LoggedBody(value = {LOG, LoggedBody.LogType.MDC}, directions = REQUEST))
    public static class SuspendedResource {

        private volatile AsyncResponse response;

        @POST
        @Consumes(TEXT_PLAIN)
        @Produces(TEXT_PLAIN)
        public void read(InputStream upload, @Suspended AsyncResponse response) throws IOException {
            this.response = response;
            upload.readAllBytes();
        }

        void answer() {
            response.resume("late");
        }

    }

    /**
     * Gives an entity having read its first characters only, as a parser does: Apache CXF for a {@link Source},
     * Jackson for a {@code MappingIterator}. A {@link StreamTokenizer} is given having read none, which is all that
     * tells it from an entity read already.
     */
    @Provider
    @Consumes({TEXT_PLAIN, TEXT_XML})
    public static class ParsingReader implements MessageBodyReader<Object> {

        @Override
        public boolean isReadable(Class<?> type, Type genericType, Annotation[] annotations, MediaType mediaType) {
            return List.of(Scanner.class, StreamSource.class, StreamTokenizer.class).contains(type);
        }

        @Override
        public Object readFrom(Class<Object> type, Type genericType, Annotation[] annotations, MediaType mediaType, MultivaluedMap<String, String> httpHeaders, InputStream entityStream) throws IOException {
            if (type.equals(StreamTokenizer.class)) {
                return new StreamTokenizer(new InputStreamReader(entityStream, UTF_8));
            }
            PushbackInputStream started = new PushbackInputStream(entityStream);
            started.unread(started.read());
            return type.equals(Scanner.class) ? new Scanner(started, UTF_8) : new StreamSource(started);
        }

    }

    @Path("/reset/{token}")
    @Logged(@LoggedBody(value = LOG, directions = REQUEST))
    public static class ResetResource {

        @POST
        @Path("/steps/{step}")
        @Consumes(TEXT_PLAIN)
        @Produces(TEXT_PLAIN)
        public String reset(@PathParam("token") String token, String confirmation) {
            return "reset " + token;
        }

    }

    @Path("/secrets")
    @Logged(@LoggedBody(value = LOG, filters = SensitiveBodyFilter.class))
    public static class SecretResource {

        @POST
        public String create(String secret) {
            return secret;
        }

    }

    /**
     * Logs the body of a single direction, the entity of the other one going through the interceptor capturing
     * bodies all the same.
     */
    @Path("/directions")
    public static class DirectionResource {

        @POST
        @Path("/request")
        @Consumes(TEXT_PLAIN)
        @Produces(TEXT_PLAIN)
        @LoggedBody(value = LOG, directions = REQUEST)
        public String request(String body) {
            return "request " + body;
        }

        @POST
        @Path("/response")
        @Consumes(TEXT_PLAIN)
        @Produces(TEXT_PLAIN)
        @LoggedBody(value = LOG, directions = RESPONSE)
        public String response(String body) {
            return "response " + body;
        }

    }

    /**
     * An API declared once for several types of entity, as a CRUD interface is, with the body logging of the
     * methods its resources implement.
     *
     * @param <T> The type of entity
     */
    public interface CrudApi<T> {

        @POST
        @Consumes(TEXT_PLAIN)
        @Produces(TEXT_PLAIN)
        @Logged(@LoggedBody(LOG))
        String create(T entity);

    }

    @Path("/notes")
    @Logged
    public static class NoteResource implements CrudApi<String> {

        @Override
        public String create(String note) {
            return "created " + note;
        }

    }

    /**
     * Configures its body logging with repeated {@link LoggedBody} alone, which the compiler wraps into the
     * {@link Logged} they are repeatable in.
     */
    @Path("/drafts")
    public static class DraftResource {

        @POST
        @Consumes(TEXT_PLAIN)
        @Produces(TEXT_PLAIN)
        @LoggedBody(value = LOG, directions = REQUEST)
        @LoggedBody(value = LOG, directions = RESPONSE)
        public String create(String draft) {
            return "drafted " + draft;
        }

    }

    /**
     * Resumes its response right away, on the thread serving the request, within the context map MdcPropagation
     * applies - as a stage given to a {@link CompletableFuture} already complete runs.
     */
    @Path("/resumed")
    @Logged
    @LoggedMapping(type = HEADER, auto = true, mdcPrefix = "header-")
    public static class ResumedResource {

        @GET
        @Produces(TEXT_PLAIN)
        public void get(@Suspended AsyncResponse response) {
            CompletableFuture.completedFuture("resumed").thenAccept(MdcPropagation.wrap(response)::resume);
        }

    }

    @Path("/failing")
    @Logged
    public static class FailingResource {

        @GET
        public Response get() {
            return Response.serverError().build();
        }

    }

    /**
     * Answers with an entity failing to be written, as one that cannot be serialized does.
     */
    @Path("/broken")
    @Logged
    public static class BrokenResource {

        @GET
        @Produces(TEXT_PLAIN)
        public StreamingOutput get() {
            return output -> {
                throw new IllegalStateException("Not loaded");
            };
        }

    }

    @Path("/file")
    @Logged
    public static class FileResource {

        final File file;

        FileResource(File file) {
            this.file = file;
        }

        @GET
        @Produces(TEXT_PLAIN)
        public File get() {
            return file;
        }

    }

    @Path("/files/{name}")
    @LoggedMapping(type = QUERY, mdcKey = "version", paramNames = "version")
    @LoggedMapping(type = PATH, mdcKey = "file", paramNames = "name")
    public static class FilesResource {

        @GET
        @Produces(TEXT_PLAIN)
        public String get(@PathParam("name") String name) {
            return "file " + name;
        }

    }

    /**
     * Configures its body logging with a single {@link LoggedBody}, which no {@link Logged} wraps.
     */
    @Path("/single")
    public static class SingleBodyResource {

        @POST
        @Consumes(TEXT_PLAIN)
        @Produces(TEXT_PLAIN)
        @LoggedBody(LOG)
        public String create(String body) {
            return "single " + body;
        }

    }

    /**
     * Declares a mapping alone, and nothing else of this library.
     */
    @Path("/mapped")
    @LoggedMapping(type = HEADER, mdcKey = "tenant", paramNames = "X-Tenant")
    public static class MappedResource {

        @GET
        @Produces(TEXT_PLAIN)
        public String get() {
            return "mapped";
        }

    }

    /**
     * A base resource declaring the body logging of the methods its resources implement, which JAX-RS
     * inherits the annotations of.
     */
    public abstract static class BaseResource {

        @POST
        @Consumes(TEXT_PLAIN)
        @Produces(TEXT_PLAIN)
        @LoggedBody(LOG)
        public abstract String create(String body);

    }

    /**
     * Extends a base resource, and declares nothing of this library of its own.
     */
    @Path("/concrete")
    public static class ConcreteResource extends BaseResource {

        @Override
        public String create(String body) {
            return "concrete " + body;
        }

    }

    /**
     * Carries no annotation of this library.
     */
    @Path("/plain")
    public static class PlainResource {

        @POST
        @Consumes(TEXT_PLAIN)
        @Produces(TEXT_PLAIN)
        public String create(String body) {
            return "plain " + body;
        }

        @GET
        @Path("/mdc")
        @Produces(TEXT_PLAIN)
        public String mdc() {
            return String.valueOf(MDC.getCopyOfContextMap());
        }

    }

    /**
     * Asks the configuration of the application for the user agent with an annotation of its own, the body logging
     * being configured as usual.
     */
    @Path("/user")
    @UserLogged(userAgent = true)
    @LoggedBody(LOG)
    public static class UserResource {

        @POST
        @Consumes(TEXT_PLAIN)
        @Produces(TEXT_PLAIN)
        public String create(String body) {
            return "user " + body;
        }

    }

    /**
     * Answers every request with the same response, returned or thrown.
     */
    @Logged
    @Path("/constant")
    public static class ConstantResource {

        static final Response ACCEPTED = Response.accepted().build();
        static final WebApplicationException GONE = new WebApplicationException(Response.status(410).build());

        @GET
        public Response get() {
            return ACCEPTED;
        }

        @GET
        @Path("/thrown")
        public Response fail() {
            throw GONE;
        }

    }

    /**
     * Sends events, or refuses to.
     */
    @Path("/events")
    @LoggedMapping(type = HEADER, paramNames = "X-Tenant", mdcKey = "tenant")
    public static class EventResource {

        final List<Map<String, String>> contexts = new ArrayList<>();

        @GET
        @Produces(SERVER_SENT_EVENTS)
        public void send(@Context SseEventSink sink, @Context Sse sse) throws IOException {
            for (String data : List.of("first", "second")) {
                sink.send(sse.newEvent(data));
                contexts.add(MDC.getCopyOfContextMap());
            }
            sink.close();
        }

        @GET
        @Path("/refused")
        @Produces(SERVER_SENT_EVENTS)
        public void refuse(@Context SseEventSink sink) {
            throw new WebApplicationException(Response.status(409).type(TEXT_PLAIN).entity("busy").build());
        }

    }

    /**
     * Clears the MDC of the thread serving it, as an application may do with its own entries in mind.
     */
    @Path("/clearing")
    @Logged
    public static class ClearingResource {

        @GET
        @Produces(TEXT_PLAIN)
        public String get() {
            MDC.clear();
            return "cleared";
        }

    }

    /**
     * In-memory capture counting the bytes its sink is given once it was released, and the captures released.
     */
    static final class ReleaseTrackingCapture extends DelegatingBodyCapture {

        final AtomicLong bytesAfterRelease;
        final AtomicInteger releases;
        final AtomicBoolean released = new AtomicBoolean();

        ReleaseTrackingCapture(int limit, AtomicLong bytesAfterRelease, AtomicInteger releases) {
            super(limit);
            this.bytesAfterRelease = bytesAfterRelease;
            this.releases = releases;
        }

        @Override
        public OutputStream getSink() {
            OutputStream sink = super.getSink();
            return new OutputStream() {

                @Override
                public void write(int b) throws IOException {
                    write(new byte[]{(byte) b}, 0, 1);
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    if (released.get()) {
                        bytesAfterRelease.addAndGet(len);
                    }
                    sink.write(b, off, len);
                }

            };
        }

        @Override
        public void close() {
            released.set(true);
            releases.incrementAndGet();
        }

    }

    /**
     * Configuration an application declares, which the features it does not instantiate itself look up.
     */
    @Provider
    public static class TraceConfiguration implements ContextResolver<LoggedFeatureConfiguration> {

        static final LoggedFeatureConfiguration CONFIGURATION = LoggedFeatureConfiguration.builder()
                .fieldName(REQUEST_ID, "trace-id")
                .requestIdHeader("X-Trace-ID")
                .build();

        @Override
        public LoggedFeatureConfiguration getContext(Class<?> type) {
            return CONFIGURATION;
        }

    }

    /**
     * Answers a failure of the application with an entity, written as the one of any other response.
     */
    @Provider
    public static class UnavailableMapper implements ExceptionMapper<IllegalStateException> {

        @Override
        public Response toResponse(IllegalStateException exception) {
            return Response.status(503).type(TEXT_PLAIN).entity("unavailable").build();
        }

    }

    /**
     * Answers a request with the context map its failure is handled with, a line logged there being labelled with.
     */
    @Provider
    public static class TellingMapper implements ExceptionMapper<WebApplicationException> {

        @Override
        public Response toResponse(WebApplicationException exception) {
            return Response.status(exception.getResponse().getStatus())
                    .type(TEXT_PLAIN)
                    .entity(String.valueOf(MDC.getCopyOfContextMap()))
                    .build();
        }

    }

    /**
     * Stands in for an authentication filter as well, answering with the context map it runs with.
     */
    @Priority(Priorities.AUTHENTICATION)
    public static class TellingFilter implements ContainerRequestFilter {

        @Override
        public void filter(ContainerRequestContext requestContext) {
            if (requestContext.getHeaderString("X-Tell") != null) {
                requestContext.abortWith(Response.status(403).type(TEXT_PLAIN).entity(String.valueOf(MDC.getCopyOfContextMap())).build());
            }
        }

    }

    /**
     * Describes a request before it is matched with entries of the application, one named as the entry of a mapping.
     */
    @PreMatching
    @Priority(Integer.MIN_VALUE + 1)
    public static class TenantFilter implements ContainerRequestFilter {

        @Override
        public void filter(ContainerRequestContext requestContext) {
            MDC.put("header-X-Tenant", requestContext.getHeaderString("X-Tenant"));
        }

    }

    /**
     * Feature an application registers the one of this library with, next to other providers of its own.
     */
    public static class ApplicationFeature implements Feature {

        @Override
        public boolean configure(FeatureContext context) {
            context.register(new LoggedFeature());
            return true;
        }

    }

    /**
     * Subclass of the feature declared as the feature is, the annotations of a provider not being inherited.
     */
    @Provider
    @ConstrainedTo(SERVER)
    @PreMatching
    @Priority(Integer.MIN_VALUE)
    public static class AnnotatedFeature extends LoggedFeature {

    }

    /**
     * Stands in for a filter taking a minute before any other, moving back by as much the moment the request started.
     */
    @Priority(1)
    public static class SlowFilter implements ContainerRequestFilter {

        @Override
        public void filter(ContainerRequestContext requestContext) {
            if (requestContext.getProperty(START_PROPERTY) instanceof Long start) {
                requestContext.setProperty(START_PROPERTY, start - MINUTES.toNanos(1));
            }
        }

    }

    /**
     * Stands in for an authorization filter refusing what the resource method answered, once the response filter of
     * this library ran.
     */
    @Priority(Priorities.AUTHORIZATION)
    public static class RefusingFilter implements ContainerResponseFilter {

        @Override
        public void filter(ContainerRequestContext requestContext, ContainerResponseContext responseContext) {
            if ("status".equals(requestContext.getHeaderString("X-Refuse"))) {
                responseContext.setStatus(403);
            } else {
                responseContext.setStatus(404);
                responseContext.setEntity(null);
            }
        }

    }

    /**
     * Stands in for an authentication filter, which runs before the request filter of this library and
     * aborts the request of a caller it rejects.
     */
    @Priority(Priorities.AUTHENTICATION)
    public static class RejectingFilter implements ContainerRequestFilter {

        @Override
        public void filter(ContainerRequestContext requestContext) {
            if (requestContext.getHeaderString("X-Reject") != null) {
                requestContext.abortWith(Response.status(401).build());
            }
        }

    }

}
