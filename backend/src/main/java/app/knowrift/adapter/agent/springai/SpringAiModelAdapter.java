package app.knowrift.adapter.agent.springai;

import app.knowrift.agent.port.ModelPort;
import java.util.List;
import java.util.Objects;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

public final class SpringAiModelAdapter implements ModelPort {
    private final ChatModel model;

    SpringAiModelAdapter(ChatModel model) {
        this.model = Objects.requireNonNull(model);
    }

    public static ModelPort forCompletion(ModelPort receiver) {
        Objects.requireNonNull(receiver);
        return new SpringAiModelAdapter(prompt -> new ChatResponse(List.of(
                new Generation(new AssistantMessage(receiver.complete(prompt.getContents()))))));
    }

    public static ModelPort forLocalFixture(ModelPort receiver) {
        return forCompletion(receiver);
    }

    public static ModelPort forSelfCheck() {
        return new SpringAiModelAdapter(prompt -> {
            if (!"ping".equals(prompt.getContents())) {
                throw new IllegalArgumentException("Only the self-check input is supported");
            }
            return new ChatResponse(List.of(new Generation(new AssistantMessage("pong"))));
        });
    }

    @Override
    public String complete(String prompt) {
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("Missing prompt");
        }
        ChatResponse response = model.call(new Prompt(prompt));
        if (response == null || response.getResults() == null || response.getResults().size() != 1) {
            throw new IllegalStateException("Expected one model response");
        }
        Generation result = response.getResult();
        String text = result == null || result.getOutput() == null ? null : result.getOutput().getText();
        if (text == null || text.isBlank()) {
            throw new IllegalStateException("Empty model response");
        }
        return text;
    }
}
