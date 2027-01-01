package com.chavaillaz.jakarta.rs.internal;

import static java.util.concurrent.CompletableFuture.runAsync;
import static java.util.concurrent.CompletableFuture.supplyAsync;
import static java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Timeout.ThreadMode.SEPARATE_THREAD;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@DisplayName("Handing over of a captured body")
@Timeout(value = 10, threadMode = SEPARATE_THREAD)
class HandOverTest {

    private final HandOver handOver = new HandOver();

    @Test
    @DisplayName("Check a body is handed over once")
    void checkBodyHandedOverOnce() {
        // Given
        AtomicInteger handedOver = new AtomicInteger();

        // When
        handOver.run(handedOver::incrementAndGet);
        handOver.run(handedOver::incrementAndGet);

        // Then
        assertEquals(1, handedOver.get());
        assertTrue(handOver.await());
    }

    @Test
    @DisplayName("Check a thread waits for the body another one is handing over")
    void checkOtherThreadWaitedFor() throws Exception {
        // Given
        AtomicBoolean handedOver = new AtomicBoolean();
        CountDownLatch running = new CountDownLatch(1);
        CompletableFuture<Void> handing = runAsync(() -> handOver.run(() -> {
            running.countDown();
            assertDoesNotThrow(() -> Thread.sleep(100));
            handedOver.set(true);
        }));
        running.await();

        // When
        boolean ended = handOver.await();

        // Then
        assertTrue(ended);
        assertTrue(handedOver.get());
        handing.join();
    }

    @Test
    @DisplayName("Check a body another thread never hands over is given up on")
    void checkStuckThreadGivenUpOn() throws Exception {
        // Given: a thread waiting for the one waiting for it
        CountDownLatch running = new CountDownLatch(1);
        CompletableFuture<Void> givenUp = new CompletableFuture<>();
        CompletableFuture<Void> handing = runAsync(() -> handOver.run(() -> {
            running.countDown();
            givenUp.join();
        }));
        running.await();

        // When
        boolean ended = handOver.await();

        // Then
        assertFalse(ended);
        givenUp.complete(null);
        handing.join();
    }

    @Test
    @DisplayName("Check a body handed over is not waited for any longer, whatever its thread has left to do")
    void checkEndedThreadNotWaitedFor() {
        handOver.run(() -> {
            handOver.end();
            assertTrue(supplyAsync(handOver::await).join());
        });
    }

    @Test
    @DisplayName("Check a body whose handing over fails is not waited for any longer")
    void checkFailedThreadNotWaitedFor() {
        // When
        assertThrows(IllegalStateException.class, () -> handOver.run(() -> {
            throw new IllegalStateException();
        }));

        // Then
        assertTrue(supplyAsync(handOver::await).join());
    }

    @Test
    @DisplayName("Check the thread handing a body over does not wait for itself")
    void checkCurrentThreadNotWaitedFor() {
        handOver.run(() -> assertTrue(handOver.await()));
    }

    @Test
    @DisplayName("Check virtual threads waiting while they hold a monitor leave a carrier to those they wait for")
    void checkCarriersLeftToOtherVirtualThreads() throws Exception {
        // Given: more threads waiting than there are carriers, each holding a monitor as a server answering may do
        int bodies = 2 * Runtime.getRuntime().availableProcessors();
        List<Future<Boolean>> waiting = new ArrayList<>();
        try (ExecutorService threads = newVirtualThreadPerTaskExecutor()) {
            for (int body = 0; body < bodies; body++) {
                HandOver other = new HandOver();
                CountDownLatch running = new CountDownLatch(1);
                threads.submit(() -> other.run(() -> {
                    running.countDown();
                    assertDoesNotThrow(() -> Thread.sleep(100));
                }));
                waiting.add(threads.submit(() -> {
                    running.await();
                    synchronized (running) {
                        return other.await();
                    }
                }));
            }

            // Then: none gave up
            for (Future<Boolean> thread : waiting) {
                assertTrue(thread.get());
            }
        }
    }

}
