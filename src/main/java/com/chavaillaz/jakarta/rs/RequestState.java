package com.chavaillaz.jakarta.rs;

import static java.lang.System.nanoTime;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.ext.InterceptorContext;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.jspecify.annotations.Nullable;
import org.slf4j.MDC;

import com.chavaillaz.jakarta.rs.LoggedFeature.Setup;

/**
 * Everything a {@link MethodFilter} remembers about one request while it is being processed.
 * <p>
 * A provider is shared by every concurrent request, so what it carries from one callback to the next lives on
 * the request, in its property map, under a single property. Every callback reaches it through the context it
 * is handed - a filter's request context or an interceptor's context, which share that map - rather than
 * through an injected {@code @Context ContainerRequestContext}, which the JAX-RS contract does not provide
 * for, and RESTEasy refuses.
 * <p>
 * It records the filter logging the request, the first to start it: the filters another feature registered on
 * the same resource method leave the request alone.
 * <p>
 * A request can start on one thread and complete on another (a {@code @Suspended} response resumed from a
 * worker, a reactive resource method), so the flags are atomic and the mutable fields volatile.
 *
 * @see #attach(ContainerRequestContext, MethodFilter, Setup)
 */
final class RequestState {

    /**
     * Name of the single container property this state is stored under, qualified with the class name, as the
     * property map is shared with the container, the application and every other provider.
     */
    private static final String PROPERTY = RequestState.class.getName();

    /**
     * Name of the container property the moment a request started is recorded under, as a request only gets its state
     * after the authentication and authorization filters, from the {@link MethodFilter} of the resource method matched.
     */
    static final String START_PROPERTY = PROPERTY + ".start";

    /**
     * Filter logging this request, the only one to.
     */
    private final MethodFilter filter;

    /**
     * What the feature works with for this request, from its start to its end: another request may get another one
     * in the meantime, the configuration of the application being looked up again after a failure.
     */
    private final Setup setup;

    /**
     * Moment the request started, by {@link System#nanoTime()}, read back once it completes to report how long it
     * took.
     */
    private final long startTime;

    /**
     * Every {@link MDC} entry put for this request (see {@link RequestMdc}), for a thread completing it to be
     * lent them, and for them to be removed once it is done. Bound to the thread carrying the request, it holds
     * nothing but strings, which cannot pin the class loader of the application, and is concurrent, as threads
     * other than the one carrying the request read it.
     */
    private final Map<String, String> mdcEntries = new ConcurrentHashMap<>();

    /**
     * What the context map held as this request started, put by what runs before, such as a servlet filter: it
     * describes the request as well, wherever a thread completing it holds the same.
     */
    private final AtomicReference<Map<String, String>> initialContext = new AtomicReference<>(Map.of());

    /**
     * Whether the {@code "Received ..."} line has already been logged for this request: by the request filter
     * for a request whose headers announce no body, by the reader interceptor once the entity is read, and
     * otherwise - for a resource method that never reads it - by the response filter, which this tells whether the
     * line is due.
     */
    private final AtomicBoolean requestLogged = new AtomicBoolean();

    /**
     * Whether the {@code "Received ..."} line has already been logged with the request body, which a line
     * logged without it does not prevent: an entity read twice, by a filter then by the resource method, reaches
     * the interceptors twice, and only a body logged already makes a line a repetition.
     */
    private final AtomicBoolean requestBodyLogged = new AtomicBoolean();

    /**
     * Whether the request has already been completed, guarding
     * {@link MethodFilter#logResponse(RequestState, String)} against running more than once: whichever of
     * the response filters and the writer interceptor gets there first completes it.
     */
    private final AtomicBoolean completed = new AtomicBoolean();

    /**
     * Method of the request as it is logged, kept for the lines logging it rather than read back from MDC,
     * which may not carry it (see {@link LoggedFeatureConfiguration.Builder#withoutField(LoggedField)}), and
     * which the application may have cleared in the meantime.
     */
    private volatile @Nullable String method;

    /**
     * URI of the request as it is logged, kept for the same reason as {@link #method}.
     */
    private volatile @Nullable String uri;

    /**
     * Status the request was answered with, kept for the same reason as {@link #method}, and {@code 0} until
     * its response is described. Another one replaces it if a later filter changes it, or if writing the response
     * fails.
     */
    private volatile int status;

