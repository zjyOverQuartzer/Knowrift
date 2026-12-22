package app.knowrift.adapter.agent.springai;

import java.io.IOException;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

public final class DeepSeekFlash {
    private static final URI ENDPOINT = URI.create("https://api.deepseek.com/chat/completions");
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final String SYSTEM = "严格按照输入 JSON 的 task 和 instruction 输出 JSON。EXTRACT 和 EVALUATE 必须引用整个原文或完整 confirmedAnswer，起点从 0 开始，end 为 UTF-16 长度。QUESTION 只问一个问题。PROBE 返回 {\"ok\":true}。";
    private static final ProxySelector DIRECT = new ProxySelector() {
        public List<Proxy> select(URI uri) { return List.of(Proxy.NO_PROXY); }
        public void connectFailed(URI uri, SocketAddress address, IOException error) { }
    };
    private DeepSeekFlash() { }
    private static final HttpClient CLIENT = HttpClient.newBuilder().proxy(DIRECT)
            .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(10)).build();
    public record Reply(String text, int inputTokens, int outputTokens) { }

    public static Reply send(String credential, String prompt) throws IOException {
        HttpRequest request = request(credential, prompt);
        try {
            var response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) throw new IOException("HTTP_" + response.statusCode());
            return parse(response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Model request interrupted");
        } catch (RuntimeException | IOException e) {
            String code = e.getMessage();
            if (e instanceof InvalidReply || code != null && code.matches("HTTP_[0-9]{3}")) throw new IOException(code);
            throw new IOException(e instanceof javax.net.ssl.SSLException ? "TLS_FAILED" :
                    e instanceof java.net.http.HttpTimeoutException ? "TIMEOUT" :
                    e instanceof java.net.ConnectException ? "CONNECT_FAILED" : "INVALID_OR_MISSING_RESPONSE");
        }
    }

    static HttpRequest request(String credential, String prompt) throws IOException {
        if (credential == null || !credential.matches("[A-Za-z0-9_-]{1,256}") || prompt == null
                || prompt.getBytes(StandardCharsets.UTF_8).length > 8192) throw new IOException("Invalid model request");
        try {
            if (!JSON.readTree(prompt).isObject()) throw new IOException("Invalid model request");
            String body = JSON.writeValueAsString(Map.of("model", "deepseek-flash", "messages", List.of(
                    Map.of("role", "system", "content", SYSTEM), Map.of("role", "user", "content", prompt)),
                    "response_format", Map.of("type", "json_object"), "thinking", Map.of("type", "disabled"),
                    "temperature", 0, "max_tokens", 512, "stream", false));
            return HttpRequest.newBuilder(ENDPOINT).timeout(Duration.ofSeconds(60))
                    .header("Authorization", "Bearer " + credential).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
        } catch (RuntimeException e) { throw new IOException("MODEL_REQUEST_BUILD_FAILED"); }
    }

    private static final class InvalidReply extends IOException {
        InvalidReply(String code) { super(code); }
    }

    static Reply parse(String body) throws IOException {
        try {
            JsonNode root = JSON.readTree(body);
            JsonNode choices = root.path("choices"), usage = root.path("usage");
            if (!choices.isArray() || choices.size() != 1) throw new InvalidReply("MODEL_CHOICES_INVALID");
            String finish=choices.get(0).path("finish_reason").stringValue("");
            if ("length".equals(finish)) throw new InvalidReply("MODEL_OUTPUT_TRUNCATED");
            if (!"stop".equals(finish)) throw new InvalidReply("MODEL_FINISH_INVALID");
            JsonNode content = choices.get(0).path("message").path("content");
            JsonNode input = usage.path("prompt_tokens"), output = usage.path("completion_tokens");
            if (!content.isString() || content.stringValue("").isBlank()) throw new InvalidReply("MODEL_CONTENT_EMPTY");
            if (!input.isIntegralNumber() || !output.isIntegralNumber()
                    || !input.canConvertToInt() || !output.canConvertToInt() || input.asInt() <= 0 || output.asInt() <= 0
                    || input.asInt() > 16384 || output.asInt() > 512)
                throw new InvalidReply("MODEL_USAGE_INVALID");
            String text = content.stringValue();
            final JsonNode result;
            try { result=JSON.readTree(text); }
            catch (tools.jackson.core.JacksonException invalid) { throw new InvalidReply("MODEL_JSON_INVALID"); }
            if (result == null || !result.isObject()) throw new InvalidReply("MODEL_JSON_NOT_OBJECT");
            return new Reply(text, input.asInt(), output.asInt());
        } catch (RuntimeException e) { throw new InvalidReply("MODEL_ENVELOPE_INVALID"); }
    }
}
