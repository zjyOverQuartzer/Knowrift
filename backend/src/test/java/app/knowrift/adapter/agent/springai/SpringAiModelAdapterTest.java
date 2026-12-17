package app.knowrift.adapter.agent.springai;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import static org.junit.jupiter.api.Assertions.*;

class SpringAiModelAdapterTest {
    @Test
    void sendsOnePromptAndExtractsTheAssistantText() {
        var calls = new AtomicInteger();
        var adapter = new SpringAiModelAdapter(prompt -> {
            calls.incrementAndGet();
            assertEquals("知隙测试", prompt.getContents());
            return new ChatResponse(List.of(new Generation(new AssistantMessage("已收到"))));
        });
        assertEquals("已收到", adapter.complete("知隙测试"));
        assertEquals(1, calls.get());
    }

    @Test
    void rejectsMissingInputBeforeDispatch() {
        var adapter = new SpringAiModelAdapter(prompt -> fail("Unexpected dispatch"));
        assertThrows(IllegalArgumentException.class, () -> adapter.complete(" "));
    }

    @Test
    void rejectsAmbiguousCompletions() {
        var first = new Generation(new AssistantMessage("first"));
        var adapter = new SpringAiModelAdapter(prompt -> new ChatResponse(List.of(first, first)));
        assertThrows(IllegalStateException.class, () -> adapter.complete("ping"));
    }

    @Test
    void rejectsMissingOutput() {
        var adapter = new SpringAiModelAdapter(prompt -> new ChatResponse(List.of()));
        assertThrows(IllegalStateException.class, () -> adapter.complete("ping"));
    }
}
