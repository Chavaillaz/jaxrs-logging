package com.chavaillaz.jakarta.rs;

import static com.chavaillaz.jakarta.rs.LoggedField.REQUEST_BODY;
import static com.chavaillaz.jakarta.rs.LoggedField.REQUEST_ID;
import static com.chavaillaz.jakarta.rs.LoggedField.REQUEST_PARAMETERS;
import static com.chavaillaz.jakarta.rs.LoggedField.RESPONSE_BODY;
import static com.chavaillaz.jakarta.rs.LoggedField.RESPONSE_STATUS;
import static java.util.concurrent.Executors.newSingleThreadExecutor;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import jakarta.ws.rs.container.ResourceInfo;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import com.chavaillaz.jakarta.rs.mdc.MdcPropagation;

@DisplayName("Request MDC")
class RequestMdcTest {

    final Map<LoggedField, String> fieldNames = new EnumMap<>(LoggedFeatureConfiguration.defaults().getFieldNames());
    final RequestMdc mdc = new RequestMdc(fieldNames);

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    static RequestState request() {
        LoggedFeature feature = new LoggedFeature();
        return new RequestState(feature.filterFor(mock(ResourceInfo.class)), feature.getSetup(null), 0);
    }

    @Test
    @DisplayName("Check an entry put for a request is removed once that request is done")
    void checkEntryRemovedWithItsRequest() {
        RequestState request = request();
        mdc.start(request);

        mdc.put("custom-key", "custom-value");
        mdc.put(REQUEST_ID, "abc-123");
        assertEquals("custom-value", MDC.get("custom-key"));
        assertEquals("abc-123", mdc.get(REQUEST_ID));

        mdc.cleanup(request);
        assertNull(MDC.get("custom-key"));
        assertNull(mdc.get(REQUEST_ID));
    }

    @Test
    @DisplayName("Check a blank value is not put, rather than being logged as an always-empty entry")
    void checkBlankValueNotPut() {
        mdc.start(request());

        mdc.put("custom-key", " ");

        assertNull(MDC.get("custom-key"));
    }

    @Test
    @DisplayName("Check a field without a name is neither put nor read")
    void checkUnnamedFieldLeftOut() {
        fieldNames.remove(REQUEST_PARAMETERS);
        mdc.start(request());

        mdc.put(REQUEST_PARAMETERS, "topic=news");

        assertNull(mdc.get(REQUEST_PARAMETERS));
        assertFalse(MDC.getCopyOfContextMap().containsValue("topic=news"));
    }

    @Test
    @DisplayName("Check the value put for a field of a request is read back even once MDC was cleared")
    void checkRecordedValueIndependentOfMdc() {
        RequestState request = request();
        mdc.start(request);
        mdc.put(REQUEST_ID, "abc-123");

        MDC.clear();

        assertEquals("abc-123", mdc.getRecorded(request, REQUEST_ID));
        assertNull(mdc.getRecorded(request, RESPONSE_STATUS));
        fieldNames.remove(REQUEST_ID);
        assertNull(mdc.getRecorded(request, REQUEST_ID));
    }

    @Test
    @DisplayName("Check a callback of a request has its entries back once the application cleared MDC")
    void checkEntriesReinstatedOnceCleared() {
        // Given: the application clearing MDC while serving the request, then putting its own entries
        RequestState request = request();
        mdc.start(request);
        mdc.put(REQUEST_ID, "abc-123");
        MDC.clear();
        MDC.put("application-key", "kept");

        // When
        AtomicReference<String> seen = new AtomicReference<>();
        mdc.onBehalfOf(request, () -> seen.set(mdc.get(REQUEST_ID)));

        // Then
        assertEquals("abc-123", seen.get());
        assertEquals("kept", MDC.get("application-key"));
    }

    @Test
    @DisplayName("Check starting a request sweeps what a previous one left on the thread")
    void checkStartSweepsPreviousRequest() {
        // Given: a request that completed elsewhere, leaving its entries on this thread
        mdc.start(request());
        mdc.put("header-User-Agent", "JUnit");
        mdc.put(REQUEST_ID, "previous");

        // When
        RequestMdc.sweep();
        mdc.start(request());

        // Then
        assertNull(MDC.get("header-User-Agent"));
        assertNull(mdc.get(REQUEST_ID));
    }

