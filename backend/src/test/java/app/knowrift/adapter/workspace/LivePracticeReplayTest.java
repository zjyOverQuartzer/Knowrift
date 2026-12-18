package app.knowrift.adapter.workspace;

import static org.junit.jupiter.api.Assertions.*;
import app.knowrift.adapter.agent.springai.DeepSeekFlash;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Replayable M2 practice checks using only a stub Sender and a temporary budget ledger. */
class LivePracticeReplayTest {
    private static final String DIGEST_SOURCE = "规则原文";

    @Test void outOfOrderEvaluationAndDuplicateReplayKeepOneAdoptedVersion(@TempDir Path root) throws Exception {
        var db = fixture(root, "out-of-order.sqlite3");
        var calls = new AtomicInteger();
        LivePractice.Sender sender = (key, prompt) -> new DeepSeekFlash.Reply(switch (calls.incrementAndGet()) {
            case 1 -> "{\"title\":\"规则\",\"quote\":\"规则原文\",\"start\":0,\"end\":4}";
            case 2 -> "{\"question\":\"原题？\"}";
            case 3 -> "{\"status\":\"INCORRECT\",\"detail\":\"首答错误\",\"quote\":\"错答\",\"start\":0,\"end\":2}";
            case 4 -> "{\"status\":\"SUPPORTED\",\"detail\":\"复核通过\",\"quote\":\"错答\",\"start\":0,\"end\":2}";
            default -> throw new AssertionError("unexpected request " + calls.get());
        }, 10, 10);
        var service = service(db, root, sender);
        var frame = frame();
        var preview = service.run(frame);
        frame.put("confirmed", true).put("digest", digest(preview));

        frame.put("action", "question").put("answer", "").put("requestId", "a".repeat(32));
        assertNotNull(service.run(frame).get("question"));
        assertEquals(2, calls.get());
        assertEquals("PRACTICE_FAILED", service.run(frame.put("action", "follow").put("answer", "")).get("code"));
        assertEquals("INVALID_SETTINGS_REQUEST", service.run(frame.put("action", "reassess").put("answer", "提前复核")).get("code"));
        assertEquals(2, calls.get());

        frame.put("action", "evaluate").put("answer", "错答").put("requestId", "b".repeat(32));
        var first = service.run(frame);
        assertEquals("INCORRECT", json(first.get("result")).path("status").asString());

        // Reordering the same evaluation with a fresh request id must return the adopted result without calling the model again.
        var duplicate = service.run(frame.put("requestId", "c".repeat(32)));
        assertEquals("INCORRECT", json(duplicate.get("result")).path("status").asString());
        assertEquals(3, calls.get());

        frame.put("action", "reassess").put("answer", "请复核").put("requestId", "d".repeat(32));
        var reassess = service.run(frame);
        assertNotNull(reassess.get("reviewDraft"));
        assertEquals("INCORRECT", json(reassess.get("result")).path("status").asString());
        assertNull(reassess.get("reassessment"));
        assertEquals(4, calls.get());

        // A duplicate reassess before the review is saved must only return the pending review draft.
        var duplicateReassess = service.run(frame.put("requestId", "e".repeat(32)));
        assertEquals("d".repeat(32), json(duplicateReassess.get("reviewDraft")).path("token").asString());
        assertEquals(4, calls.get());
        assertEquals(1, count(db, "SELECT count(*) FROM material_command_receipt WHERE operation='practice.reviewDraft'"));

        var saved = service.run(frame.put("action", "save-review").put("answer", "d".repeat(32)).put("requestId", "f".repeat(32)));
        assertEquals("SUPPORTED", json(saved.get("reassessment")).path("status").asString());
        assertEquals("SUPPORTED", json(saved.get("result")).path("status").asString());
        String adopted;
        try (var c = db.connect(); var sql = c.createStatement();
             var rows = sql.executeQuery("SELECT eid FROM adoption ORDER BY rowid DESC LIMIT 1")) {
            assertTrue(rows.next());
            adopted = rows.getString(1);
        }
        assertEquals(adopted, first(db, "SELECT eid FROM evaluation ORDER BY rowid DESC LIMIT 1"));
        assertEquals(1, count(db, "SELECT count(*) FROM adoption"));
        assertEquals(1, count(db, "SELECT count(*) FROM progress"));
        assertEquals(1, count(db, "SELECT count(*) FROM advancement"));
        assertEquals(2, count(db, "SELECT count(*) FROM evaluation"));
        assertEquals(1, count(db, "SELECT count(*) FROM answer"));
        assertEquals(1, count(db, "SELECT count(*) FROM attempt WHERE state='COMPLETED'"));
        assertEquals(1, count(db, "SELECT count(*) FROM interaction"));
        assertTrue(first(db, "SELECT response_json FROM material_command_receipt WHERE operation='practice.result'").contains("INCORRECT"));

        // A late replay of the old evaluate request cannot overwrite the newer adopted review.
        frame.put("action", "evaluate").put("answer", "错答").put("requestId", "7".repeat(32));
        var late = service.run(frame);
        assertEquals("SUPPORTED", json(late.get("result")).path("status").asString());
        assertEquals("SUPPORTED", json(late.get("reassessment")).path("status").asString());
        assertEquals(4, calls.get());
        assertEquals(adopted, first(db, "SELECT eid FROM adoption"));
        assertEquals(2, count(db, "SELECT count(*) FROM evaluation"));
        assertEquals("PRACTICE_FAILED", service.run(frame.put("action", "save-review").put("answer", "d".repeat(32))).get("code"));
        assertEquals(2, count(db, "SELECT count(*) FROM evaluation"));

        var history = new JsonMapper().valueToTree(service.run(frame.put("action", "history").put("index", 0)));
        assertEquals(1, history.at("/items/0/done").asInt());
        assertEquals(1, history.at("/items/0/correct").asInt());
        assertEquals(1, history.at("/items/0/metrics/supportedQuestionRate/numerator").asInt());
        assertEquals(1, history.at("/items/0/metrics/supportedQuestionRate/denominator").asInt());
    }

