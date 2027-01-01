package com.chavaillaz.jakarta.rs.internal;

import static com.chavaillaz.jakarta.rs.internal.LoggingGuard.report;
import static com.chavaillaz.jakarta.rs.internal.LoggingGuard.safely;
import static com.chavaillaz.jakarta.rs.internal.LoggingGuard.throwIfFatal;

import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.ext.InterceptorContext;
import jakarta.ws.rs.ext.ReaderInterceptorContext;
import jakarta.ws.rs.ext.WriterInterceptorContext;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import javax.xml.transform.Source;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import com.chavaillaz.jakarta.rs.LoggedFeature;
import com.chavaillaz.jakarta.rs.LoggedFeatureConfiguration;
import com.chavaillaz.jakarta.rs.capture.LoggedBodyCapture;
import com.chavaillaz.jakarta.rs.client.LoggedClientFeature;

/**
 * Captures the body of an entity as it is read or written, copying the entity stream to a
 * {@link LoggedBodyCapture}, and hands over the body it renders once the entity is done: shared by
 * {@link LoggedFeature} and {@link LoggedClientFeature}, which differ in what they do with it.
 * <p>
 * No step fails the exchange, as a capture of the application (see
 * {@link LoggedFeatureConfiguration.Builder#bodyCapture}) can fail as file system access does: putting it in
 * place is reported rather than preventing the entity from being read or written, so is rendering it, the
 * capture being released either way, and its sink and the body filters are guarded (see
 * {@link GuardedBodyCapture}). Every failure is reported on the logger of the feature capturing.
 */
public final class BodyCapturer {

    /**
     * Message reporting a body that could not be captured.
     */
    public static final String CAPTURE_FAILURE = "Unable to capture the body, it is left out of the logs, the exchange itself is left unaffected";

    /**
     * Message reporting a body filter that failed, the body it was filtering being dropped rather than logged
     * unfiltered.
     */
    public static final String FILTER_FAILURE = "A body filter failed, the body is dropped rather than logged unfiltered";

    /**
     * Message reporting a body that was captured but could not be rendered, or a capture that could not be
     * released.
     */
    public static final String RENDERING_FAILURE = "Unable to log the captured body or to release the capture, the exchange itself is left unaffected";

    /**
     * Message reporting a body another thread was still filtering once its exchange had to be logged.
     */
    public static final String WAITING_FAILURE = "The captured body is still being filtered after a second, it is left out of the logs, the exchange itself is left unaffected";

    /**
     * Message reporting a body that was captured but is too large to be rendered with the memory available.
     */
    public static final String MEMORY_FAILURE = "Unable to render the captured body with the memory available, it is left out of the logs, the exchange itself is left unaffected";

    private final Logger log;
    private final IntFunction<LoggedBodyCapture> captures;

    /**
     * Creates a capturer reporting on the given logger and capturing through the given captures.
     *
     * @param log      The logger of the provider capturing, to report a failure on
     * @param captures The creation of a capture keeping at most the given number of bytes
     */
    public BodyCapturer(Logger log, IntFunction<LoggedBodyCapture> captures) {
        this.log = log;
        this.captures = captures;
    }

    /**
     * Reads the entity of the given context, capturing its body if the configuration logs it: handed over once
     * read, or once its stream ends for an entity whose body may still be read by whoever gets it: one to be closed,
     * as an {@link InputStream}, a {@link Reader} or the {@code MappingIterator} of Jackson, a {@link Source}, and any
     * other whose provider read nothing. The handing over is given to the caller too then, to run once the exchange is
     * done, handing over as much of the body as was read, or waiting for another thread doing so, a second at most.
     *
     * @param context       The context of the entity being read
     * @param configuration The body logging configuration of the entity
     * @param handler       What to do with the body captured, which is {@code null} when its capture failed
     * @param streamed      What to do with an entity whose body may still be read, and with the handing over of
     *                      that body, which runs once, whatever runs it first
     * @return The entity read
     * @throws IOException             if an IO error arises while reading the entity
     * @throws WebApplicationException if the entity cannot be read
     */
    public @Nullable Object read(ReaderInterceptorContext context, LoggedBodyConfiguration configuration, Consumer<@Nullable String> handler, BiConsumer<@Nullable Object, Runnable> streamed) throws IOException, WebApplicationException {
        if (!configuration.isActive()) {
            return context.proceed();
        }

        // Run by whichever of the end of the stream, the end of the read and the end of the exchange gets there
        // first, and ended by the handling of the body, for nobody to wait for its capture to be released as well
        HandOver handOver = new HandOver();
        Consumer<@Nullable String> handling = handler.andThen(body -> handOver.end());

        // Made along with the capture it copies the body to
        AtomicReference<@Nullable CapturingInputStream> capturing = new AtomicReference<>();
        LoggedBodyCapture capture = start(configuration, started -> {
            Runnable ending = () -> handOver.run(() -> end(started, configuration, context, handling));
            capturing.set(new CapturingInputStream(context.getInputStream(), started.getSink(), ending));
            context.setInputStream(capturing.get());
        });
        CapturingInputStream input = capturing.get();
        if (capture == null || input == null) {
            return context.proceed();
        }

        boolean streaming = false;
        try {
            Object entity = context.proceed();
            streaming = entity instanceof AutoCloseable || entity instanceof Source || input.isAtStart();
            if (streaming) {
                streamed.accept(entity, () -> {
                    input.end();
                    if (!handOver.await()) {
                        report(log, WAITING_FAILURE, new TimeoutException());
                    }
                });
            }
            return entity;
        } finally {
            // Hands over whatever was captured even if reading the entity failed (a malformed payload), so
            // a deserialization error does not leave the body out of the logs
            if (!streaming) {
                input.end();
            }
        }
    }