    /**
     * What writing the response failed with, as it is logged, {@code null} unless it did.
     */
    private volatile @Nullable String failure;

    /**
     * Request body as captured and filtered, waiting for the callback that logs it.
     */
    private volatile @Nullable String requestBody;

    /**
     * Response body as captured and filtered, waiting for the callback that logs it.
     */
    private volatile @Nullable String responseBody;

    /**
     * Handing over of the request body the resource method reads as a stream, which sets
     * {@link #requestBody} once the stream ends, or once this runs it, whichever comes first.
     */
    private volatile @Nullable Runnable streamedRequestBody;

    /**
     * Creates the state of a request logged by the given filter.
     *
     * @param filter    The filter logging the request
     * @param setup     What the feature registering the filter works with
     * @param startTime The moment the request started, by {@link System#nanoTime()}
     */
    RequestState(MethodFilter filter, Setup setup, long startTime) {
        this.filter = filter;
        this.setup = setup;
        this.startTime = startTime;
    }

    /**
     * Records that the given request starts now, for its duration to cover what runs before its state is attached.
     *
     * @param context The context of the request received
     */
    static void recordStart(ContainerRequestContext context) {
        context.setProperty(START_PROPERTY, nanoTime());
    }

    /**
     * Creates the state of a request, which starts now unless it was recorded to start earlier, and attaches it to the
     * request.
     *
     * @param context The context of the request starting
     * @param filter  The filter logging the request
     * @param setup   What the feature registering the filter works with
     * @return The state of the request
     */
    static RequestState attach(ContainerRequestContext context, MethodFilter filter, Setup setup) {
        long startTime = context.getProperty(START_PROPERTY) instanceof Long recorded ? recorded : nanoTime();
        RequestState state = new RequestState(filter, setup, startTime);
        context.setProperty(PROPERTY, state);
        return state;
    }

    /**
     * Gets the state of the request carried by the given context, without creating one.
     *
     * @param context The context of the request being processed
     * @return The state of the request, or {@code null} if no filter logs it
     */
    static @Nullable RequestState find(ContainerRequestContext context) {
        return asState(context.getProperty(PROPERTY));
    }

    /**
     * Gets the state of the request carried by the given context, without creating one: the overload of an
     * interceptor, whose context shares the property map of the request but has no supertype in common with
     * {@link ContainerRequestContext}.
     *
     * @param context The context of the entity being read or written
     * @return The state of the request, or {@code null} if no filter logs it
     */
    static @Nullable RequestState find(InterceptorContext context) {
        return asState(context.getProperty(PROPERTY));
    }

    /**
     * Reads a container property as a state, tolerating both its absence and anything else found under that
     * name.
     *
     * @param property The value found in the property map
     * @return The state, or {@code null} if there is none
     */
    private static @Nullable RequestState asState(@Nullable Object property) {
        return property instanceof RequestState state ? state : null;
    }

    /**
     * Gets the filter logging this request.
     *
     * @return The filter logging this request
     */
    MethodFilter getFilter() {
        return filter;
    }

    /**
     * Gets what the feature works with for this request.
     *
     * @return What the feature works with
     */
    Setup getSetup() {
        return setup;
    }

    /**
     * Gets how long this request has been running, in milliseconds.
     *
     * @return The time elapsed since the request started, in milliseconds
     */
    long getElapsedMillis() {
        return NANOSECONDS.toMillis(nanoTime() - startTime);
    }

    /**
     * Gets the MDC entries put so far for this request, see {@link #mdcEntries}.
     *
     * @return The mutable, concurrent map of the entries to be removed from MDC once the request is done
     */
    Map<String, String> getMdcEntries() {
        return mdcEntries;
    }

    /**
     * Gets what the context map held as this request started, see {@link #initialContext}.
     *
     * @return The entries the thread starting the request held, empty if it held none
     */
    Map<String, String> getInitialContext() {
        return initialContext.get();
    }

    /**
     * Sets what the context map held as this request started.
     *
     * @param context The entries the thread starting the request holds
     */
    void setInitialContext(Map<String, String> context) {
        initialContext.set(context);
    }

    /**
     * Records that the {@code "Received ..."} line is being logged for this request, with or without its
     * body, and tells whether that line says anything the ones logged before it did not: a line without a body
     * for a request not logged at all yet, a line with a body for a request whose body has not been logged yet.
     *
     * @param withBody Whether the line carries the request body
     * @return {@code true} if the line is new and must be logged, {@code false} if it would repeat one
     */
    boolean markRequestLogged(boolean withBody) {
        boolean first = !requestLogged.getAndSet(true);
        return withBody ? requestBodyLogged.compareAndSet(false, true) : first;
    }