    @Test void savedCheckpointSurvivesFailedRetryAndLateReplay(@TempDir Path root) throws Exception {
        var db = fixture(root, "save-retry.sqlite3");
        var ledger = root.resolve("budget");
        var calls = new AtomicInteger();
        LivePractice.Sender sender = (key, prompt) -> switch (calls.incrementAndGet()) {
            case 1 -> new DeepSeekFlash.Reply("{\"title\":\"规则\",\"quote\":\"规则原文\",\"start\":0,\"end\":4}", 10, 10);
            case 2 -> new DeepSeekFlash.Reply("{\"question\":\"原题？\"}", 10, 10);
            case 3 -> throw new IOException("NETWORK_DOWN");
            case 4 -> new DeepSeekFlash.Reply("{\"status\":\"INCORRECT\",\"detail\":\"首答错误\",\"quote\":\"错答\",\"start\":0,\"end\":2}", 10, 10);
            default -> throw new AssertionError("unexpected request " + calls.get());
        };
        var service = service(db, root, sender);
        var frame = frame();
        var preview = service.run(frame);
        frame.put("confirmed", true).put("digest", digest(preview));
        frame.put("action", "question").put("answer", "").put("requestId", "a".repeat(32));
        service.run(frame);
        frame.put("action", "draft").put("answer", "我的草稿").put("requestId", "b".repeat(32)).put("elapsedMs", 500);
        var saved = service.run(frame);
        assertEquals("我的草稿", saved.get("draft"));
        String firstDraft = first(db, "SELECT did FROM draft WHERE state='SAVED'");
        String firstPosition = first(db, "SELECT position_json FROM draft WHERE did='" + firstDraft + "'");
        long firstElapsed = Long.parseLong(first(db, "SELECT elapsed_ms FROM draft WHERE did='" + firstDraft + "'"));
        assertEquals(500, firstElapsed);
        assertEquals(1, count(db, "SELECT count(*) FROM savepoint_record"));
        assertTrue(firstPosition.contains("\"phase\":\"PRESENTING\""));

        // First evaluation attempt reaches the stub model and fails; no partial canonical rows or receipt may appear.
        frame.put("action", "evaluate").put("answer", "错答").put("requestId", "c".repeat(32));
        var failed = service.run(frame);
        assertEquals("PRACTICE_FAILED", failed.get("code"));
        assertEquals(0, count(db, "SELECT count(*) FROM answer"));
        assertEquals(0, count(db, "SELECT count(*) FROM attempt"));
        assertEquals(0, count(db, "SELECT count(*) FROM evaluation"));
        assertEquals(0, count(db, "SELECT count(*) FROM adoption"));
        assertEquals(0, count(db, "SELECT count(*) FROM answer_receipt"));
        assertEquals(0, count(db, "SELECT count(*) FROM material_command_receipt WHERE operation='practice.result'"));
        assertEquals(1, count(db, "SELECT count(*) FROM draft"));
        assertEquals(firstPosition, first(db, "SELECT position_json FROM draft WHERE did='" + firstDraft + "'"));

        // The manual retry creates one new attempt and one new draft continued from the saved checkpoint.
        frame.put("requestId", "d".repeat(32));
        var retried = service.run(frame);
        assertEquals("INCORRECT", json(retried.get("result")).path("status").asString());
        assertEquals(4, calls.get());
        assertEquals(2, count(db, "SELECT count(*) FROM draft"));
        assertEquals(1, count(db, "SELECT count(*) FROM draft WHERE state='SAVED' AND did='" + firstDraft + "'"));
        assertEquals(firstPosition, first(db, "SELECT position_json FROM draft WHERE did='" + firstDraft + "'"));
        String secondDraft = first(db, "SELECT did FROM draft WHERE state='ACTIVE'");
        assertNotEquals(firstDraft, secondDraft);
        assertEquals("1", first(db, "SELECT count(*) FROM answer_receipt WHERE submit_key='dddddddddddddddddddddddddddddddd'"));
        assertEquals("0", first(db, "SELECT count(*) FROM answer_receipt WHERE submit_key='cccccccccccccccccccccccccccccccc'"));
        assertEquals(1, count(db, "SELECT count(*) FROM savepoint_record"));
        assertEquals(1, count(db, "SELECT count(*) FROM answer"));
        assertEquals(1, count(db, "SELECT count(*) FROM attempt WHERE state='COMPLETED'"));
        assertEquals(1, count(db, "SELECT count(*) FROM evaluation"));
        assertEquals(1, count(db, "SELECT count(*) FROM adoption"));
        assertEquals(1, count(db, "SELECT count(*) FROM advancement"));
        assertEquals(firstDraft, first(db, "SELECT did FROM savepoint_record"));
        assertNull(retried.get("draft"));

        // Replaying either the failed old request or the adopted request cannot add rows or call the model.
        frame.put("requestId", "c".repeat(32));
        var oldReplay = service.run(frame);
        assertEquals("INCORRECT", json(oldReplay.get("result")).path("status").asString());
        frame.put("requestId", "d".repeat(32));
        var adoptedReplay = service.run(frame);
        assertEquals("INCORRECT", json(adoptedReplay.get("result")).path("status").asString());
        assertEquals(4, calls.get());
        assertEquals(1, count(db, "SELECT count(*) FROM answer"));
        assertEquals(1, count(db, "SELECT count(*) FROM answer_receipt"));
        assertEquals(1, count(db, "SELECT count(*) FROM evaluation"));
        assertEquals(1, count(db, "SELECT count(*) FROM savepoint_record"));

        // A late draft action carrying a non-empty answer after evaluation is rejected and leaves the saved layer intact.
        assertEquals("PRACTICE_FAILED", service.run(frame.put("action", "draft").put("answer", "迟到草稿").put("requestId", "e".repeat(32))).get("code"));
        assertEquals(2, count(db, "SELECT count(*) FROM draft"));
        assertEquals(1, count(db, "SELECT count(*) FROM savepoint_record"));
        assertEquals(firstPosition, first(db, "SELECT position_json FROM draft WHERE did='" + firstDraft + "'"));
        assertEquals(4_800_000L, IntegrationBudget.remaining(ledger));
    }

