package com.chavaillaz.jakarta.rs;

import static com.chavaillaz.jakarta.rs.LoggedBody.LogType.LOG;
import static com.chavaillaz.jakarta.rs.LoggedFeature.log;
import static com.chavaillaz.jakarta.rs.LoggedField.DURATION;
import static com.chavaillaz.jakarta.rs.LoggedField.REQUEST_BODY;
import static com.chavaillaz.jakarta.rs.LoggedField.REQUEST_ID;
import static com.chavaillaz.jakarta.rs.LoggedField.RESPONSE_BODY;
import static com.chavaillaz.jakarta.rs.LoggedField.RESPONSE_STATUS;
import static com.chavaillaz.jakarta.rs.internal.Sanitizer.sanitize;
import static jakarta.ws.rs.HttpMethod.DELETE;
import static jakarta.ws.rs.HttpMethod.GET;
import static jakarta.ws.rs.HttpMethod.HEAD;
import static jakarta.ws.rs.HttpMethod.OPTIONS;
import static jakarta.ws.rs.RuntimeType.SERVER;
import static jakarta.ws.rs.core.HttpHeaders.CONTENT_LENGTH;
import static jakarta.ws.rs.core.HttpHeaders.CONTENT_TYPE;
import static java.lang.String.valueOf;
import static java.util.Objects.requireNonNullElse;
import static org.apache.commons.lang3.StringUtils.EMPTY;
import static org.apache.commons.lang3.StringUtils.abbreviate;
import static org.apache.commons.lang3.StringUtils.isNotBlank;

import jakarta.annotation.Priority;
import jakarta.ws.rs.ConstrainedTo;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.ext.InterceptorContext;
import jakarta.ws.rs.ext.Providers;
import jakarta.ws.rs.ext.ReaderInterceptor;
import jakarta.ws.rs.ext.ReaderInterceptorContext;
import jakarta.ws.rs.ext.WriterInterceptor;
import jakarta.ws.rs.ext.WriterInterceptorContext;
import jakarta.ws.rs.sse.SseEventSink;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jspecify.annotations.Nullable;

import com.chavaillaz.jakarta.rs.LoggedBody.LogType;
import com.chavaillaz.jakarta.rs.LoggedFeature.Setup;
import com.chavaillaz.jakarta.rs.LoggedMapping.MappingType;
import com.chavaillaz.jakarta.rs.MethodResolver.MethodConfiguration;
import com.chavaillaz.jakarta.rs.internal.LoggedBodyConfiguration;
import com.chavaillaz.jakarta.rs.internal.LoggingGuard;

/**
 * Logs the requests of one resource method, for the {@link LoggedFeature} that registered it, as the
 * configuration it resolved for the method says.
 * <p>
 * The request filter starts a request - describes it in MDC, and logs it as received right away when its
 * headers announce no body. The reader interceptor logs it as received with its body once read. The response
 * filter describes the response, and completes the request when there is no entity to write, the writer
 * interceptor completing it once written otherwise: completing a request logs it as processed and removes its
 * MDC entries. In between, the {@link LastResponseFilter} takes what the filters running later changed. A request
 * aborted by a filter running earlier, as an authentication filter does, reaches the response filters alone, the
 * first of which starts it then.
 * <p>
 * Nothing done here fails a request, every failure being reported instead, and the requests another feature
 * logs are left to it (see {@link RequestState}).
 */
@ConstrainedTo(SERVER)
final class MethodFilter implements ContainerRequestFilter, ContainerResponseFilter, ReaderInterceptor, WriterInterceptor {

    /**
     * Maximum length of the failure logged for a response that could not be written, as the message of an exception
     * can be large: the one Jackson throws for a cyclic entity lists up to a thousand references.
     */
    private static final int FAILURE_MAX_LENGTH = 1_000;

    /**
     * HTTP methods whose requests have no body as a rule, see {@link #announcesBody(ContainerRequestContext)}.
     */
    private static final Set<String> WITHOUT_BODY = Set.of(GET, HEAD, DELETE, OPTIONS);

