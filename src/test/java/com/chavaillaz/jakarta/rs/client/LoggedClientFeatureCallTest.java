package com.chavaillaz.jakarta.rs.client;

import static com.chavaillaz.jakarta.rs.LoggedFeature.REQUEST_ID_HEADER;
import static jakarta.ws.rs.core.HttpHeaders.CONTENT_TYPE;
import static jakarta.ws.rs.core.MediaType.TEXT_PLAIN;
import static java.lang.System.nanoTime;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.apache.commons.lang3.StringUtils.LF;
import static org.apache.commons.lang3.ThreadUtils.sleepQuietly;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.apache.logging.log4j.core.LogEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import com.chavaillaz.jakarta.rs.AbstractFilterTest;

/**
 * Makes real calls through a JAX-RS client - RESTEasy's - to a service listening on the loopback interface, rather
 * than driving the providers of the feature by hand against mocked contexts.
 * <p>
 * What only a client shows is what it makes of the feature registered on it - which providers it registers, and
 * whether it runs each of them once per call - and what actually reaches the service called.
 */
@DisplayName("Client feature on real calls")
class LoggedClientFeatureCallTest extends AbstractFilterTest {

    /**
     * Identifier the service received with the last call, in the header a {@code LoggedFeature} reads it from.
     */
    final AtomicReference<String> receivedRequestId = new AtomicReference<>();

    /**
     * Entity the service received with the last call.
     */
    final AtomicReference<String> receivedEntity = new AtomicReference<>();

    HttpServer service;
    String uri;

    @BeforeEach
    void startService() throws IOException {
        service = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        service.createContext("/article", this::answer);
        service.start();
        uri = "http://localhost:" + service.getAddress().getPort() + "/article";
    }

    @AfterEach
    void stopService() {
        service.stop(0);
    }

    /**
     * Answers a call with the entity it carries, prefixed, recording what the call brought.
     *
     * @param exchange The call to answer
     * @throws IOException if the call cannot be read or answered
     */
    void answer(HttpExchange exchange) throws IOException {
        receivedRequestId.set(exchange.getRequestHeaders().getFirst(REQUEST_ID_HEADER));
        receivedEntity.set(new String(exchange.getRequestBody().readAllBytes(), UTF_8));
        byte[] answer = ("created " + receivedEntity.get()).getBytes(UTF_8);
        exchange.getResponseHeaders().set(CONTENT_TYPE, TEXT_PLAIN);
        exchange.sendResponseHeaders(201, answer.length);
        try (OutputStream body = exchange.getResponseBody()) {
            body.write(answer);
        }
    }

    /**
     * Posts the given entity to the service, through a client the given feature is registered on.
     *
     * @param feature The feature registered on the client
     * @param entity  The entity to post
     * @return The entity the service answered with, as the calling code reads it
     */
    String post(LoggedClientFeature feature, String entity) {
        Client client = ClientBuilder.newBuilder()
                .connectTimeout(5, SECONDS)
                .readTimeout(5, SECONDS)
                .register(feature)
                .build();
        try (Response response = client.target(uri).request().post(Entity.text(entity))) {
            return response.readEntity(String.class);
        } finally {
            client.close();
        }
    }

    /**
     * Gets the events the client feature logged, in the order it logged them.
     *
     * @return The events logged
     */
    List<LogEvent> events() {
        return listAppender.getMessages().stream()
                .filter(event -> event.getLoggerName().equals(LoggedClientFeature.class.getName()))
                .toList();
    }

    /**
     * Gets the lines the client feature logged, in the order it logged them, without the duration of the call.
     *
     * @return The formatted messages of those lines
     */
    List<String> lines() {
        return events().stream()
                .map(event -> event.getMessage().getFormattedMessage().replaceAll(" in \\d+ms$", ""))
                .toList();
    }

    @Test
    @DisplayName("Check a call is logged once, bodies included, and reaches the service with the identifier of the request")
    void checkCallLogged() {
        // Given: a call made for a request, through a client the feature is registered on
        MDC.put("request-id", "abc-123");

        // When
        String answer = post(LoggedClientFeature.builder().logRequestBody().logResponseBody().build(), "hello");

        // Then: every line once, the client running each provider the feature registers once per call
        assertEquals("created hello", answer);
        assertEquals("hello", receivedEntity.get());
        assertEquals("abc-123", receivedRequestId.get());
        assertEquals(List.of(
                "Calling POST " + uri,
                "Request body POST " + uri + LF + "hello",
                "Called POST " + uri + " with status 201",
                "Response body POST " + uri + LF + "created hello"), lines());
    }

    @Test
    @DisplayName("Check a call logging no body sends and receives its entities whole, under the identifier it is given")
    void checkCallWithoutBodiesLogged() {
        // When: a call made outside of a request, by a scheduled task for instance
        String answer = post(LoggedClientFeature.builder().build(), "hello");

        // Then: the identifier the service received is the one every line carries
        assertEquals("created hello", answer);
        assertEquals("hello", receivedEntity.get());
        assertDoesNotThrow(() -> UUID.fromString(receivedRequestId.get()));
        assertEquals(List.of("Calling POST " + uri, "Called POST " + uri + " with status 201"), lines());
        events().forEach(event -> assertEquals(receivedRequestId.get(), event.getContextData().getValue("request-id")));
    }

    @Test
    @DisplayName("Check the duration logged covers the time the service took to answer")
    void checkDurationLogged() {
        // Given
        service.removeContext("/article");
        service.createContext("/article", exchange -> {
            sleepQuietly(Duration.ofMillis(200));
            answer(exchange);
        });

        // When
        long start = nanoTime();
        post(LoggedClientFeature.builder().build(), "hello");
        long elapsed = NANOSECONDS.toMillis(nanoTime() - start);

        // Then
        String line = listAppender.findFirstMessage("Called").getMessage().getFormattedMessage();
        long duration = Long.parseLong(line.replaceFirst(".* in (\\d+)ms$", "$1"));
        assertTrue(duration >= 200 && duration <= elapsed, () -> line + ", measured " + elapsed + "ms");
    }

}