    @Test void budgetExhaustionStopsDispatchAndKeepsLocalReadback(@TempDir Path root) throws Exception {
        var db = fixture(root, "budget.sqlite3");
        var ledger = root.resolve("budget");
        Files.createDirectories(root);
        IntegrationBudget.reserve(ledger, "seed-low", 4_950_000L);
        var calls = new AtomicInteger();
        var service = service(db, root, (key, prompt) -> {
            calls.incrementAndGet();
            throw new AssertionError("exhausted budget must not dispatch");
        });
        var frame = frame();
        var preview = service.run(frame);
        frame.put("confirmed", true).put("digest", digest(preview)).put("answer", "").put("requestId", "a".repeat(32));
        assertEquals(50_000L, preview.get("remaining"));
        assertEquals("BUDGET_EXHAUSTED", service.run(frame.put("action", "question")).get("code"));
        assertEquals(0, calls.get());
        assertEquals(0, count(db, "SELECT count(*) FROM material_command_receipt WHERE operation='practice.question'"));
        assertEquals(0, count(db, "SELECT count(*) FROM session"));
        assertEquals(0, count(db, "SELECT count(*) FROM question"));
        assertEquals(50_000L, IntegrationBudget.remaining(ledger));

        IntegrationBudget.reserve(ledger, "seed-exact", 50_000L);
        assertEquals(0L, IntegrationBudget.remaining(ledger));
        assertEquals("BUDGET_EXHAUSTED", service.run(frame.put("action", "question").put("requestId", "b".repeat(32))).get("code"));
        assertEquals(0, calls.get());
        assertEquals(0, count(db, "SELECT count(*) FROM material_command_receipt WHERE operation='practice.question'"));

        // Local preview and history stay readable when the budget cannot dispatch a new request.
        var localPreview = service.run(frame.put("action", "preview"));
        assertEquals(0L, localPreview.get("remaining"));
        assertNotNull(localPreview.get("digest"));
        var history = service.run(frame.put("action", "history").put("index", 0));
        assertTrue(((java.util.List<?>) history.get("items")).isEmpty());
        assertEquals(0, calls.get());
    }