    @Test
    @DisplayName("Check starting a request keeps what the thread put since the previous one under one of its keys")
    void checkStartKeepsEntriesPutSince() {
        // Given: a request done on this thread, which mapped headers to keys the application uses too
        RequestState previous = request();
        mdc.start(previous);
        mdc.put("tenant", "acme");
        mdc.put("region", "eu");
        mdc.cleanup(previous);

        // And: the application putting its own under these keys for the next request, before it is matched
        MDC.put("tenant", "globex");
        MDC.put("region", "eu");

        // When
        RequestMdc.sweep();
        mdc.start(request());

        // Then: whether the previous request had put the same or not
        assertEquals("globex", MDC.get("tenant"));
        assertEquals("eu", MDC.get("region"));
    }

    @Test
    @DisplayName("Check starting a request sweeps what one done on this thread left, even once put back")
    void checkStartSweepsRestoredEntries() {
        // Given: a request completed within a wrapper that saved the context map before, and restores it after
        RequestState previous = request();
        mdc.start(previous);
        mdc.put(REQUEST_ID, "previous");
        mdc.put("header-X-Tenant", "acme");
        Map<String, String> saved = MDC.getCopyOfContextMap();
        previous.markCompleted();
        mdc.cleanup(previous);
        MDC.setContextMap(saved);

        // When
        RequestMdc.sweep();
        mdc.start(request());

        // Then
        assertNull(mdc.get(REQUEST_ID));
        assertNull(MDC.get("header-X-Tenant"));
    }

    @Test
    @DisplayName("Check a callback of a request done leaves nothing on the thread that carried it")
    void checkLateCallbackLeavesNothing() {
        // Given
        RequestState request = request();
        mdc.start(request);
        request.markCompleted();
        mdc.cleanup(request);

        // When
        mdc.onBehalfOf(request, () -> mdc.put(RESPONSE_STATUS, "500"));

        // Then
        assertNull(mdc.get(RESPONSE_STATUS));
    }

    @Test
    @DisplayName("Check a request done stops recording its bodies, which its thread would keep until the next one")
    void checkBodiesNotKept() {
        // Given
        RequestState request = request();
        mdc.start(request);
        mdc.put("custom-key", "custom-value");
        mdc.put(REQUEST_BODY, "request body");
        mdc.put(RESPONSE_BODY, "response body");

        // When
        request.markCompleted();
        mdc.cleanup(request);

        // Then
        assertEquals(Map.of("custom-key", "custom-value"), request.getMdcEntries());
    }

    @Test
    @DisplayName("Check a request whose resource method runs on once logged keeps its entries, but for what answered it and its bodies")
    void checkEntriesKeptOnceAnswered() {
        // Given
        RequestState request = suspendedRequest();
        mdc.put(REQUEST_BODY, "request body");
        mdc.put(RESPONSE_STATUS, "200");
        mdc.put(RESPONSE_BODY, "response body");

        // When
        mdc.cleanupResponse(request);

        // Then
        assertEquals(Map.of("request-id", "suspended"), MDC.getCopyOfContextMap());
        assertEquals(Map.of("request-id", "suspended"), request.getMdcEntries());
    }

    @Test
    @DisplayName("Check entries put on behalf of a request completing within another are that request's")
    void checkNestedRequestKeepsEnclosingOneTracked() {
        // Given: a request suspended earlier, and the request resuming it on this thread
        RequestState suspended = request();
        mdc.start(suspended);
        RequestState enclosing = request();
        mdc.start(enclosing);
        mdc.put("enclosing-key", "enclosing");

        // When: the suspended request completes within the enclosing one
        mdc.onBehalfOf(suspended, () -> {
            mdc.put("suspended-key", "suspended");
            suspended.markCompleted();
            mdc.cleanup(suspended);
        });

        // Then: its own entries are gone, the enclosing request's are untouched, and still removed with it
        assertNull(MDC.get("suspended-key"));
        assertEquals("enclosing", MDC.get("enclosing-key"));
        mdc.cleanup(enclosing);
        assertNull(MDC.get("enclosing-key"));
    }

