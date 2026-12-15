package app.knowrift.bootstrap;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SelfCheckTest {
    private final ApplicationConfiguration config = new ApplicationConfiguration();

    @Test
    void simulatesOnlyTheFixedProbe() {
        var port = config.modelPort("simulated");
        assertDoesNotThrow(config.selfCheckRunner(port)::check);
        assertThrows(IllegalArgumentException.class, () -> port.complete("anything else"));
    }

    @Test
    void refusesUnknownModeAndUnexpectedResponse() {
        assertThrows(IllegalArgumentException.class, () -> config.modelPort("remote"));
        assertThrows(IllegalStateException.class, config.selfCheckRunner(prompt -> "wrong")::check);
    }
}