    @Test void summaryThenReassessmentKeepsAdvancementUniqueAndVersionsSummary(@TempDir Path root) throws Exception {
        var db = fixture(root, "summary-review.sqlite3");
        var calls = new AtomicInteger();
        LivePractice.Sender sender = (key, prompt) -> new DeepSeekFlash.Reply(switch (calls.incrementAndGet()) {
            case 1 -> "{\"title\":\"规则\",\"quote\":\"规则原文\",\"start\":0,\"end\":4}";
            case 2 -> "{\"question\":\"原题？\"}";
            case 3 -> "{\"status\":\"INCORRECT\",\"detail\":\"首答错误\",\"quote\":\"错答\",\"start\":0,\"end\":2}";
            case 4 -> "{\"markdown\":\"# 总结 v1\"}";
            case 5 -> "{\"status\":\"SUPPORTED\",\"detail\":\"复核通过\",\"quote\":\"错答\",\"start\":0,\"end\":2}";
            default -> throw new AssertionError("unexpected request " + calls.get());
        }, 10, 10);
        var service = service(db, root, sender);
        var frame = frame();
        var preview = service.run(frame);
        frame.put("confirmed", true).put("digest", digest(preview)).put("answer", "");
        frame.put("action", "question").put("requestId", "a".repeat(32));
        service.run(frame);
        frame.put("action", "evaluate").put("answer", "错答").put("requestId", "b".repeat(32)).put("elapsedMs", 100);
        service.run(frame);
        frame.put("action", "summary").put("answer", "").put("requestId", "c".repeat(32));
        var summed = service.run(frame);
        assertEquals("# 总结 v1", json(summed.get("summary")).path("markdown").asString());
        String sid = first(db, "SELECT sid FROM session");
        assertEquals("SAVED", first(db, "SELECT state FROM draft WHERE sid='" + sid + "'"));
        assertEquals("ENDED", first(db, "SELECT json_extract(position_json,'$.presentation.phase') FROM draft WHERE sid='" + sid + "'"));
        assertEquals(1, count(db, "SELECT count(*) FROM summary_task WHERE state='SUCCEEDED'"));
        String v1Ref = first(db, "SELECT file_ref FROM summary_task");
        assertTrue(Files.exists(root.resolve("summaries").resolve(v1Ref)));
        assertEquals("# 总结 v1", Files.readString(root.resolve("summaries").resolve(v1Ref)));

        frame.put("action", "reassess").put("answer", "请复核").put("requestId", "d".repeat(32));
        var reassess = service.run(frame);
        assertNotNull(reassess.get("reviewDraft"));
        assertEquals("# 总结 v1", json(reassess.get("summary")).path("markdown").asString());
        var saved = service.run(frame.put("action", "save-review").put("answer", "d".repeat(32)).put("requestId", "e".repeat(32)));
        assertEquals("SUPPORTED", json(saved.get("reassessment")).path("status").asString());
        assertEquals("SUPPORTED", json(saved.get("result")).path("status").asString());
        assertEquals("# 总结 v1", json(saved.get("summary")).path("markdown").asString());
        assertEquals(5, calls.get());
        assertEquals(2, count(db, "SELECT count(*) FROM evaluation"));
        assertEquals(2, count(db, "SELECT count(*) FROM adoption"));
        assertEquals(2, count(db, "SELECT count(*) FROM progress"));
        assertEquals(1, count(db, "SELECT count(*) FROM advancement"));
        assertEquals(1, count(db, "SELECT count(*) FROM answer"));
        assertEquals(1, count(db, "SELECT count(*) FROM summary_task"));
        assertEquals(1, count(db, "SELECT count(*) FROM savepoint_record"));
        assertEquals("ACTIVE", first(db, "SELECT state FROM draft WHERE did<>'" + first(db, "SELECT did FROM draft WHERE state='SAVED'") + "'"));

        // Repeating the reassess after it has been adopted returns current state without another request or evaluation.
        frame.put("action", "reassess").put("answer", "再次复核").put("requestId", "f".repeat(32));
        var repeated = service.run(frame);
        assertEquals("SUPPORTED", json(repeated.get("reassessment")).path("status").asString());
        assertEquals(5, calls.get());
        assertEquals(2, count(db, "SELECT count(*) FROM evaluation"));
        assertEquals(1, count(db, "SELECT count(*) FROM advancement"));

        frame.put("action", "edit").put("answer", "# 总结 v2 修订").put("confirmed", true).put("digest", digest(preview));
        var edited = service.run(frame);
        assertEquals("# 总结 v2 修订", json(edited.get("summary")).path("markdown").asString());
        assertEquals(1, count(db, "SELECT count(*) FROM summary_task"));
        String v2Ref = first(db, "SELECT file_ref FROM summary_task");
        assertNotEquals(v1Ref, v2Ref);
        assertTrue(v2Ref.contains("-v2-"), v2Ref);
        assertEquals("# 总结 v1", Files.readString(root.resolve("summaries").resolve(v1Ref)));
        assertEquals("# 总结 v2 修订", Files.readString(root.resolve("summaries").resolve(v2Ref)));

        var restarted = service(WorkspaceDatabase.open(root.resolve("summary-review.sqlite3")), root, sender);
        var read = restarted.run(frame.put("action", "preview").put("index", 0));
        assertEquals("SUPPORTED", json(read.get("result")).path("status").asString());
        assertEquals("SUPPORTED", json(read.get("reassessment")).path("status").asString());
        assertEquals("# 总结 v2 修订", json(read.get("summary")).path("markdown").asString());
        var history = new JsonMapper().valueToTree(restarted.run(frame.put("action", "history").put("index", 0)));
        assertEquals(1, history.at("/items/0/done").asInt());
        assertEquals(1, history.at("/items/0/correct").asInt());
        assertEquals(1, history.at("/items/0/metrics/supportedQuestionRate/numerator").asInt());
        assertEquals(5, calls.get());
    }