    private final LoggedFeature feature;
    private final MethodConfiguration method;

    /**
     * Whether the resource method sends events, which its {@link SseEventSink} parameter tells: the first of them
     * completes the request, while the method runs on.
     */
    private final boolean sendsEvents;

    /**
     * Provides the context resolvers the feature looks its configuration up with, when the runtime injects them
     * here rather than into the feature.
     */
    @Context
    @Nullable Providers providers;

    /**
     * Creates the filter logging the requests of a resource method.
     *
     * @param feature The feature registering the filter
     * @param method  The configuration of the resource method
     */
    MethodFilter(LoggedFeature feature, MethodConfiguration method) {
        this.feature = feature;
        this.method = method;
        Method resourceMethod = method.resource().getResourceMethod();
        this.sendsEvents = resourceMethod != null && List.of(resourceMethod.getParameterTypes()).contains(SseEventSink.class);
    }

    /**
     * Gets the configuration of the resource method this filter logs the requests of.
     *
     * @return The configuration of the resource method
     */
    MethodConfiguration getMethod() {
        return method;
    }

    /**
     * Indicates whether this filter captures a body, in which case it needs a {@link BodyInterceptor}.
     *
     * @return {@code true} if a body is captured, {@code false} otherwise
     */
    boolean capturesBodies() {
        return method.capturesBodies();
    }

    /**
     * Runs the given logging action, reporting and swallowing anything it throws, so logging a request is
     * never the reason it fails.
     *
     * @param action The logging action to run
     */
    private static void safely(Runnable action) {
        LoggingGuard.safely(log, "Unable to log the request or response, the exchange itself is left unaffected", action);
    }

    /**
     * {@inheritDoc}
     * <p>
     * Starts the request, unless the filter of another feature did.
     */
    @Override
    public void filter(ContainerRequestContext requestContext) {
        safely(() -> {
            if (RequestState.find(requestContext) == null) {
                start(requestContext);
            }
        });
    }

    /**
     * Starts the given request: attaches its state, puts the MDC entries describing it - those of the
     * application included (see {@link LoggedFeatureConfiguration.Builder#mdcEntries}) - and logs it as received
     * right away when its headers announce no body.
     *
     * @param requestContext The context of the request received
     */
    private void start(ContainerRequestContext requestContext) {
        Setup setup = feature.getSetup(providers);
        // Records this filter as the one logging the request
        RequestState state = RequestState.attach(requestContext, this, setup);
        // The strategy may read the identifier from what the application put in MDC: asked before the entries of the
        // request replace it, and once those of an earlier one are gone
        RequestMdc.sweep();
        // One failing costs the request its identifier, generated instead
        String requestId = LoggingGuard.safely(log, "Unable to get the identifier of the request, a random one is used instead",
                () -> setup.configuration().requestIdOf(requestContext), null);
        // From here on, the entries this thread carries are this request's
        setup.mdc().start(state);

        putMdcFromRequest(setup, state, requestId, requestContext);
        setup.mappingApplier().apply(method.mappings(), type -> parameters(requestContext, type), setup.mdc()::put);
        LoggingGuard.safely(log, "Unable to describe the request as the application asks, its own entries are left out",
                () -> setup.configuration().mdcEntriesOf(requestContext, method.resource())
                        .forEach((key, value) -> setup.mdc().put(key, sanitize(value))));

        // Without a body, aroundReadFrom may never be called
        if (method.requestBody().logs(LOG) && !announcesBody(requestContext)) {
            logRequest(state, EMPTY);
        }
    }

    /**
     * Indicates whether the headers of the given request announce a body. The runtime is not asked for an entity, as
     * it may have to wait for the body to tell: Jersey reads its first byte, and Apache CXF stores the whole of it.
     * <p>
     * HTTP/2 lets a client send a body without a length. Its content type announces it then, but for the methods
     * having none as a rule, as many clients give a content type to every request they send.
     *
     * @param requestContext The context of the request received
     * @return {@code true} if the request announces a body, {@code false} otherwise
     */
    private static boolean announcesBody(ContainerRequestContext requestContext) {
        String length = requestContext.getHeaderString(CONTENT_LENGTH);
        if (length != null) {
            return !"0".equals(length);
        }
        return requestContext.getHeaderString("Transfer-Encoding") != null
                || (requestContext.getHeaderString(CONTENT_TYPE) != null && !WITHOUT_BODY.contains(requestContext.getMethod()));
    }