    /**
     * Indicates whether the {@code "Received ..."} line has already been logged, see {@link #requestLogged}.
     *
     * @return {@code true} if the request has already been logged, {@code false} otherwise
     */
    boolean isRequestLogged() {
        return requestLogged.get();
    }

    /**
     * Records that this request has been completed, see {@link #completed}.
     *
     * @return {@code true} if this call was the one that completed it, {@code false} if it already was
     */
    boolean markCompleted() {
        return completed.compareAndSet(false, true);
    }

    /**
     * Indicates whether this request has been completed, see {@link #completed}.
     *
     * @return {@code true} if the request has been completed, {@code false} otherwise
     */
    boolean isCompleted() {
        return completed.get();
    }

    /**
     * Keeps the value of the given field describing this request, if the lines logging it read that field.
     *
     * @param field The field describing the request
     * @param value The value of the field, as it is logged
     */
    void describe(LoggedField field, @Nullable String value) {
        switch (field) {
            case REQUEST_METHOD -> method = value;
            case REQUEST_URI -> uri = value;
            default -> {
                // Not read by the lines logging the request
            }
        }
    }

    /**
     * Gets the method of this request, see {@link #method}.
     *
     * @return The method of the request as it is logged, or {@code null} if it is unknown
     */
    @Nullable String getMethod() {
        return method;
    }

    /**
     * Gets the URI of this request, see {@link #uri}.
     *
     * @return The URI of the request as it is logged, or {@code null} if it is unknown
     */
    @Nullable String getUri() {
        return uri;
    }

    /**
     * Gets the status this request was answered with, see {@link #status}.
     *
     * @return The status of the response, or {@code 0} if it has not been described yet
     */
    int getStatus() {
        return status;
    }

    /**
     * Sets the status this request was answered with.
     *
     * @param status The status of the response
     */
    void setStatus(int status) {
        this.status = status;
    }

    /**
     * Gets what writing the response failed with, see {@link #failure}.
     *
     * @return The failure as it is logged, or {@code null} if there is none
     */
    @Nullable String getFailure() {
        return failure;
    }

    /**
     * Sets what writing the response failed with.
     *
     * @param failure The failure as it must be logged
     */
    void setFailure(@Nullable String failure) {
        this.failure = failure;
    }

    /**
     * Gets the captured request body, see {@link #requestBody}.
     *
     * @return The request body as it must be logged, or {@code null} if none was captured
     */
    @Nullable String getRequestBody() {
        return requestBody;
    }

    /**
     * Sets the captured request body.
     *
     * @param requestBody The request body as it must be logged, {@code null} if none was captured
     */
    void setRequestBody(@Nullable String requestBody) {
        this.requestBody = requestBody;
    }

    /**
     * Gets the captured response body, see {@link #responseBody}.
     *
     * @return The response body as it must be logged, or {@code null} if none was captured
     */
    @Nullable String getResponseBody() {
        return responseBody;
    }

    /**
     * Sets the captured response body.
     *
     * @param responseBody The response body as it must be logged, {@code null} if none was captured
     */
    void setResponseBody(@Nullable String responseBody) {
        this.responseBody = responseBody;
    }

    /**
     * Records the handing over of the request body the resource method reads as a stream, see
     * {@link #streamedRequestBody}.
     *
     * @param handOver The handing over of the request body, which runs once, whatever runs it first
     */
    void setStreamedRequestBody(Runnable handOver) {
        this.streamedRequestBody = handOver;
    }

    /**
     * Has the request body the resource method reads as a stream handed over, as far as it read it, if the
     * stream has not ended already: its request is being answered, and the lines logging it are due.
     */
    void endStreamedRequestBody() {
        Runnable handOver = streamedRequestBody;
        if (handOver != null) {
            handOver.run();
        }
    }

    /**
     * Releases the bodies captured for this request, logged once it completes: this state lives as long as
     * the request does, which a response written in parts - an event stream, a chunked output - keeps open
     * long after its {@code "Processed ..."} line.
     */
    void releaseBodies() {
        requestBody = null;
        responseBody = null;
        streamedRequestBody = null;
    }

}
