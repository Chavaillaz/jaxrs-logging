package com.chavaillaz.jakarta.rs.internal;

import java.util.ArrayList;
import java.util.List;

/**
 * Values of a header this library put the identifier of a request in: a list as any other, holding the string whoever
 * reads the header expects, but whose type tells that identifier from one the application set. The headers can serve
 * again: those of a response the application keeps in a constant, or those of an {@code Invocation} it executes again.
 */
public final class OwnRequestId extends ArrayList<Object> {

    /**
     * Creates the values of a header holding the given identifier.
     *
     * @param requestId The identifier of the request
     */
    public OwnRequestId(String requestId) {
        super(List.of(requestId));
    }

    /**
     * Indicates whether the list was left as it was put, as setting a header changes its list in place in some
     * containers.
     *
     * @return {@code true} if the header holds the identifier put there, {@code false} if the application set it
     */
    public boolean isUntouched() {
        return modCount == 0;
    }

}