    @Test void retestFlowReplaysOnceAndAggregatesCanonicalMetrics(@TempDir Path root) throws Exception {
        var db = fixture(root, "retest.sqlite3");
        var calls = new AtomicInteger();
        LivePractice.Sender sender = (key, prompt) -> new DeepSeekFlash.Reply(switch (calls.incrementAndGet()) {
            case 1 -> "{\"title\":\"规则\",\"quote\":\"规则原文\",\"start\":0,\"end\":4}";
            case 2 -> "{\"question\":\"原题？\"}";
            case 3 -> "{\"status\":\"INCORRECT\",\"detail\":\"首答错误\",\"quote\":\"错答\",\"start\":0,\"end\":2}";
            case 4 -> "{\"question\":\"追问？\"}";
            case 5 -> "{\"status\":\"SUPPORTED\",\"detail\":\"补答正确\",\"quote\":\"正确补答\",\"start\":0,\"end\":4}";
            case 6 -> "{\"question\":\"复测题？\"}";
            case 7 -> "{\"status\":\"SUPPORTED\",\"detail\":\"复测通过\",\"quote\":\"复测答\",\"start\":0,\"end\":3}";
            case 8 -> "{\"markdown\":\"# 复测总结\"}";
            default -> throw new AssertionError("unexpected request " + calls.get());
        }, 10, 10);
        var service = service(db, root, sender);
        var frame = frame();
        var preview = service.run(frame);
        frame.put("confirmed", true).put("digest", digest(preview)).put("answer", "");
        frame.put("action", "question").put("requestId", "a".repeat(32));
        service.run(frame);
        frame.put("action", "evaluate").put("answer", "错答").put("requestId", "b".repeat(32)).put("elapsedMs", 100);
        service.run(frame);

        // Retest cannot start while an unanswered follow-up is pending or before a retest question exists.
        frame.put("action", "follow").put("answer", "").put("requestId", "c".repeat(32));
        service.run(frame);
        assertEquals("PRACTICE_FAILED", service.run(frame.put("action", "retest-question").put("answer", "").put("requestId", "d".repeat(32))).get("code"));
        assertEquals("PRACTICE_FAILED", service.run(frame.put("action", "retest-answer").put("answer", "复测答").put("requestId", "e".repeat(32))).get("code"));
        assertEquals(4, calls.get());

        frame.put("action", "correct").put("answer", "正确补答").put("requestId", "f".repeat(32)).put("elapsedMs", 200);
        service.run(frame);
        frame.put("action", "retest-question").put("answer", "").put("requestId", "1".repeat(32));
        var retestQuestion = service.run(frame);
        assertEquals("复测题？", json(retestQuestion.get("retestQuestion")).path("prompt").asString());
        // A duplicate retest-question call returns the already generated question without dispatching again.
        var duplicateQuestion = service.run(frame.put("requestId", "2".repeat(32)));
        assertEquals("复测题？", json(duplicateQuestion.get("retestQuestion")).path("prompt").asString());
        assertEquals(6, calls.get());
        assertEquals(0, count(db, "SELECT count(*) FROM material_command_receipt WHERE operation='practice.canonicalAnswer' AND operation_key='S:retest-answer'"));

        frame.put("action", "retest-answer").put("answer", "复测答").put("requestId", "3".repeat(32)).put("elapsedMs", 300);
        var retestResult = service.run(frame);
        assertEquals("SUPPORTED", json(retestResult.get("retestResult")).path("status").asString());
        assertEquals(7, calls.get());
        assertEquals(3, count(db, "SELECT count(*) FROM answer"));
        assertEquals(2, count(db, "SELECT count(*) FROM check_item"));
        assertEquals(2, count(db, "SELECT count(*) FROM rubric"));
        assertEquals(1, count(db, "SELECT count(*) FROM check_item WHERE retest_of IS NOT NULL"));
        assertEquals(3, count(db, "SELECT count(*) FROM question"));
        assertEquals(3, count(db, "SELECT count(*) FROM question_source"));
        assertEquals(1, count(db, "SELECT count(*) FROM question WHERE ordinal=1"));
        assertEquals(3, count(db, "SELECT count(*) FROM attempt WHERE state='COMPLETED'"));
        assertEquals(3, count(db, "SELECT count(*) FROM evaluation"));
        assertEquals(2, count(db, "SELECT count(*) FROM progress"));
        assertEquals(3, count(db, "SELECT count(*) FROM advancement"));
        assertEquals(3, count(db, "SELECT count(*) FROM adoption"));
        assertEquals(3, count(db, "SELECT count(*) FROM material_command_receipt WHERE operation='practice.canonicalAnswer'"));

        frame.put("action", "summary").put("answer", "").put("requestId", "4".repeat(32));
        var summed = service.run(frame);
        assertEquals("# 复测总结", json(summed.get("summary")).path("markdown").asString());
        assertEquals(8, calls.get());
        String sid = first(db, "SELECT sid FROM session");
        String saveId = first(db, "SELECT save_id FROM summary_task");
        String summaryText = Files.readString(root.resolve("summaries").resolve(first(db, "SELECT file_ref FROM summary_task")));
        assertEquals("# 复测总结", summaryText);
        try (var c = db.connect()) {
            assertTrue(WorkspaceChecks.metrics(c, sid, saveId).contains("追问 1 次"));
        }

        var history = new JsonMapper().valueToTree(service.run(frame.put("action", "history").put("index", 0)));
        assertEquals(1, history.at("/items/0/done").asInt());
        assertEquals(0, history.at("/items/0/correct").asInt());
        assertEquals(1, history.at("/items/0/fixed").asInt());
        assertEquals(1, history.at("/items/0/retested").asInt());
        assertEquals(1, history.at("/items/0/retestCorrect").asInt());
        assertEquals(1, history.at("/items/0/metrics/followUpCount/value").asInt());
        assertEquals(2, history.at("/items/0/metrics/answerModes/independent").asInt());
        assertEquals(1, history.at("/items/0/metrics/answerModes/assisted").asInt());
        assertEquals(600, history.at("/items/0/metrics/roundElapsedMs/value").asInt());
        assertEquals(100, history.at("/items/0/metrics/questionElapsedMs/value").asInt());
        assertEquals(1, history.at("/items/0/metrics/checklistProgress/numerator").asInt());

        // Restart and replay cannot duplicate any canonical question, answer, attempt, evaluation or advancement.
        var restarted = service(WorkspaceDatabase.open(root.resolve("retest.sqlite3")), root, sender);
        var read = restarted.run(frame.put("action", "preview").put("index", 0));
        assertEquals("追问？", json(read.get("follow")).path("prompt").asString());
        assertEquals("正确补答", json(read.get("correction")).path("answer").asString());
        assertEquals("复测题？", json(read.get("retestQuestion")).path("prompt").asString());
        assertEquals("复测答", json(read.get("retestResult")).path("answer").asString());
        assertEquals("# 复测总结", json(read.get("summary")).path("markdown").asString());
        frame.put("action", "retest-question").put("answer", "").put("requestId", "5".repeat(32)).put("digest", digest(preview));
        var replayedQuestion = restarted.run(frame);
        assertNull(replayedQuestion.get("code"));
        assertEquals("复测题？", json(replayedQuestion.get("retestQuestion")).path("prompt").asString());
        assertEquals(8, calls.get());
        // The replayed retest-question short-circuits and must not call the model or add canonical rows.
        assertEquals(3, count(db, "SELECT count(*) FROM question"));
        assertEquals(2, count(db, "SELECT count(*) FROM check_item"));
        assertEquals(3, count(db, "SELECT count(*) FROM answer"));
        assertEquals(3, count(db, "SELECT count(*) FROM evaluation"));
        var replayHistory = new JsonMapper().valueToTree(restarted.run(frame.put("action", "history").put("index", 0)));
        assertEquals(1, replayHistory.at("/items/0/retested").asInt());
        assertEquals(1, replayHistory.at("/items/0/retestCorrect").asInt());
    }

