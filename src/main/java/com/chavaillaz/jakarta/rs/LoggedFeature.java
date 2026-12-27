package com.chavaillaz.jakarta.rs;

import static jakarta.ws.rs.Priorities.ENTITY_CODER;
import static jakarta.ws.rs.Priorities.HEADER_DECORATOR;
import static jakarta.ws.rs.RuntimeType.SERVER;
import static jakarta.ws.rs.core.MediaType.WILDCARD_TYPE;
import static java.util.Objects.requireNonNull;
import static java.util.Objects.requireNonNullElse;
import static java.util.concurrent.TimeUnit.SECONDS;

import jakarta.annotation.Priority;
import jakarta.ws.rs.ConstrainedTo;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.DynamicFeature;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.FeatureContext;
import jakarta.ws.rs.ext.ContextResolver;
import jakarta.ws.rs.ext.Provider;
import jakarta.ws.rs.ext.Providers;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import java.util.function.LongSupplier;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import com.chavaillaz.jakarta.rs.LoggedMapping.MappingType;
import com.chavaillaz.jakarta.rs.MethodFilter.BodyInterceptor;
import com.chavaillaz.jakarta.rs.MethodFilter.LastResponseFilter;
import com.chavaillaz.jakarta.rs.client.LoggedClientFeature;
import com.chavaillaz.jakarta.rs.internal.BodyCapturer;
import com.chavaillaz.jakarta.rs.internal.LoggingGuard;

/**
 * Logs the requests of the resource methods carrying an annotation of this library - {@link Logged},
 * {@link LoggedBody} or {@link LoggedMapping}, wherever it is declared (see {@link Logged}) - describing each of
 * them in {@link MDC} for every line logged while it is processed (see {@link LoggedField}), and logging it once
 * answered as <code>Processed [method] [URI] with status [status] in [duration]ms</code>, at a level derived
 * from the status.
 * <p>
 * The annotations of each resource method are read once, as the application is deployed, and the methods
 * logged alone get the filter logging their requests: at {@link Priorities#HEADER_DECORATOR}, after the
 * authentication and authorization filters and before those of the application, so its {@link MDC} entries
 * cover the latter; with an interceptor capturing their bodies after any entity coder, for the methods logging
 * one, so the entity is captured rather than its transfer encoding.
 * <p>
 * The feature is also the first filter of every request, before the runtime matches it: what a request logged
 * earlier may have left on the thread is removed there, so no line of the next one carries it, not even when that
 * one is not logged, or matches no resource method. The duration of a request is measured from there as well.
 * <p>
 * It is configured through a {@code ContextResolver<LoggedFeatureConfiguration>} of the application (see
 * {@link LoggedFeatureConfiguration}), or constructed with its configuration by an application registering its
 * providers explicitly. Register a single one, configured rather than subclassed: RESTEasy and Jersey keep one
 * filter of a class per resource method, so a second feature, a subclass next to the one a container discovers,
 * would leave which of them logs a request to the order they are configured in. A subclass has to repeat the
 * annotations of this class, which most runtimes read on the class registered alone. Registered for given
 * contracts, or with a priority, the feature may no longer be the first filter of every request.
 */
@Provider
@ConstrainedTo(SERVER)
@PreMatching
@Priority(Integer.MIN_VALUE)
public class LoggedFeature implements DynamicFeature, ContainerRequestFilter {

    /**
     * Logger the requests, their bodies and the failures to log them are written to.
     */
    static final Logger log = LoggerFactory.getLogger(LoggedFeature.class);

    /**
     * Name of the header carrying the request identifier, read from the requests received and set by
     * {@link LoggedClientFeature} on the calls made, so both sides of a call are logged under one identifier.
     */
    public static final String REQUEST_ID_HEADER = "X-Request-ID";

    /**
     * Nanoseconds a configuration that could not be looked up is not looked up again for, an application unable
     * to give it being neither asked nor reported for every request.
     */
    private static final long LOOK_UP_PAUSE = SECONDS.toNanos(10);

    /**
     * What a feature works with as long as its configuration cannot be looked up: the default one, but keeping
     * every parameter out of the logs, as nothing tells which ones the application does.
     */
    private static final Setup FALLBACK = Setup.of(LoggedFeatureConfiguration.builder()
            .sensitiveParameters((type, name) -> true)
            .build());

    /**
     * Resolves the configuration of the resource methods, instantiating the body filters they name once.
     */
    private final MethodResolver resolver = new MethodResolver();