    /**
     * Writes the entity of the given context, capturing its body along the way if the given configuration
     * logs it.
     *
     * @param context       The context of the entity being written
     * @param configuration The body logging configuration of the entity
     * @param handler       What to do with the body captured, which is {@code null} when its capture failed
     * @throws IOException             if an IO error arises while writing the entity
     * @throws WebApplicationException if the entity cannot be written
     */
    public void write(WriterInterceptorContext context, LoggedBodyConfiguration configuration, Consumer<@Nullable String> handler) throws IOException, WebApplicationException {
        if (!configuration.isActive()) {
            context.proceed();
            return;
        }

        LoggedBodyCapture capture = start(configuration,
                started -> context.setOutputStream(new CapturingOutputStream(context.getOutputStream(), started.getSink())));
        try {
            context.proceed();
        } finally {
            // Hands over whatever was captured even if writing the entity failed (a client disconnecting
            // mid-write, a serialization error), so the bytes already produced are not discarded
            end(capture, configuration, context, handler);
        }
    }

    /**
     * Creates a capture and wraps the entity stream with it, reporting a failure and returning {@code null}
     * instead, a capture created but not wired in being released.
     *
     * @param configuration The body logging configuration of the entity
     * @param wiring        The wrapping of the entity stream with the created capture
     * @return The capture put in place, or {@code null} if it could not be
     */
    private @Nullable LoggedBodyCapture start(LoggedBodyConfiguration configuration, Consumer<LoggedBodyCapture> wiring) {
        LoggedBodyCapture capture = null;
        try {
            capture = captures.apply(configuration.limit());
            capture = new GuardedBodyCapture(capture, log);
            wiring.accept(capture);
            return capture;
        } catch (Throwable e) {
            release(capture);
            throwIfFatal(e);
            report(log, CAPTURE_FAILURE, e);
            return null;
        }
    }

    /**
     * Hands the body the given capture renders over to the given handler, then releases the capture, reporting
     * what either throws. Rendering a large body can take more memory than the heap has left: only that
     * allocation fails, so the body is left out of the logs rather than the error failing the exchange.
     *
     * @param capture       The capture to read from and release, {@code null} if none could be put in place
     * @param configuration The body logging configuration of the entity
     * @param context       The context of the entity read or written
     * @param handler       What to do with the body captured
     */
    private void end(@Nullable LoggedBodyCapture capture, LoggedBodyConfiguration configuration, InterceptorContext context, Consumer<@Nullable String> handler) {
        if (capture == null) {
            return;
        }
        safely(log, RENDERING_FAILURE, () -> {
            try {
                handler.accept(capture.getContent(configuration.filters(), context.getMediaType()));
            } catch (OutOfMemoryError e) {
                report(log, MEMORY_FAILURE, e);
            } finally {
                capture.close();
            }
        });
    }

    /**
     * Releases the given capture, if there is one, swallowing what it throws, as the failure to put it in place
     * is the one reported.
     *
     * @param capture The capture to release, possibly {@code null}
     */
    private static void release(@Nullable LoggedBodyCapture capture) {
        try {
            if (capture != null) {
                capture.close();
            }
        } catch (Throwable ignored) {
            // Best effort: the failure that led here is the one being reported
            throwIfFatal(ignored);
        }
    }

}