    @Test
    @DisplayName("Check a thread acting for a request it does not carry is lent its entries, then given its own back")
    void checkEntriesLentToThreadCarryingAnotherRequest() {
        // Given: a request suspended earlier, and the request resuming it on this thread
        RequestState suspended = request();
        mdc.start(suspended);
        mdc.put(REQUEST_ID, "suspended");
        RequestState enclosing = request();
        mdc.start(enclosing);
        mdc.put(REQUEST_ID, "enclosing");

        // When: the suspended request completes within the enclosing one
        AtomicReference<String> seen = new AtomicReference<>();
        mdc.onBehalfOf(suspended, () -> {
            seen.set(mdc.get(REQUEST_ID));
            suspended.markCompleted();
            mdc.cleanup(suspended);
        });

        // Then: it completed as itself, and the enclosing request still has its own identifier
        assertEquals("suspended", seen.get());
        assertEquals("enclosing", mdc.get(REQUEST_ID));
    }

    @Test
    @DisplayName("Check a thread carrying another request is lent the entries of the one it acts for alone, then given back exactly its own")
    void checkEntriesOfEnclosingRequestSetAside() {
        // Given: a request suspended earlier, and the one resuming it on this thread, with an entry the application put
        RequestState suspended = suspendedRequest();
        mdc.start(request());
        mdc.put(REQUEST_ID, "enclosing");
        mdc.put("header-X-Tenant", "acme");
        MDC.put("customer", "alice");
        Map<String, String> context = MDC.getCopyOfContextMap();

        // When
        AtomicReference<Map<String, String>> seen = new AtomicReference<>();
        mdc.onBehalfOf(suspended, () -> seen.set(MDC.getCopyOfContextMap()));

        // Then
        assertEquals(suspended.getMdcEntries(), seen.get());
        assertEquals(context, MDC.getCopyOfContextMap());
    }

    @Test
    @DisplayName("Check the entries of another request are set aside even when no field tells it from the one acted for")
    void checkEntriesOfEnclosingRequestSetAsideWithoutFields() throws Exception {
        // Given: a configuration leaving the identifier out, and two requests of a resource method alike
        fieldNames.remove(REQUEST_ID);
        RequestState suspended = suspendedRequest();
        RequestState enclosing = request();
        mdc.start(enclosing);
        mdc.put("header-X-Tenant", "acme");
        MDC.put("customer", "alice");
        Map<String, String> context = MDC.getCopyOfContextMap();
        ExecutorService worker = newSingleThreadExecutor();

        // When: the thread acts for the request suspended itself, and hands it to a worker along with its context
        AtomicReference<Map<String, String>> seen = new AtomicReference<>();
        AtomicReference<Map<String, String>> propagated = new AtomicReference<>();
        AtomicReference<Map<String, String>> answered = new AtomicReference<>();
        try {
            mdc.onBehalfOf(suspended, () -> seen.set(MDC.getCopyOfContextMap()));
            worker.submit(MdcPropagation.wrap(() -> mdc.onBehalfOf(suspended, () -> propagated.set(MDC.getCopyOfContextMap())))).get(5, SECONDS);
            // And acts for it again once a worker answered the request it carries, whose status it does not hold
            worker.submit(() -> mdc.onBehalfOf(enclosing, () -> mdc.put(RESPONSE_STATUS, "200"))).get(5, SECONDS);
            mdc.onBehalfOf(suspended, () -> answered.set(MDC.getCopyOfContextMap()));
        } finally {
            worker.shutdown();
        }

        // Then
        assertEquals(suspended.getMdcEntries(), seen.get());
        assertEquals(suspended.getMdcEntries(), propagated.get());
        assertEquals(suspended.getMdcEntries(), answered.get());
        assertEquals(context, MDC.getCopyOfContextMap());
    }

