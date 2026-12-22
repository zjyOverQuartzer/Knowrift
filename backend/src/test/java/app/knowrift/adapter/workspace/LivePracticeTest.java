package app.knowrift.adapter.workspace;

import static org.junit.jupiter.api.Assertions.*;
import app.knowrift.adapter.agent.springai.DeepSeekFlash;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class LivePracticeTest {
    @Test void oneSegmentExpandsToAllVerifiedPointsAndQuestions(@TempDir Path root) throws Exception {
        var db=WorkspaceDatabase.open(root.resolve("batch-points.sqlite3"));
        try(var c=db.connect();var sql=c.createStatement()) {
            sql.execute("INSERT INTO project VALUES('P','test')");
            sql.execute("UPDATE material_project_scope SET scope_ref='S' WHERE project_id='P'");
            sql.execute("INSERT INTO material_revision(project_id,revision_id,document_id,source_version,parse_version,chunk_version,scope_hash,fragment_count) VALUES('P','r','d','r','markdown-v1','chunk','scope',1)");
            sql.execute("INSERT INTO material_fragment VALUES('P','r','f1','line 1','h','栈遵循后进先出。队列遵循先进先出。')");
            sql.execute("UPDATE material_revision SET state='READY'");
        }
        var source=new WorkspaceChecks.Source("r","f1","栈遵循后进先出。队列遵循先进先出。");
        var calls=new AtomicInteger();
        var service=new LivePractice(db,(c,p,s)->java.util.List.of(source),root.resolve("budget"),(key,prompt)-> {
            int n=calls.incrementAndGet();
            if(n==1) {
                assertTrue(prompt.contains("EXTRACT_BATCH"));
                return new DeepSeekFlash.Reply("{\"points\":[{\"title\":\"栈\",\"start\":0,\"end\":8,\"quote\":\"栈遵循后进先出。\"},{\"title\":\"队列\",\"start\":8,\"end\":17,\"quote\":\"队列遵循先进先出。\"}]}",10,10);
            }
            if(n==2||n==4) {
                assertTrue(prompt.contains("QUESTION"));
                return new DeepSeekFlash.Reply(n==2?"{\"question\":\"栈按什么顺序出栈？\"}":"{\"question\":\"队列按什么顺序出队？\"}",10,10);
            }
            assertTrue(prompt.contains("EVALUATE"));
            return new DeepSeekFlash.Reply("{\"status\":\"SUPPORTED\",\"detail\":\"正确\",\"quote\":\"后进先出\",\"start\":0,\"end\":4}",10,10);
        });
        var frame=new JsonMapper().createObjectNode().put("projectId","P").put("scopeRef","S").put("index",0)
                .put("action","preview").put("requestId","a".repeat(32)).put("credential","fake");
        var preview=service.run(frame);
        var first=service.run(frame.put("action","question").put("confirmed",true).put("digest",preview.get("digest").toString()));
        assertEquals(2,first.get("total"));
        assertEquals("栈",((tools.jackson.databind.JsonNode)first.get("question")).path("title").asString());
        var insight=service.run(new JsonMapper().createObjectNode()
                    .put("projectId","P").put("scopeRef","S").put("index",0).put("action","insights"));
        var points=new JsonMapper().valueToTree(insight.get("points"));
        assertEquals(2,points.size(),insight.toString());
        assertEquals("队列",points.get(1).path("title").asString());
        assertEquals("队列遵循先进先出。",points.get(1).path("quote").asString());
        assertEquals("f1",points.get(1).path("fragment").asString());
        assertFalse(points.get(1).path("evaluated").asBoolean());
        assertEquals(java.util.List.of(),insight.get("findings"));
        var stale=service.run(new JsonMapper().createObjectNode().put("projectId","P")
                .put("scopeRef","old").put("action","insights"));
        assertEquals("STALE_VERSION",stale.get("code"));
        assertEquals(2,calls.get());
        service.run(frame.put("action","evaluate").put("answer","后进先出").put("requestId","c".repeat(32)));
        var next=service.run(frame.put("action","preview").put("index",1));
        var prepared=service.run(frame.put("action","question").put("confirmed",true).put("digest",next.get("digest").toString()).put("requestId","b".repeat(32)));
        assertEquals("队列按什么顺序出队？",((tools.jackson.databind.JsonNode)prepared.get("question")).path("prompt").asString());
        next=service.run(frame.put("action","preview").put("index",1));
        assertEquals("队列",((tools.jackson.databind.JsonNode)next.get("question")).path("title").asString());
        assertEquals("队列按什么顺序出队？",((tools.jackson.databind.JsonNode)next.get("question")).path("prompt").asString());
        try(var c=db.connect()) { assertEquals(2,WorkspaceDatabase.integer(c,"SELECT count(*) FROM question")); }
    }

    @Test void canonicalModelSessionCanSaveAndContinueInTheSameSession(@TempDir Path root) throws Exception {
        var db=WorkspaceDatabase.open(root.resolve("canonical-resume.sqlite3"));
        try(var c=db.connect();var sql=c.createStatement()) {
            sql.execute("INSERT INTO project VALUES('P','test')");
            sql.execute("UPDATE material_project_scope SET scope_ref='S' WHERE project_id='P'");
            sql.execute("INSERT INTO material_revision(project_id,revision_id,document_id,source_version,parse_version,chunk_version,scope_hash,fragment_count) VALUES('P','r','d','r','markdown-v1','chunk','scope',2)");
            for(int i=0;i<2;i++) sql.execute("INSERT INTO material_fragment VALUES('P','r','f"+(i+1)+"','line "+(i+1)+"','h"+i+"','b')");
            sql.execute("UPDATE material_revision SET state='READY' WHERE project_id='P'");
        }
        var sources=java.util.List.of(new WorkspaceChecks.Source("r","f1","栈"),new WorkspaceChecks.Source("r","f2","队列"));
        var calls=new AtomicInteger();
        LivePractice.Sender sender=(key,prompt)->new DeepSeekFlash.Reply(switch(calls.incrementAndGet()) {
            case 1 -> "{\"title\":\"栈\",\"quote\":\"栈\",\"start\":0,\"end\":1}";
            case 2 -> "{\"question\":\"栈问题？\"}";
            case 3 -> "{\"status\":\"SUPPORTED\",\"detail\":\"通过\",\"quote\":\"后进先出\",\"start\":0,\"end\":4}";
            case 4 -> "{\"title\":\"队列\",\"quote\":\"队列\",\"start\":0,\"end\":2}";
            case 5 -> "{\"question\":\"队列问题？\"}";
            case 6 -> "{\"status\":\"SUPPORTED\",\"detail\":\"通过\",\"quote\":\"先进先出\",\"start\":0,\"end\":4}";
            default -> throw new AssertionError();
        },10,10);
        var service=new LivePractice(db,(c,p,s)->sources,root.resolve("budget"),sender);
        var frame=new JsonMapper().createObjectNode().put("projectId","P").put("scopeRef","S").put("index",0)
                .put("action","preview").put("requestId","a".repeat(32)).put("credential","fake");
        var first=service.run(frame);
        frame.put("action","question").put("confirmed",true).put("digest",first.get("digest").toString());
        var generated=service.run(frame);
        frame.put("action","evaluate").put("answer","后进先出").put("requestId","b".repeat(32));
        service.run(frame);
        String sid=String.valueOf(generated.get("sessionId"));
        frame.put("action","draft").put("answer","").put("requestId","c".repeat(32));
        assertNull(service.run(frame).get("code"));
        var restarted=new LivePractice(WorkspaceDatabase.open(root.resolve("canonical-resume.sqlite3")),(c,p,s)->sources,root.resolve("budget"),sender);
        var next=restarted.run(frame.put("action","preview").put("index",-1));
        assertEquals(1,next.get("index"));
        frame.put("index",1).put("action","question").put("confirmed",true).put("digest",String.valueOf(next.get("digest"))).put("requestId","d".repeat(32));
        var second=restarted.run(frame);
        assertEquals(sid,second.get("sessionId"),second.toString());
        var evaluated=restarted.run(frame.put("action","evaluate").put("answer","先进先出").put("requestId","e".repeat(32)));
        assertNotNull(evaluated.get("result"),evaluated.toString());
        var savedAgain=restarted.run(frame.put("action","draft").put("answer","").put("requestId","f".repeat(32)));
        assertNull(savedAgain.get("code"), savedAgain.toString());
        var checks=new WorkspaceChecks(db,null,root,false);
        var json=new JsonMapper();
        var head=json.valueToTree(checks.history("P",null)).at("/items/0/headSavepointId").asText();
        var progress=json.valueToTree(checks.savepoint("P",sid,head));
        assertTrue(progress.path("progressOnly").asBoolean());
        assertEquals(2,progress.path("questions").size());
        try(var c=db.connect()) {
            assertEquals(1,WorkspaceDatabase.integer(c,"SELECT count(*) FROM session WHERE sid='"+sid+"'"));
            assertEquals(2,WorkspaceDatabase.integer(c,"SELECT count(*) FROM answer WHERE sid='"+sid+"'"));
            assertEquals(2,WorkspaceDatabase.integer(c,"SELECT count(*) FROM material_command_receipt WHERE operation='practice.canonicalSave'"));
            assertEquals(2,WorkspaceDatabase.integer(c,"SELECT count(*) FROM savepoint_record WHERE sid='"+sid+"' AND finished=0"));
            assertEquals(2,WorkspaceDatabase.integer(c,"SELECT count(*) FROM question WHERE sid='"+sid+"'"));
        }
    }

    @Test void followupReviewAndRetestAreRecordedInTheCanonicalSession(@TempDir Path root) throws Exception {
        var db = WorkspaceDatabase.open(root.resolve("canonical-actions.sqlite3"));
        try (var c=db.connect(); var sql=c.createStatement()) {
            sql.execute("INSERT INTO project VALUES('P','test')");
            sql.execute("UPDATE material_project_scope SET scope_ref='S' WHERE project_id='P'");
            sql.execute("INSERT INTO material_revision(project_id,revision_id,document_id,source_version,parse_version,chunk_version,scope_hash,fragment_count) VALUES('P','revision','doc','revision','markdown-v1','chunk','scope',1)");
            sql.execute("INSERT INTO material_fragment VALUES('P','revision','fragment','line 1','hash','body')");
            sql.execute("UPDATE material_revision SET state='READY' WHERE project_id='P' AND revision_id='revision'");
        }
        var source=new WorkspaceChecks.Source("revision","fragment","规则原文");
        var calls=new AtomicInteger();
        var service=new LivePractice(db,(c,p,s)->java.util.List.of(source),root.resolve("budget"),(key,prompt)-> {
            int n=calls.incrementAndGet();
            String body=switch(n) {
                case 1 -> "{\"title\":\"规则\",\"quote\":\"规则原文\",\"start\":0,\"end\":4}";
                case 2 -> "{\"question\":\"原题？\"}";
                case 3 -> "{\"status\":\"INCORRECT\",\"detail\":\"首答错误\",\"quote\":\"错答\",\"start\":0,\"end\":2}";
                case 4 -> "{\"question\":\"追问？\"}";
                case 5 -> "{\"status\":\"SUPPORTED\",\"detail\":\"补答正确\",\"quote\":\"正确补答\",\"start\":0,\"end\":4}";
                case 6 -> "{\"status\":\"INCORRECT\",\"detail\":\"复核维持首判\",\"quote\":\"错答\",\"start\":0,\"end\":2}";
                case 7 -> "{\"question\":\"复测题？\"}";
                case 8 -> "{\"status\":\"SUPPORTED\",\"detail\":\"复测通过\",\"quote\":\"复测答\",\"start\":0,\"end\":3}";
                default -> throw new AssertionError("unexpected request " + n);
            };
            return new DeepSeekFlash.Reply(body,10,10);
        });
        var frame=new JsonMapper().createObjectNode().put("projectId","P").put("scopeRef","S")
                .put("action","preview").put("index",0).put("requestId","a".repeat(32)).put("credential","fake");
        var preview=service.run(frame);
        frame.put("action","question").put("confirmed",true).put("digest",preview.get("digest").toString());
        service.run(frame);
        frame.put("action","evaluate").put("answer","错答").put("requestId","b".repeat(32));
        service.run(frame);
        frame.put("action","follow").put("answer","").put("requestId","c".repeat(32));
        service.run(frame);
        frame.put("action","correct").put("answer","正确补答").put("requestId","d".repeat(32));
        service.run(frame);
        frame.put("action","reassess").put("answer","请复核").put("requestId","e".repeat(32));
        service.run(frame);
        var review=service.run(frame.put("action","save-review").put("answer", "e".repeat(32)));
        assertNotNull(review.get("reassessment"));
        frame.put("action","retest-question").put("answer","").put("requestId","f".repeat(32));
        service.run(frame);
        frame.put("action","retest-answer").put("answer","复测答").put("requestId","1".repeat(32));
        service.run(frame);
        try (var c=db.connect()) {
            assertEquals(3,WorkspaceDatabase.integer(c,"SELECT count(*) FROM question"));
            assertEquals(2,WorkspaceDatabase.integer(c,"SELECT count(*) FROM check_item"));
            assertEquals(3,WorkspaceDatabase.integer(c,"SELECT count(*) FROM answer"));
            assertEquals(4,WorkspaceDatabase.integer(c,"SELECT count(*) FROM evaluation"));
            assertEquals(3,WorkspaceDatabase.integer(c,"SELECT count(*) FROM adoption"));
            assertEquals(4,WorkspaceDatabase.integer(c,"SELECT count(*) FROM citation"));
        }
    }

    @Test void generatedQuestionIsRecordedInCanonicalSessionTables(@TempDir Path root) throws Exception {
        var db = WorkspaceDatabase.open(root.resolve("canonical.sqlite3"));
        try (var c = db.connect(); var sql = c.createStatement()) {
            sql.execute("INSERT INTO project VALUES('P','test')");
            sql.execute("UPDATE material_project_scope SET scope_ref='S' WHERE project_id='P'");
            sql.execute("INSERT INTO material_revision(project_id,revision_id,document_id,source_version,parse_version,chunk_version,scope_hash,fragment_count) VALUES('P','revision','doc','revision','markdown-v1','chunk','scope',1)");
            sql.execute("INSERT INTO material_fragment VALUES('P','revision','fragment','line 1','hash','body')");
            sql.execute("UPDATE material_revision SET state='READY' WHERE project_id='P' AND revision_id='revision'");
        }
        var source = new WorkspaceChecks.Source("revision", "fragment", "栈知识");
        var service = new LivePractice(db, (c,p,s) -> java.util.List.of(source), root.resolve("budget"),
                (key,prompt) -> new DeepSeekFlash.Reply(prompt.contains("EXTRACT")
                        ? "{\"title\":\"栈\",\"quote\":\"栈知识\",\"start\":0,\"end\":3}"
                        : prompt.contains("EVALUATE")
                            ? "{\"status\":\"SUPPORTED\",\"detail\":\"正确\",\"quote\":\"后进先出\",\"start\":0,\"end\":4}"
                            : "{\"question\":\"栈按什么顺序取出元素？\"}", 10, 10));
        var frame = new JsonMapper().createObjectNode().put("projectId", "P").put("scopeRef", "S")
                .put("action", "preview").put("index", 0).put("requestId", "a".repeat(32)).put("credential", "fake");
        var preview = service.run(frame);

        var created = service.run(frame.put("action", "question").put("confirmed", true)
                .put("digest", preview.get("digest").toString()));

        assertNotNull(created.get("sessionId"));
        try (var c = db.connect()) {
            assertEquals("1", WorkspaceMaterials.first(c, "SELECT count(*) FROM session WHERE project_id='P'"));
            assertEquals("1", WorkspaceMaterials.first(c, "SELECT count(*) FROM check_item"));
            assertEquals("1", WorkspaceMaterials.first(c, "SELECT count(*) FROM rubric"));
            assertEquals("1", WorkspaceMaterials.first(c, "SELECT count(*) FROM question"));
            assertEquals("1", WorkspaceMaterials.first(c, "SELECT count(*) FROM question_source"));
        }
        var evaluated = service.run(frame.put("action","evaluate").put("answer","后进先出")
                .put("confirmed",true).put("digest",preview.get("digest").toString()).put("requestId","b".repeat(32)));
        assertNotNull(evaluated.get("result"), evaluated.toString());
        try (var c = db.connect()) {
            assertEquals("1", WorkspaceMaterials.first(c, "SELECT count(*) FROM answer"));
            assertEquals("1", WorkspaceMaterials.first(c, "SELECT count(*) FROM attempt WHERE state='COMPLETED'"));
            assertEquals("1", WorkspaceMaterials.first(c, "SELECT count(*) FROM evaluation"));
            assertEquals("1", WorkspaceMaterials.first(c, "SELECT count(*) FROM finding"));
            assertEquals("1", WorkspaceMaterials.first(c, "SELECT count(*) FROM citation"));
            assertEquals("1", WorkspaceMaterials.first(c, "SELECT count(*) FROM adoption"));
            assertEquals("1", WorkspaceMaterials.first(c, "SELECT count(*) FROM progress"));
        }
    }

    @Test void longRoundsCanResumeBeyondFiftyItems(@TempDir Path root) throws Exception {
        var file = root.resolve("long-round.sqlite3");
        var db = WorkspaceDatabase.open(file);
        try (var c = db.connect(); var sql = c.createStatement()) {
            sql.execute("INSERT INTO project VALUES('P','test')");
            sql.execute("UPDATE material_project_scope SET scope_ref='S' WHERE project_id='P'");
        }
        var sources = java.util.stream.IntStream.range(0, 60)
                .mapToObj(i -> new WorkspaceChecks.Source("r", "f" + i, "知识点 " + i)).toList();
        try (var c = db.connect()) {
            for (int i = 0; i < 59; i++) {
                var source = sources.get(i);
                var hash = ImportFiles.sha(source.markdown().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                var key = i == 0 ? "S" : "S:" + i;
                WorkspaceChecks.saveReceipt(c, "practice.question", "P", key, hash,
                java.util.Map.of("title", "知识点 " + i, "prompt", "问题 " + i,
                                "total", 60, "source", source.markdown()));
                WorkspaceChecks.saveReceipt(c, "practice.result", "P", key, hash,
                        java.util.Map.of("status", "SUPPORTED", "answer", "回答 " + i, "detail", "正确"));
            }
        }
        var service = new LivePractice(db, (c,p,s) -> sources, root.resolve("budget"), (key,prompt) -> {
            throw new AssertionError("preview must not call the model");
        });
        var frame = new JsonMapper().createObjectNode().put("projectId", "P").put("scopeRef", "S")
                .put("action", "preview").put("index", 59).put("requestId", "a".repeat(32)).put("credential", "fake");

        var preview = service.run(frame);

        assertEquals(59, preview.get("index"));
        assertEquals(60, preview.get("total"));
        assertEquals("知识点 59", preview.get("source"));
        var history = new JsonMapper().valueToTree(service.run(frame.put("action", "history").put("index", 0)));
        assertEquals(1, history.at("/items/0/metrics/pending/value").asInt());
    }

    @Test void reviewCanBeRolledBackBeforeSummary(@TempDir Path root) throws Exception {
        var file = root.resolve("rollback.sqlite3");
        var db = WorkspaceDatabase.open(file);
        try (var c = db.connect(); var sql = c.createStatement()) {
            sql.execute("INSERT INTO project VALUES('P','test')");
            sql.execute("UPDATE material_project_scope SET scope_ref='S' WHERE project_id='P'");
        }
        var source = new WorkspaceChecks.Source("r","f","栈知识");
        var hash = ImportFiles.sha(source.markdown().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        try (var c = db.connect()) {
            WorkspaceChecks.saveReceipt(c,"practice.question","P","S",hash,java.util.Map.of("title","栈","prompt","如何出栈？","total",1,"source",source.markdown()));
            WorkspaceChecks.saveReceipt(c,"practice.result","P","S",hash,java.util.Map.of("status","INCORRECT","answer","先进先出","detail","首判"));
            WorkspaceChecks.saveReceipt(c,"practice.reviewDraft","P","S",hash,java.util.Map.of("status","SUPPORTED","answer","先进先出","detail","复核","reason","请检查","token","test"));
        }
        var service = new LivePractice(db,(c,p,s)->java.util.List.of(source),root.resolve("budget"),(key,prompt)->{throw new AssertionError("rollback must be local");});
        var frame = new JsonMapper().createObjectNode().put("projectId","P").put("scopeRef","S").put("action","rollback-review")
                .put("index",0).put("digest",hash).put("answer","test");
        var result = service.run(frame);
        assertEquals("INCORRECT",((tools.jackson.databind.JsonNode)result.get("result")).path("status").stringValue());
        assertNull(result.get("reassessment"));
        try (var c = db.connect()) {
            assertNull(WorkspaceChecks.receipt(c,"practice.reviewDraft","P","S",hash));
        }
    }

    @Test void consentReplayAndRestart(@TempDir Path root) throws Exception {
        var file = root.resolve("knowrift.sqlite3");
        var ledger = root.resolve("budget");
        var calls = new AtomicInteger();
        LivePractice.SourceReader reader = (c,p,s) -> java.util.List.of(new WorkspaceChecks.Source("r","f1","栈"),
                new WorkspaceChecks.Source("r","f2","队列"));
        LivePractice.Sender sender = (key,prompt) -> new DeepSeekFlash.Reply(switch(calls.incrementAndGet()) {
            case 1 -> "{\"title\":\"栈\",\"quote\":\"栈\",\"start\":0,\"end\":1}";
            case 2 -> "{\"question\":\"顺序？\"}";
            case 3 -> "{\"status\":\"SUPPORTED\",\"detail\":\"正确\",\"quote\":\"后进先出\",\"start\":0,\"end\":4}";
            case 4 -> "{\"title\":\"队列\",\"quote\":\"队列\",\"start\":0,\"end\":2}";
            case 5 -> "{\"question\":\"队列的顺序？\"}";
            case 6 -> "{\"status\":\"INCORRECT\",\"detail\":\"错误\",\"quote\":\"后进先出\",\"start\":0,\"end\":4}";
            case 7 -> "{\"question\":\"谁先出来？\"}";
            case 8 -> "{\"status\":\"SUPPORTED\",\"detail\":\"正确\",\"quote\":\"先进先出\",\"start\":0,\"end\":4}";
            case 9 -> {
                assertFalse(prompt.contains("后进先出"));
                assertTrue(prompt.contains("INCORRECT"));
                yield "{\"markdown\":\"# 总结\"}";
            }
            case 10 -> "{\"status\":\"UNCERTAIN\",\"detail\":\"需要核对\",\"quote\":\"后进先出\",\"start\":0,\"end\":4}";
            case 11 -> "{\"question\":\"甲乙依次入队，哪一个先出队？\"}";
            case 12 -> "{\"status\":\"SUPPORTED\",\"detail\":\"正确\",\"quote\":\"甲\",\"start\":0,\"end\":1}";
            default -> throw new AssertionError();
        },10,10);
        var db = WorkspaceDatabase.open(file);
        try (var c = db.connect(); var sql = c.createStatement()) {
            sql.execute("INSERT INTO project VALUES('P','test')");
            sql.execute("UPDATE material_project_scope SET scope_ref='S' WHERE project_id='P'");
        }
        var service = new LivePractice(db,reader,ledger,sender);
        var frame = new JsonMapper().createObjectNode().put("projectId","P").put("scopeRef","S")
                .put("action","preview").put("requestId","a".repeat(32)).put("credential","fake");
        var preview = service.run(frame);
        frame.put("action","question").put("digest",preview.get("digest").toString());
        assertTrue(service.run(frame).containsKey("code"));
        assertTrue(service.run(frame.put("confirmed",true).put("digest","changed")).containsKey("code"));
        assertEquals(0,calls.get());
        assertTrue(service.run(frame.put("index",1).put("action","preview")).containsKey("code"));
        frame.put("index",0).put("action","question");
        frame.put("digest",preview.get("digest").toString());
        assertNotNull(service.run(frame).get("question"));
        assertNotNull(service.run(frame).get("question"));
        var restarted = new LivePractice(WorkspaceDatabase.open(file),reader,ledger,sender);
        assertNotNull(restarted.run(frame.put("action","evaluate").put("answer","后进先出")).get("result"));
        assertNotNull(restarted.run(frame).get("result"));
        assertEquals(3,calls.get());
        assertEquals(4850000L,IntegrationBudget.remaining(ledger));
        var next = restarted.run(frame.put("action","preview").put("index",-1));
        assertEquals(1,next.get("index"));
        assertEquals("队列",next.get("source"));
        frame.put("index",1).put("action","question").put("answer","").put("requestId","b".repeat(32));
        assertTrue(restarted.run(frame).containsKey("code"));
        assertNotNull(restarted.run(frame.put("digest",next.get("digest").toString())).get("question"));
        restarted.run(frame.put("action","draft").put("answer","后进先出"));
        assertEquals("后进先出",service.run(frame.put("index",-1).put("action","preview")).get("draft"));
        assertNotNull(service.run(frame.put("index",1).put("action","evaluate")).get("result"));
        var history = new JsonMapper().valueToTree(service.run(frame.put("action","history").put("index",0)));
        assertEquals(2,history.at("/items/0/done").asInt());
        assertEquals(1,history.at("/items/0/correct").asInt());
        assertNotNull(service.run(frame.put("action","review")).get("result"));
        assertTrue(service.run(frame.put("projectId","Other")).containsKey("code"));
        assertEquals(6,calls.get());
        assertEquals(4700000L,IntegrationBudget.remaining(ledger));
        frame.put("projectId","P").put("answer","").put("action","follow").put("index",1);
        assertNotNull(service.run(frame).get("follow"));
        assertNotNull(service.run(frame).get("follow"));
        assertTrue(service.run(frame.put("action","summary")).containsKey("code"));
        service.run(frame.put("action","draft").put("answer","先进先出"));
        assertEquals("先进先出",restarted.run(frame.put("index",-1).put("action","preview")).get("draft"));
        frame.put("index",1).put("action","correct").put("requestId","c".repeat(32));
        assertNotNull(service.run(frame).get("correction"));
        assertNotNull(service.run(frame).get("correction"));
        frame.put("action","summary").put("answer","");
        assertNotNull(service.run(frame).get("summary"));
        assertNotNull(service.run(frame).get("summary"));
        service.run(frame.put("action","edit").put("answer","个人总结"));
        var review = new JsonMapper().valueToTree(restarted.run(frame.put("action","review")));
        assertEquals("个人总结",review.at("/summary/markdown").stringValue());
        assertEquals("INCORRECT",review.at("/result/status").stringValue());
        assertEquals("SUPPORTED",review.at("/correction/status").stringValue());
        assertEquals(9,calls.get());
        assertEquals(4550000L,IntegrationBudget.remaining(ledger));
        frame.put("action","retest-answer").put("answer","甲").put("requestId","d".repeat(32));
        assertTrue(service.run(frame).containsKey("code"));
        frame.put("action","reassess").put("answer","请核对先后顺序");
        assertNotNull(service.run(frame).get("reviewDraft"));
        assertNotNull(restarted.run(frame).get("reviewDraft"));
        assertNotNull(restarted.run(frame.put("action","save-review").put("answer","d".repeat(32))).get("reassessment"));
        assertTrue(service.run(frame.put("action","rollback-review")).containsKey("code"));
        frame.put("action","retest-question").put("answer","");
        assertNotNull(service.run(frame).get("retestQuestion"));
        frame.put("action","retest-answer").put("answer","甲").put("requestId","e".repeat(32));
        assertNotNull(restarted.run(frame).get("retestResult"));
        var finalHistory = new JsonMapper().valueToTree(service.run(frame.put("action","history").put("index",0)));
        assertEquals(1,finalHistory.at("/items/0/correct").asInt());
        assertEquals(1,finalHistory.at("/items/0/retestCorrect").asInt());
        assertFalse(finalHistory.at("/items/0/metrics/coverage/available").asBoolean());
        assertEquals(1,finalHistory.at("/items/0/metrics/supportedQuestionRate/numerator").asInt());
        assertEquals(2,finalHistory.at("/items/0/metrics/supportedQuestionRate/denominator").asInt());
        assertEquals(2,finalHistory.at("/items/0/metrics/checklistProgress/numerator").asInt());
        assertEquals(2,finalHistory.at("/items/0/metrics/checklistProgress/denominator").asInt());
        assertEquals(1,finalHistory.at("/items/0/metrics/followUpCount/value").asInt());
        assertEquals(3,finalHistory.at("/items/0/metrics/answerModes/independent").asInt());
        assertEquals(1,finalHistory.at("/items/0/metrics/answerModes/assisted").asInt());
        assertFalse(finalHistory.at("/items/0/metrics/questionElapsedMs/available").asBoolean());
        assertFalse(finalHistory.at("/items/0/metrics/roundElapsedMs/available").asBoolean());
        assertEquals(12,calls.get());
        assertEquals(4400000L,IntegrationBudget.remaining(ledger));
    }

    @Test void batchExtractionSurvivesBudgetInterruptionAndResumesAfterRestart(@TempDir Path root) throws Exception {
        var db=WorkspaceDatabase.open(root.resolve("batch-resume.sqlite3"));
        try(var c=db.connect();var sql=c.createStatement()) {
            sql.execute("INSERT INTO project VALUES('P','test')");
            sql.execute("UPDATE material_project_scope SET scope_ref='S' WHERE project_id='P'");
            sql.execute("INSERT INTO material_revision(project_id,revision_id,document_id,source_version,parse_version,chunk_version,scope_hash,fragment_count) VALUES('P','r','d','r','markdown-v1','chunk','scope',1)");
            sql.execute("INSERT INTO material_fragment VALUES('P','r','f1','line 1','h','栈遵循后进先出。队列遵循先进先出。')");
            sql.execute("UPDATE material_revision SET state='READY'");
        }
        var source=new WorkspaceChecks.Source("r","f1","栈遵循后进先出。队列遵循先进先出。");
        var calls=new AtomicInteger();
        LivePractice.Sender sender=(key,prompt)->switch(calls.incrementAndGet()) {
            case 1 -> new DeepSeekFlash.Reply("{\"points\":[{\"title\":\"栈\",\"start\":0,\"end\":8,\"quote\":\"栈遵循后进先出。\"},{\"title\":\"队列\",\"start\":8,\"end\":17,\"quote\":\"队列遵循先进先出。\"}]}",10,10);
            case 2 -> new DeepSeekFlash.Reply("{\"question\":\"栈按什么顺序出栈？\"}",10,10);
            case 3 -> new DeepSeekFlash.Reply("{\"status\":\"SUPPORTED\",\"detail\":\"正确\",\"quote\":\"后进先出\",\"start\":0,\"end\":4}",10,10);
            case 4 -> throw new java.io.IOException("BUDGET_EXHAUSTED");
            case 5 -> new DeepSeekFlash.Reply("{\"question\":\"队列按什么顺序出队？\"}",10,10);
            case 6 -> new DeepSeekFlash.Reply("{\"status\":\"SUPPORTED\",\"detail\":\"正确\",\"quote\":\"先进先出\",\"start\":0,\"end\":4}",10,10);
            default -> throw new AssertionError("unexpected request "+calls.get());
        };
        var ledger=root.resolve("budget");
        var service=new LivePractice(db,(c,p,s)->java.util.List.of(source),ledger,sender);
        var frame=new JsonMapper().createObjectNode().put("projectId","P").put("scopeRef","S")
                .put("action","preview").put("index",0).put("requestId","a".repeat(32)).put("credential","fake");
        var preview=service.run(frame);
        frame.put("action","question").put("confirmed",true).put("digest",preview.get("digest").toString());
        var first=service.run(frame);
        assertEquals(2,first.get("total"));
        assertNotNull(first.get("question"));
        frame.put("action","evaluate").put("answer","后进先出").put("requestId","b".repeat(32));
        assertNotNull(service.run(frame).get("result"));
        frame.put("action","question").put("index",1);
        var interrupted=service.run(frame);
        assertEquals("BUDGET_EXHAUSTED",interrupted.get("code"));
        try(var c=db.connect()) {
            assertEquals(1,WorkspaceDatabase.integer(c,"SELECT count(*) FROM material_command_receipt WHERE operation='practice.points'"));
            assertEquals(0,WorkspaceDatabase.integer(c,"SELECT count(*) FROM material_command_receipt WHERE operation='practice.question' AND operation_key='S:1'"));
            assertEquals(1,WorkspaceDatabase.integer(c,"SELECT count(*) FROM question"));
            var plan=WorkspaceMaterials.first(c,"SELECT response_json FROM material_command_receipt WHERE operation='practice.points'");
            assertTrue(plan.contains("\"start\":0,\"end\":8,\"quote\":\"栈遵循后进先出。\""));
            assertTrue(plan.contains("\"start\":8,\"end\":17,\"quote\":\"队列遵循先进先出。\""));
        }
        var restarted=new LivePractice(WorkspaceDatabase.open(root.resolve("batch-resume.sqlite3")),
                (c,p,s)->java.util.List.of(source),ledger,sender);
        var next=restarted.run(frame.put("action","preview").put("index",-1));
        assertEquals(1,next.get("index"));
        assertEquals(2,next.get("total"));
        frame.put("action","question").put("index",1).put("confirmed",true).put("digest",String.valueOf(next.get("digest"))).put("requestId","c".repeat(32));
        var second=restarted.run(frame);
        assertNotNull(second.get("question"));
        assertEquals("队列按什么顺序出队？",((tools.jackson.databind.JsonNode)second.get("question")).path("prompt").asString());
        assertEquals(5,calls.get());
        frame.put("action","evaluate").put("answer","先进先出").put("requestId","d".repeat(32));
        var evaluated=restarted.run(frame);
        assertNotNull(evaluated.get("result"),evaluated.toString());
        try(var c=db.connect()) {
            assertEquals(1,WorkspaceDatabase.integer(c,"SELECT count(*) FROM material_command_receipt WHERE operation='practice.points'"));
            assertEquals(1,WorkspaceDatabase.integer(c,"SELECT count(*) FROM session"));
            assertEquals(2,WorkspaceDatabase.integer(c,"SELECT count(*) FROM check_item"));
            assertEquals(2,WorkspaceDatabase.integer(c,"SELECT count(*) FROM question"));
            assertEquals(2,WorkspaceDatabase.integer(c,"SELECT count(*) FROM answer"));
        }
    }

    @Test void outOfOrderPointPlanIsRejectedBeforePersisting(@TempDir Path root) throws Exception {
        var db=WorkspaceDatabase.open(root.resolve("batch-order.sqlite3"));
        try(var c=db.connect();var sql=c.createStatement()) {
            sql.execute("INSERT INTO project VALUES('P','test')");
            sql.execute("UPDATE material_project_scope SET scope_ref='S' WHERE project_id='P'");
            sql.execute("INSERT INTO material_revision(project_id,revision_id,document_id,source_version,parse_version,chunk_version,scope_hash,fragment_count) VALUES('P','r','d','r','markdown-v1','chunk','scope',1)");
            sql.execute("INSERT INTO material_fragment VALUES('P','r','f1','line 1','h','栈遵循后进先出。队列遵循先进先出。')");
            sql.execute("UPDATE material_revision SET state='READY'");
        }
        var source=new WorkspaceChecks.Source("r","f1","栈遵循后进先出。队列遵循先进先出。");
        var service=new LivePractice(db,(c,p,s)->java.util.List.of(source),root.resolve("budget"),
                (key,prompt)->new DeepSeekFlash.Reply("{\"points\":[{\"title\":\"队列\",\"start\":8,\"end\":17,\"quote\":\"队列遵循先进先出。\"},{\"title\":\"栈\",\"start\":0,\"end\":8,\"quote\":\"栈遵循后进先出。\"}]}",10,10));
        var frame=new JsonMapper().createObjectNode().put("projectId","P").put("scopeRef","S")
                .put("action","preview").put("index",0).put("requestId","a".repeat(32)).put("credential","fake");
        var preview=service.run(frame);
        frame.put("action","question").put("confirmed",true).put("digest",preview.get("digest").toString());
        var rejected=service.run(frame);
        assertEquals("PRACTICE_FAILED",rejected.get("code"));
        try(var c=db.connect()) {
            assertEquals(0,WorkspaceDatabase.integer(c,"SELECT count(*) FROM material_command_receipt WHERE operation='practice.points'"));
            assertEquals(0,WorkspaceDatabase.integer(c,"SELECT count(*) FROM question"));
        }
    }

    @Test void canonicalSessionReconcilesSummaryCitationsAndMetrics(@TempDir Path root) throws Exception {
        var db=WorkspaceDatabase.open(root.resolve("canonical-summary.sqlite3"));
        try(var c=db.connect();var sql=c.createStatement()) {
            sql.execute("INSERT INTO project VALUES('P','test')");
            sql.execute("UPDATE material_project_scope SET scope_ref='S' WHERE project_id='P'");
            sql.execute("INSERT INTO material_revision(project_id,revision_id,document_id,source_version,parse_version,chunk_version,scope_hash,fragment_count) VALUES('P','revision','doc','revision','markdown-v1','chunk','scope',1)");
            sql.execute("INSERT INTO material_fragment VALUES('P','revision','fragment','line 1','hash','规则原文')");
            sql.execute("UPDATE material_revision SET state='READY' WHERE project_id='P' AND revision_id='revision'");
        }
        var source=new WorkspaceChecks.Source("revision","fragment","规则原文");
        var calls=new AtomicInteger();
        var service=new LivePractice(db,(c,p,s)->java.util.List.of(source),root.resolve("budget"),(key,prompt)-> {
            int n=calls.incrementAndGet();
            return new DeepSeekFlash.Reply(switch(n) {
                case 1 -> "{\"title\":\"规则\",\"quote\":\"规则原文\",\"start\":0,\"end\":4}";
                case 2 -> "{\"question\":\"原题？\"}";
                case 3 -> "{\"status\":\"INCORRECT\",\"detail\":\"首答错误\",\"quote\":\"错答\",\"start\":0,\"end\":2}";
                case 4 -> "{\"question\":\"追问？\"}";
                case 5 -> "{\"status\":\"SUPPORTED\",\"detail\":\"补答正确\",\"quote\":\"正确补答\",\"start\":0,\"end\":4}";
                case 6 -> "{\"status\":\"INCORRECT\",\"detail\":\"复核维持首判\",\"quote\":\"错答\",\"start\":0,\"end\":2}";
                case 7 -> "{\"question\":\"复测题？\"}";
                case 8 -> "{\"status\":\"SUPPORTED\",\"detail\":\"复测通过\",\"quote\":\"复测答\",\"start\":0,\"end\":3}";
                case 9 -> "{\"markdown\":\"# 总结\"}";
                default -> throw new AssertionError("unexpected request "+n);
            },10,10);
        });
        var frame=new JsonMapper().createObjectNode().put("projectId","P").put("scopeRef","S")
                .put("action","preview").put("index",0).put("requestId","a".repeat(32)).put("credential","fake");
        var preview=service.run(frame);
        frame.put("action","question").put("confirmed",true).put("digest",preview.get("digest").toString());
        service.run(frame);
        frame.put("action","evaluate").put("answer","错答").put("requestId","b".repeat(32));
        service.run(frame);
        frame.put("action","follow").put("answer","").put("requestId","c".repeat(32));
        service.run(frame);
        frame.put("action","correct").put("answer","正确补答").put("requestId","d".repeat(32));
        service.run(frame);
        frame.put("action","reassess").put("answer","请复核").put("requestId","e".repeat(32));
        service.run(frame);
        assertNotNull(service.run(frame.put("action","save-review").put("answer","e".repeat(32))).get("reassessment"));
        frame.put("action","retest-question").put("answer","").put("requestId","f".repeat(32));
        service.run(frame);
        frame.put("action","retest-answer").put("answer","复测答").put("requestId","1".repeat(32));
        service.run(frame);
        frame.put("action","summary").put("answer","");
        var summed=service.run(frame);
        assertNotNull(summed.get("summary"),summed.toString());
        assertEquals(9,calls.get());
        try(var c=db.connect()) {
            String sid=WorkspaceMaterials.first(c,"SELECT sid FROM session WHERE project_id='P'");
            assertEquals(1,WorkspaceDatabase.integer(c,"SELECT count(*) FROM session"));
            assertEquals(2,WorkspaceDatabase.integer(c,"SELECT count(*) FROM check_item"));
            assertEquals(2,WorkspaceDatabase.integer(c,"SELECT count(*) FROM rubric"));
            assertEquals(3,WorkspaceDatabase.integer(c,"SELECT count(*) FROM question"));
            assertEquals(3,WorkspaceDatabase.integer(c,"SELECT count(*) FROM question_source"));
            assertEquals(3,WorkspaceDatabase.integer(c,"SELECT count(*) FROM answer"));
            assertEquals(3,WorkspaceDatabase.integer(c,"SELECT count(*) FROM attempt WHERE state='COMPLETED'"));
            assertEquals(4,WorkspaceDatabase.integer(c,"SELECT count(*) FROM evaluation"));
            assertEquals(4,WorkspaceDatabase.integer(c,"SELECT count(*) FROM finding"));
            assertEquals(4,WorkspaceDatabase.integer(c,"SELECT count(*) FROM citation"));
            assertEquals(4,WorkspaceDatabase.integer(c,"SELECT count(*) FROM answer_evidence"));
            assertEquals(3,WorkspaceDatabase.integer(c,"SELECT count(*) FROM interaction WHERE kind='ANSWER'"));
            assertEquals(3,WorkspaceDatabase.integer(c,"SELECT count(*) FROM adoption"));
            assertEquals(3,WorkspaceDatabase.integer(c,"SELECT count(*) FROM advancement"));
            assertEquals(2,WorkspaceDatabase.integer(c,"SELECT count(*) FROM progress"));
            assertEquals(1,WorkspaceDatabase.integer(c,"SELECT count(*) FROM material_command_receipt WHERE operation='practice.question'"));
            assertEquals(1,WorkspaceDatabase.integer(c,"SELECT count(*) FROM material_command_receipt WHERE operation='practice.follow'"));
            assertEquals(1,WorkspaceDatabase.integer(c,"SELECT count(*) FROM material_command_receipt WHERE operation='practice.retestQuestion'"));
            assertEquals(3,WorkspaceDatabase.integer(c,"SELECT count(*) FROM material_command_receipt WHERE operation IN ('practice.result','practice.correction','practice.retestResult')"));
            assertEquals(1,WorkspaceDatabase.integer(c,"SELECT count(*) FROM material_command_receipt WHERE operation='practice.reassessment'"));
            assertEquals(1,WorkspaceDatabase.integer(c,"SELECT count(*) FROM summary_task WHERE state='SUCCEEDED'"));
            assertEquals("FULL",WorkspaceMaterials.first(c,"SELECT audience FROM summary_task"));
            String save=WorkspaceMaterials.first(c,"SELECT save_id FROM summary_task");
            String ref=WorkspaceMaterials.first(c,"SELECT file_ref FROM summary_task");
            assertNotNull(ref);
            assertEquals("# 总结",java.nio.file.Files.readString(root.resolve("summaries").resolve(ref)));
            assertEquals("revision",WorkspaceMaterials.first(c,"SELECT json_extract(source_snapshot,'$.revisionId') FROM citation WHERE eid=(SELECT eid FROM adoption ORDER BY rowid DESC LIMIT 1)"));
            assertEquals("fragment",WorkspaceMaterials.first(c,"SELECT json_extract(source_snapshot,'$.fragmentId') FROM citation WHERE eid=(SELECT eid FROM adoption ORDER BY rowid DESC LIMIT 1)"));
            String metrics=WorkspaceChecks.metrics(c,sid,save);
            assertTrue(metrics.contains("# 本轮复盘"),metrics);
            assertTrue(metrics.contains("追问 1 次"),metrics);
            assertTrue(metrics.contains("2 次独立，1 次辅助"),metrics);
            assertTrue(metrics.contains("独立覆盖率 1/2"),metrics);
            assertTrue(metrics.contains("清单进度 1/2"),metrics);
            assertEquals("SAVED",WorkspaceMaterials.first(c,"SELECT state FROM draft WHERE sid='"+sid+"' ORDER BY rowid DESC LIMIT 1"));
            assertEquals(1,WorkspaceDatabase.integer(c,"SELECT count(*) FROM savepoint_record WHERE finished=0"));
        }
    }

    @Test void desktopReadBackAndHistoryComeFromCanonicalSessionNotReceipts(@TempDir Path root) throws Exception {
        var db=WorkspaceDatabase.open(root.resolve("canonical-read.sqlite3"));
        try(var c=db.connect();var sql=c.createStatement()) {
            sql.execute("INSERT INTO project VALUES('P','test')");
            sql.execute("UPDATE material_project_scope SET scope_ref='S' WHERE project_id='P'");
            sql.execute("INSERT INTO material_revision(project_id,revision_id,document_id,source_version,parse_version,chunk_version,scope_hash,fragment_count) VALUES('P','revision','doc','revision','markdown-v1','chunk','scope',1)");
            sql.execute("INSERT INTO material_fragment VALUES('P','revision','fragment','line 1','hash','规则原文')");
            sql.execute("UPDATE material_revision SET state='READY' WHERE project_id='P' AND revision_id='revision'");
        }
        var source=new WorkspaceChecks.Source("revision","fragment","规则原文");
        var calls=new AtomicInteger();
        var service=new LivePractice(db,(c,p,s)->java.util.List.of(source),root.resolve("budget"),(key,prompt)-> {
            int n=calls.incrementAndGet();
            return new DeepSeekFlash.Reply(switch(n) {
                case 1 -> "{\"title\":\"规则\",\"quote\":\"规则原文\",\"start\":0,\"end\":4}";
                case 2 -> "{\"question\":\"原题？\"}";
                case 3 -> "{\"status\":\"INCORRECT\",\"detail\":\"首答错误\",\"quote\":\"错答\",\"start\":0,\"end\":2}";
                case 4 -> "{\"question\":\"追问？\"}";
                case 5 -> "{\"status\":\"SUPPORTED\",\"detail\":\"补答正确\",\"quote\":\"正确补答\",\"start\":0,\"end\":4}";
                case 6 -> "{\"markdown\":\"# 规范总结\"}";
                default -> throw new AssertionError("unexpected request "+n);
            },10,10);
        });
        var frame=new JsonMapper().createObjectNode().put("projectId","P").put("scopeRef","S")
                .put("action","preview").put("index",0).put("requestId","a".repeat(32)).put("credential","fake");
        var preview=service.run(frame);
        frame.put("action","question").put("confirmed",true).put("digest",preview.get("digest").toString());
        service.run(frame);
        frame.put("action","evaluate").put("answer","错答").put("requestId","b".repeat(32));
        service.run(frame);
        frame.put("action","follow").put("answer","").put("requestId","c".repeat(32));
        service.run(frame);
        frame.put("action","correct").put("answer","正确补答").put("requestId","d".repeat(32));
        service.run(frame);
        frame.put("action","summary").put("answer","").put("requestId","e".repeat(32));
        var summed=service.run(frame);
        assertNotNull(summed.get("summary"),summed.toString());
        assertEquals(6,calls.get());
        try(var c=db.connect();var sql=c.createStatement()) {
            sql.execute("UPDATE material_command_receipt SET response_json=json_set(response_json,'$.title','篡改标题','$.prompt','篡改题面') WHERE operation='practice.question'");
            sql.execute("UPDATE material_command_receipt SET response_json=json_set(response_json,'$.answer','篡改回答','$.status','UNCERTAIN','$.detail','篡改说明') WHERE operation='practice.result'");
            sql.execute("UPDATE material_command_receipt SET response_json=json_set(response_json,'$.prompt','篡改追问') WHERE operation='practice.follow'");
            sql.execute("UPDATE material_command_receipt SET response_json=json_set(response_json,'$.answer','篡改补答','$.status','INCORRECT','$.detail','篡改补判') WHERE operation='practice.correction'");
            sql.execute("UPDATE material_command_receipt SET response_json=json_set(response_json,'$.markdown','# 篡改总结') WHERE operation='practice.summary'");
            sql.execute("UPDATE material_command_receipt SET response_json=json_set(response_json,'$.points[0].title','篡改要点') WHERE operation='practice.points'");
        }
        var read=service.run(frame.put("action","preview").put("index",0));
        assertEquals("规则",((tools.jackson.databind.JsonNode)read.get("question")).path("title").asString());
        assertEquals("原题？",((tools.jackson.databind.JsonNode)read.get("question")).path("prompt").asString());
        assertEquals("错答",((tools.jackson.databind.JsonNode)read.get("result")).path("answer").asString());
        assertEquals("INCORRECT",((tools.jackson.databind.JsonNode)read.get("result")).path("status").asString());
        assertEquals("首答错误",((tools.jackson.databind.JsonNode)read.get("result")).path("detail").asString());
        assertEquals("追问？",((tools.jackson.databind.JsonNode)read.get("follow")).path("prompt").asString());
        assertEquals("正确补答",((tools.jackson.databind.JsonNode)read.get("correction")).path("answer").asString());
        assertEquals("SUPPORTED",((tools.jackson.databind.JsonNode)read.get("correction")).path("status").asString());
        assertEquals("# 规范总结",((tools.jackson.databind.JsonNode)read.get("summary")).path("markdown").asString());
        assertNull(read.get("draft"));
        var review=service.run(frame.put("action","review").put("index",0));
        assertEquals("规则",((tools.jackson.databind.JsonNode)review.get("question")).path("title").asString());
        assertEquals("INCORRECT",((tools.jackson.databind.JsonNode)review.get("result")).path("status").asString());
        assertEquals("正确补答",((tools.jackson.databind.JsonNode)review.get("correction")).path("answer").asString());
        assertEquals("# 规范总结",((tools.jackson.databind.JsonNode)review.get("summary")).path("markdown").asString());
        var history=new JsonMapper().valueToTree(service.run(frame.put("action","history").put("index",0)));
        assertEquals(1,history.at("/items/0/done").asInt());
        assertEquals(1,history.at("/items/0/total").asInt());
        assertEquals(0,history.at("/items/0/correct").asInt());
        assertEquals(1,history.at("/items/0/fixed").asInt());
        assertEquals("规则",history.at("/items/0/title").asString());
        assertEquals(1,history.at("/items/0/metrics/followUpCount/value").asInt());
        assertEquals(1,history.at("/items/0/metrics/answerModes/independent").asInt());
        assertEquals(1,history.at("/items/0/metrics/answerModes/assisted").asInt());
        assertEquals(0,history.at("/items/0/metrics/supportedQuestionRate/numerator").asInt());
        assertEquals(1,history.at("/items/0/metrics/supportedQuestionRate/denominator").asInt());
        assertEquals(0,history.at("/items/0/metrics/coverage/numerator").asInt());
        assertEquals(1,history.at("/items/0/metrics/coverage/denominator").asInt());
        assertTrue(history.at("/items/0/metrics/questionElapsedMs/available").asBoolean());
        assertTrue(history.at("/items/0/metrics/roundElapsedMs/available").asBoolean());
        assertEquals(6,calls.get());
    }
}