    /**
     * What this feature works with, made from its configuration once known: when constructed with one, and
     * when it logs its first request for one looked up.
     */
    private final AtomicReference<@Nullable Setup> setup = new AtomicReference<>();

    /**
     * Moment the configuration may be looked up again from, by the {@link #clock}, {@code null} as long as no
     * look-up failed.
     */
    private final AtomicReference<@Nullable Long> nextLookUp = new AtomicReference<>();

    /**
     * Tells the time in nanoseconds since an arbitrary moment, for the tests to let it pass.
     */
    LongSupplier clock = System::nanoTime;

    /**
     * Provides the context resolvers the configuration is looked up with, {@code null} for a runtime injecting
     * them into the filters this feature registers only, and outside a container.
     */
    @Context
    @Nullable Providers providers;

    /**
     * Creates a feature configured the way the application declares, through a provider of
     * {@code ContextResolver<LoggedFeatureConfiguration>} asked for the class of the feature as the first
     * request is logged - and again later if it fails - and with the default configuration if it declares none
     * (see {@link LoggedFeatureConfiguration#defaults()}).
     */
    public LoggedFeature() {
        // Configured as the first request is logged, see getSetup(Providers)
    }

    /**
     * Creates a feature with the given configuration, for an application registering its providers
     * explicitly: no configuration is looked up then.
     *
     * @param configuration The configuration of the feature
     */
    public LoggedFeature(LoggedFeatureConfiguration configuration) {
        setup.set(Setup.of(requireNonNull(configuration, "The configuration is required")));
    }

