package com.chavaillaz.jakarta.rs;

import static com.chavaillaz.jakarta.rs.LoggedField.DURATION;
import static com.chavaillaz.jakarta.rs.LoggedField.REQUEST_BODY;
import static com.chavaillaz.jakarta.rs.LoggedField.RESPONSE_BODY;
import static com.chavaillaz.jakarta.rs.LoggedField.RESPONSE_STATUS;
import static java.util.Objects.requireNonNullElse;
import static org.apache.commons.lang3.StringUtils.isNotBlank;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.jspecify.annotations.Nullable;
import org.slf4j.MDC;

import com.chavaillaz.jakarta.rs.internal.ThreadEntries;

/**
 * The MDC entries of the requests {@link LoggedFeature} logs: puts them, records which request each belongs
 * to, and removes them once that request is done, whichever thread it completes on.
 * <p>
 * MDC is thread-local, while a request can start on one thread and complete on another (a {@code @Suspended}
 * response resumed from a worker), or in the middle of another request. So every entry is recorded, value
 * included, against its request (see {@link RequestState#getMdcEntries()}), each thread keeps track of
 * the request whose entries it carries (see {@link ThreadEntries}), and a thread completing a request it does
 * not carry is lent its entries meanwhile (see {@link #onBehalfOf(RequestState, Runnable)}).
 * <p>
 * Carrying a request tells {@link #put(String, String)} which one to record an entry against, and the next request
 * starting on the thread every entry the previous one may have left there, names only known at runtime included. So
 * a thread keeps carrying the last request until the next one starts, as a wrapper restoring the context map it
 * saved can put the entries of a request back once it completed.
 */
final class RequestMdc {

    /**
     * Fields holding a body, which a request done stops recording, see {@link #cleanup(RequestState)}.
     */
    private static final List<LoggedField> BODIES = List.of(REQUEST_BODY, RESPONSE_BODY);

    /**
     * Fields describing a request once answered, put by the thread answering it.
     */
    private static final List<LoggedField> RESPONSE = List.of(RESPONSE_STATUS, DURATION, REQUEST_BODY, RESPONSE_BODY);

    /**
     * Names of the MDC entries of the fields, without the fields left out (see
     * {@link LoggedFeatureConfiguration.Builder#withoutField(LoggedField)}).
     */
    private final Map<LoggedField, String> fieldNames;

    /**
     * Creates the MDC entries of a feature naming its fields as given.
     *
     * @param fieldNames The names of the MDC entries of the fields, without the fields left out
     */
    RequestMdc(Map<LoggedField, String> fieldNames) {
        this.fieldNames = fieldNames;
    }

    /**
     * Puts the given entry into the current thread's context map, recording it against the request the thread
     * carries, so {@link #cleanup(RequestState)} removes it once that request is done.
     *
     * @param key   The MDC key
     * @param value The value of the entry, ignored if {@code null} or blank
     */
    void put(String key, @Nullable String value) {
        // A blank value is noise in every structured line, and reads as a legitimately empty one
        if (isNotBlank(value)) {
            MDC.put(key, record(key, value));
        }
    }

    /**
     * Records the given entry as put for the request the current thread carries, see {@link ThreadEntries}.
     *
     * @param key   The MDC key
     * @param value The value of the entry
     * @return The value to put for that key, an object only this library puts there (see {@link #removeLeftovers()})
     */
    private static String record(String key, String value) {
        Map<String, String> entries = ThreadEntries.get();
        if (entries == null) {
            // Put while no request is bound to the thread: recorded all the same, for the next request to sweep
            entries = new ConcurrentHashMap<>();
            ThreadEntries.set(entries);
        }
        // The same one for an equal value, which another thread may hold already
        return entries.compute(key, (name, recorded) -> value.equals(recorded) ? recorded : new String(value));
    }

    /**
     * Puts the entry of the given field into the current thread's context map, unless the field is left out.
     *
     * @param field The field to put the value of
     * @param value The value of the field, ignored if {@code null} or blank
     */
    void put(LoggedField field, @Nullable String value) {
        String key = fieldNames.get(field);
        if (key != null) {
            put(key, value);
        }
    }