    /**
     * Puts the MDC entries describing the request and the resource method matched for it (see
     * {@link RequestDescriber}), and keeps on its state what the lines logging it show.
     *
     * @param setup          What the feature works with
     * @param state          The state of the request received
     * @param requestId      The identifier obtained for the request, {@code null} if there is none
     * @param requestContext The context of the request received
     */
    private void putMdcFromRequest(Setup setup, RequestState state, @Nullable String requestId, ContainerRequestContext requestContext) {
        setup.describer().describe(requestContext, method.resource(), requestId, () -> queryParametersOf(requestContext), (field, value) -> {
            state.describe(field, value);
            setup.mdc().put(field, value);
        });
    }

    /**
     * Gets the query parameters of the given request, none if the container fails to read them: RESTEasy parses the
     * whole URI first, and refuses the brackets browsers send as they are in a path ({@code /files/report[1].pdf}).
     *
     * @param requestContext The context of the request received
     * @return The query parameters of the request, by name
     */
    private static Map<String, List<String>> queryParametersOf(ContainerRequestContext requestContext) {
        try {
            return requestContext.getUriInfo().getQueryParameters();
        } catch (RuntimeException e) {
            // Without its message, which quotes the URI along with the credentials it carries
            log.error("Unable to read the query parameters of the request, they are left out of the logs ({})", e.getClass().getName());
            return Map.of();
        }
    }

    /**
     * Gets the parameters of the given request a mapping of the given type reads.
     *
     * @param requestContext The context of the request received
     * @param type           The type of parameter to read
     * @return The parameters of that type, by name
     */
    private static Map<String, List<String>> parameters(ContainerRequestContext requestContext, MappingType type) {
        return switch (type) {
            case PATH -> requestContext.getUriInfo().getPathParameters();
            case QUERY -> queryParametersOf(requestContext);
            case HEADER -> requestContext.getHeaders();
        };
    }

    /**
     * Gets the state of the request carried by the given context, if this filter logs it.
     *
     * @param context The context of the entity being read or written
     * @return The state of the request, {@code null} if another filter logs it, or none
     */
    @Nullable RequestState handledState(InterceptorContext context) {
        RequestState state = RequestState.find(context);
        return state != null && state.getFilter() == this ? state : null;
    }

    /**
     * Indicates whether the lines of the feature are enabled, bodies being neither captured nor filtered for
     * lines that are not. It checks {@code INFO}, the lowest level they are written at, as the level of a request
     * depends on a status unknown until it is answered.
     *
     * @return {@code true} if the lines of the feature are enabled, {@code false} otherwise
     */
    private static boolean isLoggingEnabled() {
        return log.isInfoEnabled();
    }

    /**
     * {@inheritDoc}
     * <p>
     * Logs the request as received with its body once read, even when reading it failed. A body the resource
     * method reads by itself, or never reads, is logged by the response filter instead.
     */
    @Override
    public @Nullable Object aroundReadFrom(ReaderInterceptorContext context) throws IOException, WebApplicationException {
        try {
            return context.proceed();
        } finally {
            safely(() -> {
                RequestState state = handledState(context);
                String body = state == null ? null : state.getRequestBody();
                if (state != null && body != null && method.requestBody().logs(LOG)) {
                    logRequest(state, body);
                }
            });
        }
    }