    /**
     * {@inheritDoc}
     * <p>
     * Registers the filters logging the requests of the given resource method if it carries an annotation of
     * this library, with the interceptor capturing its bodies if it logs any. The other methods get nothing, nor
     * does one whose annotations cannot be read, which is reported and served unlogged.
     */
    @Override
    public void configure(ResourceInfo resourceInfo, FeatureContext context) {
        MethodFilter filter = LoggingGuard.safely(log, "Unable to configure the logging of a resource method, its requests are not logged", () -> {
            ResourceInfo resource = DeployedResource.of(resourceInfo);
            return resolver.isLogged(resource) ? filterFor(resource) : null;
        }, null);
        if (filter == null) {
            return;
        }
        context.register(filter, HEADER_DECORATOR);
        // At the priority its annotation tells, as Jersey only takes a positive one given here
        context.register(new LastResponseFilter(filter));
        if (filter.capturesBodies()) {
            // After the entity coders, which a lower priority runs inside
            context.register(new BodyInterceptor(filter), ENTITY_CODER + 100);
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * Removes from the thread serving the request what one logged earlier may have left there: one completed on
     * another thread, or one whose completion the runtime never reached, as Apache CXF answering an exception no
     * mapper handles. The duration of the request is measured from here.
     */
    @Override
    public void filter(ContainerRequestContext requestContext) {
        LoggingGuard.safely(log, "Unable to sweep the entries a request left in MDC, the request itself is left unaffected", () -> {
            // Unless the request started already, the thread carrying its entries: a servlet forwarded it, or a
            // subclass that is not annotated as this class runs once it is matched
            if (RequestState.find(requestContext) == null) {
                RequestMdc.sweep();
                RequestState.recordStart(requestContext);
            }
        });
    }

    /**
     * Creates the filter logging the requests of the given resource method, configured as its annotations say.
     *
     * @param resource The resource method and its class
     * @return The filter created
     */
    MethodFilter filterFor(ResourceInfo resource) {
        return new MethodFilter(this, resolver.resolve(DeployedResource.of(resource)));
    }

    /**
     * Gets what this feature works with, made from the configuration the application declares the first time
     * it is asked for, when the feature was not constructed with one.
     * <p>
     * A look-up that fails is reported rather than allowed to fail a request, and settles nothing: the
     * {@link #FALLBACK} is returned until one succeeds, the next being made once the {@link #LOOK_UP_PAUSE} is
     * over. A request is therefore to be logged with what it started with, rather than asking for it again.
     *
     * @param injected The context resolvers the runtime injected into the filter asking, to look the
     *                 configuration up with when it injected none into this feature
     * @return What this feature works with
     */
    Setup getSetup(@Nullable Providers injected) {
        Setup current = setup.get();
        if (current != null) {
            return current;
        }
        long now = clock.getAsLong();
        Long next = nextLookUp.get();
        if (next != null && (now - next < 0 || !nextLookUp.compareAndSet(next, now + LOOK_UP_PAUSE))) {
            // Failed lately, or being made again by another thread
            return FALLBACK;
        }
        try {
            // Threads logging their first requests at once may each make one: they all go on with the first
            Setup made = Setup.of(lookUpConfiguration(providers != null ? providers : injected));
            return setup.compareAndSet(null, made) ? made : requireNonNull(setup.get());
        } catch (Throwable e) {
            LoggingGuard.throwIfFatal(e);
            // The first of these threads to fail reports it for the others
            if (next != null || nextLookUp.compareAndSet(null, now + LOOK_UP_PAUSE)) {
                LoggingGuard.report(log, "Unable to look up the configuration of the application, the default one is used "
                        + "instead with every parameter masked, until it is looked up again in 10 seconds", e);
            }
            return requireNonNullElse(setup.get(), FALLBACK);
        }
    }

    /**
     * Looks up the configuration the application declares for this feature, the default one when it declares
     * none.
     *
     * @param available The context resolvers of the application, {@code null} if none were injected
     * @return The configuration of this feature
     */
    private LoggedFeatureConfiguration lookUpConfiguration(@Nullable Providers available) {
        ContextResolver<LoggedFeatureConfiguration> contextResolver = available == null
                ? null
                : available.getContextResolver(LoggedFeatureConfiguration.class, WILDCARD_TYPE);
        LoggedFeatureConfiguration configuration = contextResolver == null ? null : contextResolver.getContext(getClass());
        return configuration == null ? LoggedFeatureConfiguration.defaults() : configuration;
    }

    /**
     * What a feature works with, all of it made from its configuration.
     *
     * @param configuration  The configuration of the feature
     * @param mdc            The MDC entries of the requests the feature logs, named as configured
     * @param describer      Describes the requests received, masking the parameters the configuration reports
     * @param mappingApplier Puts the MDC entries the {@link LoggedMapping} annotations ask for
     * @param bodyCapturer   Captures the bodies read and written, as configured
     * @param exchangeLogger Writes the lines logging the requests, and returns their identifier to the caller
     */
    record Setup(LoggedFeatureConfiguration configuration, RequestMdc mdc, RequestDescriber describer,
                 MappingApplier mappingApplier, BodyCapturer bodyCapturer, ExchangeLogger exchangeLogger) {

        /**
         * Makes what a feature configured as given works with.
         *
         * @param configuration The configuration of the feature
         * @return What the feature works with
         */
        static Setup of(LoggedFeatureConfiguration configuration) {
            RequestMdc mdc = new RequestMdc(configuration.getFieldNames());
            // Asked about names the callers choose as well: failing for one must not cost the others
            BiPredicate<MappingType, String> sensitive = (type, name) -> LoggingGuard.safely(log,
                    "Unable to tell whether a parameter is sensitive, its value is kept out of the logs",
                    () -> configuration.isSensitive(type, name), true);
            return new Setup(configuration, mdc,
                    new RequestDescriber(sensitive),
                    new MappingApplier(sensitive, mdc::isTaken),
                    new BodyCapturer(log, configuration::createBodyCapture),
                    new ExchangeLogger(log, configuration));
        }

    }

    /**
     * Resource method as the runtime deployed it, copied from the object describing it to the feature, which the
     * filters read on every request.
     *
     * @param resourceClass  The resource class, possibly {@code null}
     * @param resourceMethod The resource method, possibly {@code null}
     */
    private record DeployedResource(@Nullable Class<?> resourceClass, @Nullable Method resourceMethod) implements ResourceInfo {

        /**
         * Copies the resource method the given object describes.
         *
         * @param resourceInfo The resource method the runtime deploys
         * @return The resource method
         */
        static DeployedResource of(ResourceInfo resourceInfo) {
            return new DeployedResource(resourceInfo.getResourceClass(), resourceInfo.getResourceMethod());
        }

        @Override
        public @Nullable Class<?> getResourceClass() {
            return resourceClass;
        }

        @Override
        public @Nullable Method getResourceMethod() {
            return resourceMethod;
        }

        @Override
        public String toString() {
            return (resourceClass == null ? "?" : resourceClass.getName()) + "#" + (resourceMethod == null ? "?" : resourceMethod.getName());
        }

    }

}
