package app.knowrift.adapter.runtime;

import java.util.List;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Maps a single decoded 1.0 hello body. This is not evidence of readiness or instance identity. */
record WorkerHello(String workerInstanceId, List<String> capabilities) {
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    WorkerHello {
        capabilities = List.copyOf(capabilities);
    }

    static WorkerHello parse(String body) {
        JsonNode message;
        try {
            message = JSON.readTree(body);
        } catch (JacksonException invalid) {
            // Parser diagnostics can contain payload excerpts.
            throw new IllegalArgumentException("Invalid worker JSON");
        }
        if (message == null || !message.isObject() || message.size() != 4
                || !"1.0".equals(message.path("protocolVersion").stringValue(null))
                || !"hello".equals(message.path("type").stringValue(null))
                || !nonemptyText(message.path("workerInstanceId"))
                || !message.path("capabilities").isArray()
                || !message.path("capabilities").values().stream().allMatch(WorkerHello::nonemptyText)) {
            throw new IllegalArgumentException("Invalid worker hello");
        }
        return new WorkerHello(message.get("workerInstanceId").stringValue(),
                message.get("capabilities").values().stream().map(JsonNode::stringValue).toList());
    }

    private static boolean nonemptyText(JsonNode value) {
        return value.isString() && !value.stringValue().isEmpty();
    }
}