    private static WorkspaceDatabase fixture(Path root, String file) throws Exception {
        Files.createDirectories(root);
        var db = WorkspaceDatabase.open(root.resolve(file));
        try (var c = db.connect(); var sql = c.createStatement()) {
            sql.execute("INSERT INTO project VALUES('P','test')");
            sql.execute("UPDATE material_project_scope SET scope_ref='S' WHERE project_id='P'");
            sql.execute("INSERT INTO material_revision(project_id,revision_id,document_id,source_version,parse_version,chunk_version,scope_hash,fragment_count) VALUES('P','r','d','r','markdown-v1','chunk','scope',1)");
            sql.execute("INSERT INTO material_fragment VALUES('P','r','f','line 1','h','" + DIGEST_SOURCE + "')");
            sql.execute("UPDATE material_revision SET state='READY' WHERE project_id='P' AND revision_id='r'");
        }
        return db;
    }

    private static LivePractice service(WorkspaceDatabase db, Path root, LivePractice.Sender sender) {
        var source = new WorkspaceChecks.Source("r", "f", DIGEST_SOURCE);
        return new LivePractice(db, (c, p, s) -> java.util.List.of(source), root.resolve("budget"), sender);
    }

    private static ObjectNode frame() {
        return new JsonMapper().createObjectNode().put("projectId", "P").put("scopeRef", "S")
                .put("action", "preview").put("index", 0).put("requestId", "a".repeat(32)).put("credential", "fake");
    }

    private static String digest(Map<String, Object> view) {
        return String.valueOf(view.get("digest"));
    }

    private static JsonNode json(Object value) {
        assertNotNull(value);
        return (JsonNode) value;
    }

    private static long count(WorkspaceDatabase db, String sql) throws Exception {
        try (var c = db.connect(); var stmt = c.createStatement(); var rows = stmt.executeQuery(sql)) {
            assertTrue(rows.next(), sql);
            return rows.getLong(1);
        }
    }

    private static String first(WorkspaceDatabase db, String sql) throws Exception {
        try (var c = db.connect(); var stmt = c.createStatement(); var rows = stmt.executeQuery(sql)) {
            assertTrue(rows.next(), sql);
            return rows.getString(1);
        }
    }
}