    @Test
    @DisplayName("Check a task propagating the context of a request sees nothing of it while acting for another one")
    void checkPropagatedEntriesOfAnotherRequestSetAside() throws Exception {
        // Given: a request suspended earlier, and one handing to a worker the task resuming it
        RequestState suspended = suspendedRequest();
        mdc.start(request());
        mdc.put(REQUEST_ID, "enclosing");
        mdc.put("header-X-Tenant", "acme");
        MDC.put("customer", "alice");
        Map<String, String> context = MDC.getCopyOfContextMap();
        ExecutorService worker = newSingleThreadExecutor();

        // When: the task is wrapped, and when the application gives the worker the context map itself
        List<Map<String, String>> seen = new ArrayList<>();
        Callable<Map<String, String>> task = () -> {
            mdc.onBehalfOf(suspended, () -> seen.add(MDC.getCopyOfContextMap()));
            return MDC.getCopyOfContextMap();
        };
        Map<String, String> afterWrapped;
        Map<String, String> afterGiven;
        try {
            afterWrapped = worker.submit(MdcPropagation.wrap(task)).get(5, SECONDS);
            afterGiven = worker.submit(() -> {
                MDC.setContextMap(context);
                return task.call();
            }).get(5, SECONDS);
        } finally {
            worker.shutdown();
        }

        // Then
        assertEquals(List.of(suspended.getMdcEntries(), suspended.getMdcEntries()), seen);
        assertEquals(context, afterWrapped);
        assertEquals(context, afterGiven);
    }

    @Test
    @DisplayName("Check a task propagating the context of a request sees nothing of it even on the thread that started the one it acts for")
    void checkPropagatedEntriesSetAsideOnStartingThread() {
        // Given: a task of a request, run by the thread that started another one since, as in a pool serving both
        RequestState enclosing = request();
        mdc.start(enclosing);
        mdc.put(REQUEST_ID, "enclosing");
        mdc.put("header-X-Tenant", "acme");
        AtomicReference<Map<String, String>> seen = new AtomicReference<>();
        AtomicReference<RequestState> suspended = new AtomicReference<>();
        AtomicReference<Map<String, String>> after = new AtomicReference<>();
        Runnable task = MdcPropagation.wrap(() -> {
            mdc.onBehalfOf(suspended.get(), () -> {
                seen.set(MDC.getCopyOfContextMap());
                suspended.get().markCompleted();
                mdc.cleanup(suspended.get());
            });
            after.set(MDC.getCopyOfContextMap());
        });
        suspended.set(suspendedRequest());

        // When
        task.run();

        // Then: the task goes on with the context it was given, and the next request starts without the one left
        assertEquals(suspended.get().getMdcEntries(), seen.get());
        assertEquals(enclosing.getMdcEntries(), after.get());
        mdc.start(request());
        assertNull(mdc.get(REQUEST_ID));
    }

    @Test
    @DisplayName("Check a task goes on with the context it was given once it acted for a request, be it the one of that request or of none")
    void checkTaskGoesOnWithItsContext() throws Exception {
        // Given: a task wrapped outside of any request, and one wrapped by the request both act for
        RequestMdc.sweep();
        AtomicReference<RequestState> request = new AtomicReference<>();
        Callable<Map<String, String>> task = () -> {
            mdc.onBehalfOf(request.get(), () -> mdc.put(RESPONSE_STATUS, "200"));
            return MDC.getCopyOfContextMap();
        };
        Callable<Map<String, String>> outside = MdcPropagation.wrap(task);
        request.set(suspendedRequest());
        Callable<Map<String, String>> inside = MdcPropagation.wrap(task);
        ExecutorService worker = newSingleThreadExecutor();

        // When: the thread serving the request runs the first, and a worker the other one
        Map<String, String> outsideAfter;
        Map<String, String> insideAfter;
        try {
            outsideAfter = outside.call();
            insideAfter = worker.submit(inside).get(5, SECONDS);
        } finally {
            worker.shutdown();
        }

        // Then
        assertEquals(Map.of(), outsideAfter);
        assertEquals(Map.of("request-id", "suspended"), insideAfter);
    }

