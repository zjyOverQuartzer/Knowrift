package app.knowrift.adapter.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class WorkerHelloTest {
    private static final String HELLO = """
            {"protocolVersion":"1.0","type":"hello","workerInstanceId":"自检","capabilities":[]}
            """.strip();

    @Test
    void acceptsTheOfflineProbeWithoutClaimingCapabilities() {
        var hello = WorkerHello.parse(HELLO);
        assertEquals("自检", hello.workerInstanceId());
        assertTrue(hello.capabilities().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"type\":\"hello\",%s", "{\"extra\":true,%s", "%s{}", "%s trailing"
    })
    void rejectsAmbiguousJson(String template) {
        String body = template.formatted(template.startsWith("{") ? HELLO.substring(1) : HELLO);
        var error = assertThrows(IllegalArgumentException.class, () -> WorkerHello.parse(body));
        assertFalse(error.getMessage().contains("自检"));
    }

    @Test
    void rejectsWrongOperationVersionAndNonStringValues() {
        for (var invalid : new String[]{HELLO.replace("hello", "ready"), HELLO.replace("1.0", "2.0"),
                HELLO.replace("[]", "[1]"), HELLO.replace("\"自检\"", "1"), HELLO.replace("自检", "")}) {
            assertThrows(IllegalArgumentException.class, () -> WorkerHello.parse(invalid));
        }
    }
}