    /**
     * Gets the value of the given field from the current thread's context map.
     *
     * @param field The field to get the value of
     * @return The value of the field, {@code null} if it has none or is left out
     */
    @Nullable String get(LoggedField field) {
        String key = fieldNames.get(field);
        return key == null ? null : MDC.get(key);
    }

    /**
     * Gets the value put for the given field of the given request, as recorded against it rather than read
     * back from the context map, which the application may have cleared since.
     *
     * @param state The state of the request
     * @param field The field to get the value of
     * @return The value put for the field, {@code null} if none was or if the field is left out
     */
    @Nullable String getRecorded(RequestState state, LoggedField field) {
        String key = fieldNames.get(field);
        return key == null ? null : state.getMdcEntries().get(key);
    }

    /**
     * Indicates whether the given key is taken, which an entry the client chose the name of must never replace:
     * it names a field, or an entry the current thread carries already - put for the request, by the
     * application, or by another library such as a tracer.
     *
     * @param key The MDC key to check
     * @return {@code true} if the key is taken, {@code false} otherwise
     */
    boolean isTaken(String key) {
        return fieldNames.containsValue(key) || MDC.get(key) != null;
    }

    /**
     * Starts the entries of the given request on the current thread, which from then on carries them, instead of
     * what the application put there under the name of a field. What a previous request left on the thread has been
     * swept already (see {@link #sweep()}).
     *
     * @param state The state of the request starting
     */
    void start(RequestState state) {
        removeFields();
        state.setInitialContext(requireNonNullElse(MDC.getCopyOfContextMap(), Map.of()));
        ThreadEntries.set(state.getMdcEntries());
    }

    /**
     * Removes from the current thread's context map what the request it carried last left there, as another one
     * starts on it, logged or not, and releases the thread from that request.
     * <p>
     * A request leaves its entries on the thread that started it when it completes elsewhere, when the runtime
     * answers an exception no {@code ExceptionMapper} handles outside of JAX-RS, as Apache CXF does, or when its
     * resource method still sends events once it is logged. They would mislabel every line of the requests the
     * pooled thread serves next.
     */
    static void sweep() {
        removeLeftovers();
        ThreadEntries.set(null);
    }

    /**
     * Removes from the current thread's context map the entries the request it carried last put there, those
     * still holding the value that request put: the thread may have put its own under the same key since, as a
     * servlet filter describing the next request does. It may even be equal, for two requests of the same caller, so
     * the very object put is looked for.
     */
    private static void removeLeftovers() {
        Map<String, String> entries = ThreadEntries.get();
        if (entries != null) {
            entries.forEach((key, value) -> {
                if (isSame(value, MDC.get(key))) {
                    MDC.remove(key);
                }
            });
        }
    }

    /**
     * Indicates whether the two given values are the same object, rather than equal ones.
     *
     * @param first  The first value
     * @param second The second value, {@code null} if there is none
     * @return {@code true} if both are one object, {@code false} otherwise
     */
    private static boolean isSame(Object first, @Nullable Object second) {
        return first == second;
    }

    /**
     * Runs the given action on behalf of the given request, with its entries in the current thread's context
     * map, and records the entries the action puts as that request's.
     * <p>
     * A callback of a request can run on another thread than the one carrying it - a {@code @Suspended} response
     * resumed from a worker - or in the middle of another request: the thread is lent the entries of the request
     * for the action, so what it logs is labelled as that request's, and then gets its own context map back. So
     * is the thread that carried a request already completed, which a late callback would otherwise leave its
     * entries to. The thread carrying the request in progress gets back the entries the application cleared.
     * <p>
     * What the thread holds along with the entries of another request is set aside meanwhile, as nothing tells for
     * which of them the application put it. Only what the request itself started with stays, such as the entries of a
     * servlet filter: Apache CXF runs it again to complete a request, on a thread that may still hold those of an
     * earlier one. Everything stays when the thread holds the entries of no other request: put by the task completing
     * the request, or propagated to it from the request itself, it describes that one too. This includes what the
     * application put for a request the thread answered since, whose entries are gone.
     *
     * @param state  The state of the request to act on behalf of
     * @param action The action to run
     */
    void onBehalfOf(RequestState state, Runnable action) {
        Map<String, String> entries = state.getMdcEntries();
        Map<String, String> previous = ThreadEntries.get();
        if (previous == entries && !state.isCompleted()) {
            // The thread carries the request, still in progress
            reinstate(entries);
            action.run();
            return;
        }

        Map<String, String> context = MDC.getCopyOfContextMap();
        if (context != null && describesAnother(context, entries)) {
            Map<String, String> shared = new HashMap<>(context);
            shared.entrySet().retainAll(state.getInitialContext().entrySet());
            MDC.setContextMap(shared);
        }
        ThreadEntries.set(entries);
        entries.forEach(MDC::put);
        try {
            action.run();
        } finally {
            restore(context);
            ThreadEntries.set(previous);
        }
    }