    @Test
    @DisplayName("Check a task of a request run by the thread carrying it leaves that request carried")
    void checkOwnTaskLeavesRequestCarried() {
        // Given: a response completed at once by the very thread serving the request, within its context
        RequestState request = suspendedRequest();
        AtomicReference<String> status = new AtomicReference<>();
        Runnable task = MdcPropagation.wrap(() -> {
            mdc.onBehalfOf(request, () -> mdc.put(RESPONSE_STATUS, "200"));
            status.set(mdc.get(RESPONSE_STATUS));
        });

        // When
        task.run();

        // Then: what runs once the response is described, such as a writer of the application, still has its status
        assertEquals("200", status.get());
    }

    @Test
    @DisplayName("Check the entries of the application are kept while acting for the request they were put for")
    void checkOwnEntriesOfApplicationKept() throws Exception {
        // Given: a request the application put an entry for, resumed by a worker whose task put one as well, under a
        // name the request that worker served before had an entry of
        RequestState request = suspendedRequest();
        MDC.put("customer", "bob");
        ExecutorService worker = newSingleThreadExecutor();

        // When: the worker runs with the context of the request, and without it
        AtomicReference<Map<String, String>> propagated = new AtomicReference<>();
        AtomicReference<Map<String, String>> bare = new AtomicReference<>();
        try {
            worker.submit(() -> {
                RequestState served = request();
                mdc.start(served);
                mdc.put("task", "store");
                mdc.cleanup(served);
            }).get(5, SECONDS);
            worker.submit(MdcPropagation.wrap(() -> {
                MDC.put("task", "load");
                mdc.onBehalfOf(request, () -> propagated.set(MDC.getCopyOfContextMap()));
            })).get(5, SECONDS);
            worker.submit(() -> {
                MDC.put("task", "load");
                mdc.onBehalfOf(request, () -> bare.set(MDC.getCopyOfContextMap()));
            }).get(5, SECONDS);
        } finally {
            worker.shutdown();
        }

        // Then
        assertEquals(Map.of("request-id", "suspended", "customer", "bob", "task", "load"), propagated.get());
        assertEquals(Map.of("request-id", "suspended", "task", "load"), bare.get());
    }

    @Test
    @DisplayName("Check what a request started with is kept while acting for it on a thread holding the entries of another one")
    void checkEntriesRequestStartedWithKept() throws Exception {
        // Given: a request suspended, which started with the entries of a servlet filter, and what another one had left
        mdc.start(request());
        mdc.put(REQUEST_ID, "previous");
        mdc.put("tenant", "acme");
        MDC.put("client", "alice");
        MDC.put("region", "eu");
        MDC.put("dispatch", "first");
        RequestState request = suspendedRequest();
        ExecutorService server = newSingleThreadExecutor();

        // When: the container runs that filter again to complete it, on a thread an earlier request was suspended on
        AtomicReference<Map<String, String>> seen = new AtomicReference<>();
        Map<String, String> after;
        try {
            server.submit(() -> {
                MDC.put("region", "us");
                mdc.start(request());
                mdc.put(REQUEST_ID, "earlier");
                mdc.put("tenant", "acme");
                MDC.put("customer", "bob");
            }).get(5, SECONDS);
            after = server.submit(() -> {
                MDC.put("client", "alice");
                mdc.onBehalfOf(request, () -> seen.set(MDC.getCopyOfContextMap()));
                return MDC.getCopyOfContextMap();
            }).get(5, SECONDS);
        } finally {
            server.shutdown();
        }

        // Then: only what that thread holds as well
        assertEquals(Map.of("request-id", "suspended", "client", "alice"), seen.get());
        assertEquals(Map.of("request-id", "earlier", "tenant", "acme", "client", "alice", "region", "us", "customer", "bob"), after);
    }