    /**
     * Captures the request body while the entity is read, for {@link #aroundReadFrom} to log. A body the
     * resource method reads by itself is handed over once its stream ends, or once the request is answered
     * (see {@link RequestState#endStreamedRequestBody()}).
     *
     * @param context The context of the entity being read
     * @param state   The state of the request
     * @return The entity read
     * @throws IOException             if an IO error arises while reading the entity
     * @throws WebApplicationException if the entity cannot be read
     */
    @Nullable Object captureRequestBody(ReaderInterceptorContext context, RequestState state) throws IOException, WebApplicationException {
        return state.getSetup().bodyCapturer().read(context, captureConfiguration(state, method.requestBody()),
                state::setRequestBody, (entity, handOver) -> state.setStreamedRequestBody(handOver));
    }

    /**
     * Gets the configuration a body about to be read or written is captured with.
     *
     * @param state         The state of the request
     * @param configuration The body logging configuration of the direction
     * @return The configuration, {@link LoggedBodyConfiguration#NONE} when nothing is captured
     */
    private static LoggedBodyConfiguration captureConfiguration(RequestState state, LoggedBodyConfiguration configuration) {
        // A request already completed has been logged, so what is written from now on - the later parts of a
        // chunked or event stream response - could never be
        return isLoggingEnabled() && !state.isCompleted() ? configuration : LoggedBodyConfiguration.NONE;
    }

