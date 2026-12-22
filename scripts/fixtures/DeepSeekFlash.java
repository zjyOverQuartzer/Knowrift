package app.knowrift.adapter.agent.springai;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import tools.jackson.databind.json.JsonMapper;

/** Offline desktop verifier. This class is never used by the production build. */
public final class DeepSeekFlash {
    private static final JsonMapper JSON = new JsonMapper();
    public record Reply(String text, int inputTokens, int outputTokens) {}
    public static Reply send(String credential, String prompt) throws IOException {
        if (!"knowrift-offline-fixture-key".equals(credential)) throw new IOException("OFFLINE_FIXTURE_KEY_REQUIRED");
        var request = JSON.readTree(prompt);
        String task = request.path("task").asText();
        Files.writeString(Path.of(System.getenv("KNOWRIFT_OFFLINE_MODEL_LOG")), task + "\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        String data = request.path("data").asText();
        var response = JSON.createObjectNode();
        switch (task) {
            case "INTERVIEW_START" -> response.putArray("questions")
                    .add("如何解释连接池的作用？").add("连接耗尽时如何排查？").add("怎样选择连接池大小？");
            case "INTERVIEW_ANSWER" -> response.put("feedback","已说明基本思路。")
                    .put("suggestion","请给出具体场景。").put("follow",
                            request.path("answer").asText().equals("复用连接") ? "为什么要复用？" : "");
            case "EXTRACT_BATCH" -> {
                var points = response.putArray("points");
                for (String line : data.lines().toList()) {
                    if (!line.startsWith("- ") || !line.endsWith("。")) continue;
                    points.addObject().put("title",line.substring(2,line.indexOf('：'))).put("quote",line.substring(2));
                }
                if (points.isEmpty()) throw new IOException("EMPTY_FIXTURE");
            }
            case "QUESTION" -> response.put("question", "请说明" + JSON.readTree(data).path("title").asText() + "的规则？");
            case "EVALUATE" -> {
                var answer = JSON.readTree(data).path("confirmedAnswer").asText();
                response.put("status","SUPPORTED").put("detail","离线夹具评价").put("quote",answer)
                        .put("start",0).put("end",answer.length());
            }
            default -> throw new IOException("UNEXPECTED_OFFLINE_TASK");
        }
        return new Reply(response.toString(),10,10);
    }
}