    @Test
    @DisplayName("Check a request keeps its context map whichever one the thread going on with it carried last")
    void checkContextMapFollowingRequestKept() throws Exception {
        // Given: a request whose context map follows it from one thread to another, as on Quarkus
        RequestState request = suspendedRequest();
        MDC.put("customer", "acme");
        Map<String, String> context = MDC.getCopyOfContextMap();
        ExecutorService worker = newSingleThreadExecutor();

        // When: it goes on on a thread that carried one of the same customer last
        AtomicReference<Map<String, String>> seen = new AtomicReference<>();
        try {
            worker.submit(() -> {
                mdc.start(request());
                mdc.put(REQUEST_ID, "previous");
                mdc.put("customer", "acme");
            }).get(5, SECONDS);
            worker.submit(() -> {
                MDC.setContextMap(context);
                mdc.onBehalfOf(request, () -> seen.set(MDC.getCopyOfContextMap()));
            }).get(5, SECONDS);
        } finally {
            worker.shutdown();
        }

        // Then
        assertEquals(context, seen.get());
    }

    /**
     * Starts on this thread a request suspended then, which leaves its entries there.
     *
     * @return The state of the request
     */
    private RequestState suspendedRequest() {
        RequestState suspended = request();
        RequestMdc.sweep();
        mdc.start(suspended);
        mdc.put(REQUEST_ID, "suspended");
        return suspended;
    }

    @Test
    @DisplayName("Check a thread carrying no request is lent the entries of one it acts for, and left without them")
    void checkEntriesLentToIdleThread() throws Exception {
        // Given
        RequestState request = request();
        mdc.start(request);
        mdc.put(REQUEST_ID, "abc-123");
        ExecutorService worker = newSingleThreadExecutor();

        // When: a response filter runs on a worker, without completing the request
        record Observed(String requestId, Map<String, String> left) {
        }
        Observed observed;
        try {
            observed = worker.submit(() -> {
                AtomicReference<String> seen = new AtomicReference<>();
                mdc.onBehalfOf(request, () -> {
                    seen.set(mdc.get(REQUEST_ID));
                    mdc.put(RESPONSE_STATUS, "200");
                });
                return new Observed(seen.get(), MDC.getCopyOfContextMap());
            }).get(5, SECONDS);
        } finally {
            worker.shutdown();
        }

        // Then: what the worker put is the request's, and nothing of it is left on the worker
        assertEquals("abc-123", observed.requestId());
        assertTrue(observed.left() == null || observed.left().isEmpty(), () -> "Left on the worker: " + observed.left());
        assertEquals("200", request.getMdcEntries().get(RESPONSE_STATUS.getDefaultName()));
    }

    @Test
    @DisplayName("Check a sweep removes what the last request left on the thread, and nothing put since")
    void checkLeftoversSwept() {
        // Given: a request that never completed on this thread, one of whose keys the thread reused since
        mdc.start(request());
        mdc.put(REQUEST_ID, "abc-123");
        mdc.put("custom-key", "left-behind");
        MDC.put("custom-key", "put-since");

        // When: swept twice, the thread putting back the very value the request left in between
        RequestMdc.sweep();
        String swept = MDC.get(REQUEST_ID.getDefaultName());
        MDC.put(REQUEST_ID.getDefaultName(), "abc-123");
        RequestMdc.sweep();

        // Then: swept once, the thread being released from that request
        assertNull(swept);
        assertEquals("put-since", MDC.get("custom-key"));
        assertEquals("abc-123", MDC.get(REQUEST_ID.getDefaultName()));
    }

    @Test
    @DisplayName("Check a sweep removes an entry put again for its request since, with the same value")
    void checkLeftoverPutAgainSwept() {
        // Given: a thread left with the entry of a request, which completed on another one putting it again
        mdc.start(request());
        mdc.put(RESPONSE_STATUS, "200");
        Map<String, String> left = MDC.getCopyOfContextMap();
        mdc.put(RESPONSE_STATUS, "200");
        MDC.setContextMap(left);

        // When
        RequestMdc.sweep();

        // Then
        assertNull(mdc.get(RESPONSE_STATUS));
    }

    @Test
    @DisplayName("Check a key is taken by a field, whatever renames it, or by an entry the thread carries")
    void checkKeysTaken() {
        fieldNames.put(REQUEST_ID, "request-identifier");
        MDC.put("trace-id", "4bf92f3577b34da6");

        assertTrue(mdc.isTaken("request-identifier"));
        assertTrue(mdc.isTaken("trace-id"));
        assertFalse(mdc.isTaken("request-id"));
    }

}