    /**
     * Indicates whether the given context map describes another request than the one with the given entries: it
     * holds another value for a field, or all the entries of the request the thread carries, some of which the given
     * one does not have. The thread is serving that other request then, still holds what it left there, or runs a
     * task its context map was propagated to.
     * <p>
     * A single entry of the request the thread carries tells nothing: on Quarkus, where the context map follows a
     * request from one thread to another, the last one to start on the thread may just be of the same customer.
     *
     * @param context The context map of the current thread
     * @param entries The entries recorded for the request
     * @return {@code true} if the context map describes another request, {@code false} otherwise
     */
    private boolean describesAnother(Map<String, String> context, Map<String, String> entries) {
        Map<String, String> carried = new HashMap<>(requireNonNullElse(ThreadEntries.get(), Map.of()));
        // Put by the thread answering that request, which may not be this one
        RESPONSE.forEach(field -> carried.remove(fieldNames.get(field)));
        return fieldNames.values().stream().anyMatch(key -> context.get(key) != null && !context.get(key).equals(entries.get(key)))
                || (context.entrySet().containsAll(carried.entrySet()) && !entries.entrySet().containsAll(carried.entrySet()));
    }

    /**
     * Puts back in the current thread's context map the given entries of a request it no longer holds as they
     * were put.
     *
     * @param entries The entries recorded for the request
     */
    private static void reinstate(Map<String, String> entries) {
        entries.forEach((key, value) -> {
            if (!value.equals(MDC.get(key))) {
                MDC.put(key, value);
            }
        });
    }

    /**
     * Gives the current thread back the given context map.
     *
     * @param context The context map the thread had, {@code null} if it had none
     */
    private static void restore(@Nullable Map<String, String> context) {
        if (context == null) {
            MDC.clear();
        } else {
            MDC.setContextMap(context);
        }
    }

    /**
     * Removes from the current thread's context map every entry put for the given request, and the fields,
     * whatever put them.
     * <p>
     * The entries stay recorded against the request, for the next request starting on the thread to sweep them
     * again (see {@link ThreadEntries}), but for the bodies, the one kind of entry that can be large.
     *
     * @param state The state of the request done with
     */
    void cleanup(RequestState state) {
        removeFields();
        state.getMdcEntries().keySet().forEach(MDC::remove);
        removeFields(state, BODIES);
    }

    /**
     * Removes from the current thread's context map, and from the entries recorded, what the given request got once
     * answered: its status, its duration and its bodies. It stands in for {@link #cleanup(RequestState)} when the
     * resource method runs on, as what that one logs from then on is still part of the request.
     *
     * @param state The state of the request answered
     */
    void cleanupResponse(RequestState state) {
        removeFields(state, RESPONSE);
    }

    /**
     * Removes the given fields from the current thread's context map and from the entries of the given request.
     *
     * @param state  The state of the request
     * @param fields The fields to remove
     */
    private void removeFields(RequestState state, List<LoggedField> fields) {
        for (LoggedField field : fields) {
            String key = fieldNames.get(field);
            if (key != null) {
                MDC.remove(key);
                state.getMdcEntries().remove(key);
            }
        }
    }

    /**
     * Removes the fields from the current thread's context map.
     */
    private void removeFields() {
        fieldNames.values().forEach(MDC::remove);
    }

}
