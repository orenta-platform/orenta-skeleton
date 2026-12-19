package ch.orenta.maintainer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Map;
import org.junit.jupiter.api.Test;

class RequiredEnvTest {

    @Test
    void presentValueIsReturned() {
        assertEquals("/srv/example/secrets", RequiredEnv.get("X", Map.of("X", "/srv/example/secrets")::get));
    }

    @Test
    void missingValueFailsAndNamesTheVariable() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> RequiredEnv.get("X", Map.<String, String>of()::get));
        assertEquals("required environment variable X is missing or blank", e.getMessage());
    }

    @Test
    void blankValueFailsWithoutPrintingTheValue() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> RequiredEnv.get("X", Map.of("X", "  ")::get));
        assertFalse(e.getMessage().contains("  "));
    }
}
