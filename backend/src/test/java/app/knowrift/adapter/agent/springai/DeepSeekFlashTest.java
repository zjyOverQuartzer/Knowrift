package app.knowrift.adapter.agent.springai;

import static org.junit.jupiter.api.Assertions.*;
import java.io.IOException;
import org.junit.jupiter.api.Test;

class DeepSeekFlashTest {
    @Test void fixedDestinationAndLimits() throws Exception {
        var r = DeepSeekFlash.request("fake","{}");
        assertEquals("https://api.deepseek.com/chat/completions", r.uri().toString());
        assertThrows(IOException.class, () -> DeepSeekFlash.request("fake", "文".repeat(3000)));
        assertThrows(IOException.class, () -> DeepSeekFlash.request("bad\nkey","{}"));
    }

    @Test void requiresCompleteResponseAndUsage() throws Exception {
        String body = """
                {"choices":[{"finish_reason":"stop","message":{"content":"{}"}}],
                 "usage":{"prompt_tokens":123,"completion_tokens":12}}
                """;
        assertEquals(123, DeepSeekFlash.parse(body).inputTokens());
        assertThrows(IOException.class, () -> DeepSeekFlash.parse(body.replace("stop","length")));
        assertThrows(IOException.class, () -> DeepSeekFlash.parse(body.replace("usage","ignored")));
        assertThrows(IOException.class, () -> DeepSeekFlash.parse(body + "{}"));
    }
}
