package com.chavaillaz.jakarta.rs.internal;

import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;

import org.jspecify.annotations.Nullable;

/**
 * Handing over of a captured body, done once by whichever thread gets there first, the one reading the body or the one
 * answering its request for example, and which another thread can wait for.
 */
final class HandOver {

    /**
     * Number of nanoseconds a thread waits at most, as the body may never be handed over: one of its filters could need
     * what the waiting thread holds, a lock for example.
     */
    private static final long MAXIMUM_WAIT = SECONDS.toNanos(1);

    private @Nullable Thread runner;
    private boolean done;

    /**
     * Hands the body over, unless it was already, or another thread is doing it.
     *
     * @param action What hands the body over
     */
    void run(Runnable action) {
        synchronized (this) {
            if (runner != null) {
                return;
            }
            runner = Thread.currentThread();
        }
        try {
            action.run();
        } finally {
            end();
        }
    }

    /**
     * Lets the waiting threads go on, the body being handed over by now, whatever is left to do for the action.
     */
    synchronized void end() {
        done = true;
        notifyAll();
    }

    /**
     * Waits for the thread handing the body over, a second at most, unless it is the current one. An interruption does
     * not shorten that, and is left to whatever runs next.
     *
     * @return {@code false} if the body is still not handed over after a second, {@code true} otherwise
     */
    synchronized boolean await() {
        if (runner == Thread.currentThread()) {
            return true;
        }
        long deadline = System.nanoTime() + MAXIMUM_WAIT;
        boolean interrupted = false;
        try {
            for (long remaining = MAXIMUM_WAIT; !done && remaining > 0; remaining = deadline - System.nanoTime()) {
                try {
                    // A server may hold a monitor while it answers, which pins a virtual thread until Java 24: the
                    // scheduler adds a carrier for as long as such a wait lasts, but not for a latch or a lock
                    NANOSECONDS.timedWait(this, remaining);
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            return done;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

}
