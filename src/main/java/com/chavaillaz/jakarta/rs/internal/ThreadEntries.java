package com.chavaillaz.jakarta.rs.internal;

import java.util.Map;

import org.jspecify.annotations.Nullable;

import com.chavaillaz.jakarta.rs.LoggedFeature;
import com.chavaillaz.jakarta.rs.mdc.MdcPropagation;

/**
 * Tells which request {@link LoggedFeature} logs the current thread carries: the one that started on it last, or
 * the one it is lent the MDC entries of. A task {@link MdcPropagation} gives the context map of another request
 * carries a view of the entries of that one meanwhile.
 * <p>
 * The request is known by the map its MDC entries are recorded in, which holds plain strings: it cannot pin the
 * class loader of the application on a pooled thread.
 */
public final class ThreadEntries {

    private static final ThreadLocal<@Nullable Map<String, String>> entries = new ThreadLocal<>();

    private ThreadEntries() {
        // Utility class
    }

    /**
     * Gets the entries of the request the current thread carries.
     *
     * @return The map the entries of that request are recorded in, {@code null} if the thread carries none
     */
    public static @Nullable Map<String, String> get() {
        return entries.get();
    }

    /**
     * Sets the entries of the request the current thread carries from now on.
     *
     * @param carried The map the entries of that request are recorded in, {@code null} to carry none
     */
    public static void set(@Nullable Map<String, String> carried) {
        if (carried == null) {
            entries.remove();
        } else {
            entries.set(carried);
        }
    }

}
