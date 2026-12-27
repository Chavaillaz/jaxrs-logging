package com.chavaillaz.jakarta.rs.internal;

import static com.chavaillaz.jakarta.rs.internal.LoggingGuard.report;
import static com.chavaillaz.jakarta.rs.internal.LoggingGuard.safely;
import static org.apache.commons.lang3.exception.ExceptionUtils.rethrow;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.chavaillaz.jakarta.rs.AbstractFilterTest;

@DisplayName("Logging guard")
class LoggingGuardTest extends AbstractFilterTest {

    private static final Logger log = LoggerFactory.getLogger(LoggingGuardTest.class);

    static Stream<Throwable> failures() {
        return Stream.of(
                new IllegalStateException("Not loaded"),
                new StackOverflowError(),
                new NoClassDefFoundError("com/company/Settings"),
                new AssertionError("No user"));
    }

    static Stream<Error> fatalErrors() {
        return Stream.of(new OutOfMemoryError("Java heap space"), new InternalError("Unsafe access"));
    }

    @ParameterizedTest
    @MethodSource("failures")
    @DisplayName("Check a logging action failing with an exception or an error is reported and swallowed")
    void checkFailureSwallowed(Throwable failure) {
        // When
        safely(log, "Unable to run", () -> rethrow(failure));
        String value = safely(log, "Unable to get", () -> rethrow(failure), "fallback");

        // Then
        assertEquals("fallback", value);
        assertSame(failure, listAppender.findFirstMessage("Unable to run").getThrown());
        assertSame(failure, listAppender.findFirstMessage("Unable to get").getThrown());
    }

    @ParameterizedTest
    @MethodSource("fatalErrors")
    @DisplayName("Check an error the JVM may not recover from goes through")
    void checkFatalErrorThrown(Error error) {
        // When, then
        assertSame(error, assertThrows(Error.class, () -> safely(log, "Unable to run", () -> rethrow(error))));
        assertSame(error, assertThrows(Error.class, () -> safely(log, "Unable to get", () -> rethrow(error), "fallback")));
        assertNull(listAppender.findFirstMessage("Unable to"));
    }

    @ParameterizedTest
    @MethodSource("failures")
    @DisplayName("Check a failure that cannot be reported is swallowed all the same")
    void checkFailureToReportSwallowed(Throwable failure) {
        // Given
        Logger failing = mock(Logger.class);
        doThrow(failure).when(failing).error(any(), any(Throwable.class));

        // When, then
        assertDoesNotThrow(() -> report(failing, "Unable to run", new IllegalStateException("Not loaded")));
    }

}
