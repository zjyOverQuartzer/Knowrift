package app.knowrift.adapter.workspace;

import app.knowrift.adapter.agent.springai.DeepSeekFlash;
import app.knowrift.adapter.agent.springai.SpringAiModelAdapter;
import app.knowrift.agent.ShortMarkdownCheck;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.DriverManager;
import java.util.Map;
import tools.jackson.databind.json.JsonMapper;

/** Manual integration test. No project content, user-entered prompts, or renderer access. */
public final class SyntheticBatchMain {
    private static final JsonMapper JSON = new JsonMapper();
    private static final String BATCH = "deepseek-synthetic-5cny-v1";
    private static final Path HOME = Path.of(System.getenv("LOCALAPPDATA"),"KnowriftDemo");
    private static final Path REPORT = Path.of("../artifacts/M1-03",BATCH,"receipts.jsonl");
    private static final String[] TASKS = {"PROBE","EXTRACT","QUESTION","EVALUATE","EXTRACT","QUESTION","EVALUATE"};
    private int index;
    private String key;
    private String reference;

    private static String config() throws Exception {
        var file = HOME.resolve("m1-local-fixture/knowrift.sqlite3");
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + file.toUri().toASCIIString() + "?mode=ro");
             var stmt = c.createStatement(); var rows = stmt.executeQuery("""
             SELECT credential_ref FROM service_config_version
             WHERE service_id='dialogue' AND active=1 AND provider='DeepSeek'
               AND version=1 AND credential_version=1 AND endpoint='https://api.deepseek.com'
               AND model_name='deepseek-flash'
             """)) {
            if (!rows.next() || !rows.getString(1).matches("[a-f0-9]{32}")) throw new IOException("CONFIG_CHANGED");
            return rows.getString(1);
        }
    }

    private static void log(Object event) throws IOException {
        Files.writeString(REPORT, JSON.writeValueAsString(event) + "\n", StandardOpenOption.APPEND, StandardOpenOption.SYNC);
    }

    private String complete(String prompt) {
        String task = JSON.readTree(prompt).path("task").stringValue("");
        if (index >= TASKS.length || !TASKS[index].equals(task)) throw new IllegalStateException();
        String id = BATCH + "-" + (++index) + "-" + task;
        try {
            if (!reference.equals(config())) throw new IOException("CONFIG_CHANGED");
            var request = JSON.readTree(prompt);
            if (task.equals("EXTRACT") || task.equals("EVALUATE")) {
                String data = request.path("data").stringValue();
                String quote = task.equals("EXTRACT") ? data : JSON.readTree(data).path("confirmedAnswer").stringValue();
                prompt = request.asObject().put("instruction",request.path("instruction").stringValue()
                        + " Quote the whole " + (task.equals("EXTRACT") ? "source" : "confirmedAnswer")
                        + " exactly. start=0, end=" + quote.length() + ". Respond in Chinese.").toString();
            }
            if (prompt.getBytes(StandardCharsets.UTF_8).length > 8192) throw new IOException("PROMPT_LIMIT");
            IntegrationBudget.reserve(HOME.resolve("first-release-cny.jsonl"),id,IntegrationBudget.FLASH_HOLD);
            log(Map.of("id",id,"state","RESERVED","configVersion",1,"model","deepseek-flash",
                    "inputDigest",ImportFiles.sha(prompt.getBytes(StandardCharsets.UTF_8))));
            var reply = DeepSeekFlash.send(key,prompt);
            log(Map.of("id",id,"state","RECEIVED","input",reply.inputTokens(),"output",reply.outputTokens(),
                    "peakMicroCny",2L*reply.inputTokens()+8L*reply.outputTokens()));
            return reply.text();
        } catch (Exception failure) {
            String code = failure.getMessage();
            if (code == null || !code.matches("[A-Z0-9_]{3,40}")) code = "DISPATCH_FAILED";
            try { log(Map.of("id",id,"state",code)); } catch (IOException ignored) { }
            throw new IllegalStateException("Batch stopped");
        }
    }

    private void run() throws Exception {
        var port = SpringAiModelAdapter.forCompletion(this::complete);
        if (!JSON.readTree(port.complete("{\"task\":\"PROBE\",\"instruction\":\"Return JSON {\\\"ok\\\":true}\"}"))
                .path("ok").asBoolean(false)) throw new IllegalStateException();
        var samples = new String[][] {
            {"# 栈\n\n栈按后进先出的顺序取出元素。", "栈中最后放入的元素最先取出。"},
            {"# 队列\n\n普通队列按先进先出的顺序取出元素。", "普通队列里，最后进入的元素最先出来。"}
        };
        for (var sample : samples) {
            var check = new ShortMarkdownCheck(port,sample[0]);
            var result = check.evaluate(sample[1]);
            log(Map.of("state","VERIFIED_QUOTES","source",check.source(),"question",check.prompt(),
                    "answer",result.evidence(),"status",result.status(),"detail",result.detail()));
        }
        log(Map.of("state","COMPLETE","calls",index));
    }

    public static void main(String[] args) throws Exception {
        if (!BATCH.equals(System.getenv("KNOWRIFT_APPROVED_BATCH"))) throw new IllegalStateException();
        var test = new SyntheticBatchMain();
        test.reference = config();
        Files.createDirectories(REPORT.getParent());
        Files.createFile(REPORT);
        System.out.println("READY " + test.reference);
        System.out.flush();
        test.key = new java.io.BufferedReader(new java.io.InputStreamReader(System.in,StandardCharsets.US_ASCII)).readLine();
        if (test.key == null || test.key.isBlank()) throw new IllegalStateException();
        try { test.run(); }
        catch (RuntimeException e) {
            log(Map.of("state","STOPPED","at",test.index));
            throw new IllegalStateException("Synthetic check stopped");
        } finally { test.key = null; }
    }
}