    /**
     * Logs the request as received, unless the line would repeat one logged already (see
     * {@link RequestState#markRequestLogged(boolean)}), as an entity read twice reaches this twice.
     *
     * @param state       The state of the request, described already
     * @param requestBody The request body to log, blank if none
     */
    private static void logRequest(RequestState state, String requestBody) {
        if (state.markRequestLogged(isNotBlank(requestBody))) {
            state.getSetup().exchangeLogger().received(state.getMethod(), state.getUri(), requestBody);
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * Describes the response, and completes the request when it has no entity to write. Nothing done here fails
     * the response: the resource method has served the request, and a 500 would invite the client to repeat it.
     */
    @Override
    public void filter(ContainerRequestContext requestContext, ContainerResponseContext responseContext) {
        safely(() -> {
            RequestState state = startedState(requestContext);
            if (state != null) {
                state.getSetup().mdc().onBehalfOf(state, () -> describeResponse(state, requestContext, responseContext));
            }
        });
    }

    /**
     * Gets the state of the given request if this filter logs it, starting the request first when no request
     * filter did: a filter running earlier aborted it, which skips the remaining request filters but not the
     * response filters.
     *
     * @param requestContext The context of the request received
     * @return The state of the request, {@code null} if another filter logs it, or starting it failed
     */
    private @Nullable RequestState startedState(ContainerRequestContext requestContext) {
        RequestState state = RequestState.find(requestContext);
        if (state == null) {
            safely(() -> start(requestContext));
            state = RequestState.find(requestContext);
        }
        return state != null && state.getFilter() == this ? state : null;
    }

    /**
     * Takes the status of the response, returns the request identifier to the caller, and completes the request
     * when no entity is written: the response has none, or answers a HEAD request.
     *
     * @param state           The state of the request answered
     * @param requestContext  The context of the request answered
     * @param responseContext The context of the response to send
     */
    private void describeResponse(RequestState state, ContainerRequestContext requestContext, ContainerResponseContext responseContext) {
        Setup setup = state.getSetup();
        try {
            // First, for the request to be logged with its status whatever fails below. Not put in MDC yet: a filter
            // running later may change it from another thread, which would leave this one with the former status
            state.setStatus(responseContext.getStatus());

            // A request whose resource method read its body by itself, or never read it, is logged now, with
            // as much of its body as the method read
            state.endStreamedRequestBody();
            if (method.requestBody().logs(LOG)) {
                logRequest(state, requireNonNullElse(state.getRequestBody(), EMPTY));
            }

            setup.exchangeLogger().returnRequestId(responseContext.getHeaders(), setup.mdc().getRecorded(state, REQUEST_ID));
        } finally {
            // Without an entity to write, aroundWriteTo is never called: the request is completed here whatever
            // happened above, as completing it removes its MDC entries. A HEAD request is answered with the entity
            // of its GET method, which Quarkus never writes
            if (!responseContext.hasEntity() || HEAD.equals(requestContext.getMethod())) {
                logResponse(state, EMPTY);
            }
        }
    }

    /**
     * Takes the status the response filters running after this one left, which describes the lines logged while the
     * entity is written as well, and completes the request if they removed the entity, as {@link #aroundWriteTo} is
     * not called then.
     *
     * @param state           The state of the request answered, its response described already
     * @param responseContext The context of the response to send, as all the filters left it
     */
    private void updateResponse(RequestState state, ContainerResponseContext responseContext) {
        state.setStatus(responseContext.getStatus());
        state.getSetup().mdc().put(RESPONSE_STATUS, valueOf(state.getStatus()));
        if (!responseContext.hasEntity()) {
            logResponse(state, EMPTY);
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * Completes the request once its entity is written, or failed to be, so it is logged either way and its MDC
     * entries do not stay on a pooled thread. The failure goes on to the runtime, which may answer it through the
     * filters again: the request, completed already, stays logged as it was.
     */
    @Override
    public void aroundWriteTo(WriterInterceptorContext context) throws IOException, WebApplicationException {
        try {
            context.proceed();
        } catch (Throwable e) {
            safely(() -> describeFailure(context, e));
            throw e;
        } finally {
            safely(() -> {
                RequestState state = handledState(context);
                if (state != null) {
                    state.getSetup().mdc().onBehalfOf(state, () -> logResponseWithBody(state));
                }
            });
        }
    }

    /**
     * Describes a response that failed to be written: the request is logged with the failure, and with the status
     * it is answered with by default - the one a {@link WebApplicationException} carries, {@code 500} otherwise -
     * rather than the one the resource method chose. What the client gets is not known here: an error response, to
     * which an {@code ExceptionMapper} may give another status, or a response cut short once part of it was sent.
     *
     * @param context The context of the entity being written
     * @param failure What writing it failed with
     */
    private void describeFailure(WriterInterceptorContext context, Throwable failure) {
        RequestState state = handledState(context);
        if (state == null || state.isCompleted()) {
            return;
        }
        // An exception that went through Java serialization, thrown over RMI for instance, comes without its response
        int status = failure instanceof WebApplicationException e && e.getResponse() != null ? e.getResponse().getStatus() : 500;
        state.setStatus(status);
        // Nothing failed below 400: the exception carries the response to send, as RESTEasy answers a range of a file
        if (status >= 400) {
            state.setFailure(abbreviate(sanitize(failure.toString()), FAILURE_MAX_LENGTH));
        }
    }

    /**
     * Completes the request once its entity is written, with the response body if it was captured.
     * <p>
     * An entity written in parts - a chunked or event stream response - goes through the writer interceptors
     * once per part, and only the first completes the request: a later one putting its body in MDC would leave
     * it there, with no completion left to remove it.
     *
     * @param state The state of the request answered
     */
    private void logResponseWithBody(RequestState state) {
        if (state.isCompleted()) {
            return;
        }
        try {
            String body = state.getResponseBody();
            if (method.responseBody().logs(LogType.MDC)) {
                state.getSetup().mdc().put(RESPONSE_BODY, body);
            }
            logResponse(state, method.responseBody().logs(LOG) ? requireNonNullElse(body, EMPTY) : EMPTY);
        } catch (RuntimeException e) {
            // Completing the request is what removes its MDC entries, so it must happen all the same
            logResponse(state, EMPTY);
            throw e;
        }
    }

    /**
     * Captures the response body while the entity is written, for {@link #aroundWriteTo} to log.
     *
     * @param context The context of the entity being written
     * @param state   The state of the request
     * @throws IOException             if an IO error arises while writing the entity
     * @throws WebApplicationException if the entity cannot be written
     */
    void captureResponseBody(WriterInterceptorContext context, RequestState state) throws IOException, WebApplicationException {
        state.getSetup().bodyCapturer().write(context, captureConfiguration(state, method.responseBody()), state::setResponseBody);
    }

    /**
     * Completes the request: logs it as processed, removes its MDC entries and releases its bodies. The single
     * completion point of a request, idempotent, so the callbacks reaching it log the request once, and
     * unconditional, so its MDC entries are removed whatever else applies to it. The duration is measured here,
     * and covers writing the entity.
     * <p>
     * A resource method sending events runs on after that, the first of them completing its request, if Apache CXF
     * did not even before it ran the method: the line tells that it does not cover the following ones, and the
     * entries describing the request stay for whatever the method logs, until the next request on the thread sweeps
     * them.
     *
     * @param state        The state of the request, its response described already
     * @param responseBody The response body to log, blank if none
     */
    void logResponse(RequestState state, String responseBody) {
        if (!state.markCompleted()) {
            return;
        }
        Setup setup = state.getSetup();
        try {
            long duration = state.getElapsedMillis();
            setup.mdc().put(RESPONSE_STATUS, valueOf(state.getStatus()));
            setup.mdc().put(DURATION, valueOf(duration));
            // Handed over when the response was described, unless that never happened
            state.endStreamedRequestBody();
            if (method.requestBody().logs(LogType.MDC)) {
                setup.mdc().put(REQUEST_BODY, state.getRequestBody());
            }
            // Any other status is the one of a response without events, or of the failure to write the first one
            boolean eventsFollow = sendsEvents && state.getStatus() == 200;
            setup.exchangeLogger().processed(state.getMethod(), state.getUri(), state.getStatus(), duration, eventsFollow, state.getFailure(), responseBody);
        } finally {
            // A method sending events runs on, unless it answered an error instead of them
            if (sendsEvents && (state.getStatus() < 400 || state.getFailure() != null)) {
                setup.mdc().cleanupResponse(state);
            } else {
                setup.mdc().cleanup(state);
            }
            state.releaseBodies();
        }
    }

    /**
     * Takes the responses of the requests a {@link MethodFilter} logs as the client gets them, after every other
     * response filter: one of the application running later than that filter may change the status, or remove the
     * entity.
     * <p>
     * A request answered without an entity to begin with is completed by then. Were it to wait for this filter, one
     * failing in between would cost it its line: most runtimes run none of the filters of the method again then.
     */
    @ConstrainedTo(SERVER)
    @Priority(Integer.MIN_VALUE)
    static final class LastResponseFilter implements ContainerResponseFilter {

        private final MethodFilter filter;

        /**
         * Creates the filter taking the responses of the requests the given filter logs.
         *
         * @param filter The filter the responses are taken for
         */
        LastResponseFilter(MethodFilter filter) {
            this.filter = filter;
        }

        @Override
        public void filter(ContainerRequestContext requestContext, ContainerResponseContext responseContext) {
            safely(() -> {
                RequestState state = RequestState.find(requestContext);
                if (state != null && state.getFilter() == filter && !state.isCompleted()) {
                    state.getSetup().mdc().onBehalfOf(state, () -> filter.updateResponse(state, responseContext));
                }
            });
        }

    }

    /**
     * Captures the bodies of the requests a {@link MethodFilter} logs, from after any entity coder
     * ({@link Priorities#ENTITY_CODER}): at the priority of the filter, which runs it before the coder, the body
     * of a {@code Content-Encoding: gzip} request would be captured compressed.
     */
    @ConstrainedTo(SERVER)
    static final class BodyInterceptor implements ReaderInterceptor, WriterInterceptor {

        private final MethodFilter filter;

        /**
         * Creates the interceptor capturing the bodies of the requests the given filter logs.
         *
         * @param filter The filter the bodies are captured for
         */
        BodyInterceptor(MethodFilter filter) {
            this.filter = filter;
        }

        @Override
        public @Nullable Object aroundReadFrom(ReaderInterceptorContext context) throws IOException, WebApplicationException {
            RequestState state = filter.handledState(context);
            return state == null ? context.proceed() : filter.captureRequestBody(context, state);
        }

        @Override
        public void aroundWriteTo(WriterInterceptorContext context) throws IOException, WebApplicationException {
            RequestState state = filter.handledState(context);
            if (state == null) {
                context.proceed();
            } else {
                filter.captureResponseBody(context, state);
            }
        }

    }

}
