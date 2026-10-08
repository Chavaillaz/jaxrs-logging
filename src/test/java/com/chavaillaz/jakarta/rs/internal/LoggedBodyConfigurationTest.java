package com.chavaillaz.jakarta.rs.internal;

import static com.chavaillaz.jakarta.rs.LoggedBody.LogType.LOG;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Logged body configuration")
class LoggedBodyConfigurationTest {

    @Test
    @DisplayName("Check a limit below -1 is rejected as the configuration is created, no limit and zero accepted")
    void checkLimitChecked() {
        assertThrows(IllegalArgumentException.class, () -> new LoggedBodyConfiguration(Set.of(LOG), -2, List.of()));
        assertDoesNotThrow(() -> new LoggedBodyConfiguration(Set.of(LOG), -1, List.of()));
        assertDoesNotThrow(() -> new LoggedBodyConfiguration(Set.of(LOG), 0, List.of()));
    }

}
