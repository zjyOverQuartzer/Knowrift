package app.knowrift.adapter.workspace;

import static org.junit.jupiter.api.Assertions.*;
import app.knowrift.adapter.agent.springai.DeepSeekFlash;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class SemanticPracticeTest {
    private static final JsonMapper JSON = new JsonMapper();

    @Test void documentContextFiltersCompanyAndPreservesInterviewQuestion(@TempDir Path root) throws Exception {
        var db = WorkspaceDatabase.open(root.resolve("workspace.sqlite3"));
        try (var c=db.connect();var sql=c.createStatement()) {
            sql.execute("INSERT INTO project VALUES('P','test')");
            sql.execute("UPDATE material_project_scope SET scope_ref='S' WHERE project_id='P'");
        }
        String heading="# 示例公司", content="栈遵循后进先出。\n1. 怎样实现线程池？", whole=heading+"\n"+content;
        var chunks=List.of(source("f1",heading,0),source("f2",content,heading.length()+1));
        var calls=new AtomicInteger();
        LivePractice.Sender sender=(key,prompt)->{
            var data=JSON.readTree(prompt);
            return switch (calls.incrementAndGet()) {
                case 1 -> {
                    assertEquals(SemanticPractice.CONTEXT,data.path("task").asText());
                    assertEquals(whole,data.path("text").asText());
                    yield reply("{\"summary\":\"示例公司是公司名。这是面试笔记。\"}");
                }
                case 2 -> {
                    assertEquals(SemanticPractice.EXTRACT,data.path("task").asText());
                    assertTrue(data.path("context").asText().contains("公司名"));
                    assertEquals(content,data.path("passage").asText());
                    yield reply("""
                            {"points":[{"title":"栈的顺序","quote":"栈遵循后进先出。","kind":"ANSWERABLE"},
                            {"title":"线程池","quote":"1. 怎样实现线程池？","kind":"QUESTION_ONLY"}]}
                            """);
                }
                case 3 -> {
                    assertEquals(SemanticPractice.QUESTION,data.path("task").asText());
                    yield reply("{\"question\":\"这个标题指的是什么？\"}");
                }
                default -> throw new AssertionError("Unexpected model call");
            };
        };
        var ledger=root.resolve("budget");
        var service=new LivePractice(db,(c,p,s)->chunks,ledger,sender);
        var frame=JSON.createObjectNode().put("projectId","P").put("scopeRef","S").put("index",0)
                .put("credential","synthetic").put("action","preview");
        var state=service.run(frame);
        assertNull(state.get("question"));
        var unconfirmed=service.run(frame.deepCopy().put("action","question").put("digest",state.get("digest").toString()));
        assertEquals("INVALID_SETTINGS_REQUEST",unconfirmed.get("code"));
        for(int step=1;step<=5;step++) {
            if(step==2) service=new LivePractice(WorkspaceDatabase.open(root.resolve("workspace.sqlite3")),(c,p,s)->chunks,ledger,sender);
            state=service.run(frame.put("action","question").put("confirmed",true).put("digest",state.get("digest").toString())
                    .put("requestId",String.format("%032x",step)));
            assertNull(state.get("code"),state.toString());
            if(step==4) assertEquals(true,state.get("filteredQuestion"));
        }
        var question=(JsonNode)state.get("question");
        assertEquals("怎样实现线程池？",question.path("prompt").asText());
        assertFalse(question.path("answerBasis").asBoolean(true));
        var evaluated=service.run(frame.put("action","evaluate").put("answer","我的练习答案")
                .put("digest",state.get("digest").toString()).put("requestId","a".repeat(32)));
        assertEquals("UNCERTAIN",JSON.valueToTree(evaluated.get("result")).path("status").asText(),evaluated.toString());
        assertEquals(3,calls.get());
    }

    @Test void titleOnlyEvidenceCannotBecomeAKnowledgePoint() {
        var source=source("f1","# 示例公司\n正文有一个可检验的事实。",0);
        var batch=SemanticPractice.checkPoints(JSON.readTree("""
                {"points":[{"title":"示例公司","quote":"# 示例公司","kind":"ANSWERABLE"},
                {"title":"事实","quote":"正文有一个可检验的事实。","kind":"ANSWERABLE"}]}
                """),source);
        var points=SemanticPractice.sortedPoints(batch.path("points"));
        assertEquals(1,points.size());
        assertEquals(7,points.get(0).path("start").asInt());
    }

    @Test void allowsSharedAndOverlappingEvidenceAndSortsBySourcePosition() {
        var source=source("f1","甲使用队列。任务先进先出。乙使用栈。",20);
        var batch=SemanticPractice.checkPoints(JSON.readTree("""
                {"points":[
                  {"title":"后段","quote":"乙使用栈。","kind":"ANSWERABLE"},
                  {"title":"容器","quote":"甲使用队列。任务先进先出。","kind":"ANSWERABLE"},
                  {"title":"顺序","quote":"任务先进先出。","kind":"ANSWERABLE"},
                  {"title":"同一句不同考点","quote":"任务先进先出。","kind":"ANSWERABLE"},
                  {"title":"顺序","quote":"任务先进先出。","kind":"ANSWERABLE"}
                ]}
                """),source);
        assertTrue(batch.path("pending").isEmpty());
        var points=SemanticPractice.sortedPoints(batch.path("points"));
        assertEquals(List.of("容器","顺序","同一句不同考点","后段"), points.stream().map(p->p.path("title").asText()).toList());
        assertEquals(20,points.get(0).path("start").asInt());
        assertEquals(points.get(1).path("start"),points.get(2).path("start"));
        assertTrue(points.get(0).path("end").asInt()>points.get(1).path("start").asInt());
    }

    @Test void savesValidPointsAndRetriesOnlyPendingQuotesAfterRestart(@TempDir Path root) throws Exception {
        var dbPath=root.resolve("workspace.sqlite3");
        var db=WorkspaceDatabase.open(dbPath);
        try (var c=db.connect();var sql=c.createStatement()) {
            sql.execute("INSERT INTO project VALUES('P','test')");
            sql.execute("UPDATE material_project_scope SET scope_ref='S' WHERE project_id='P'");
        }
        var chunks=List.of(source("f1","甲使用队列。任务先进先出。乙使用队列。任务先进先出。",0));
        var calls=new AtomicInteger();
        LivePractice.Sender sender=(key,prompt)->{
            var request=JSON.readTree(prompt);
            return switch(calls.incrementAndGet()) {
                case 1 -> reply("{\"summary\":\"队列与任务顺序\"}");
                case 2 -> reply("""
                        {"points":[
                          {"title":"队列","quote":"甲使用队列。","kind":"ANSWERABLE"},
                          {"title":"任务顺序","quote":"任务先进先出。","kind":"ANSWERABLE"},
                          {"title":"另一队列","quote":"乙也使用队列。","kind":"ANSWERABLE"}
                        ]}
                        """);
                case 3 -> {
                    assertEquals(List.of(2,3),request.path("targets").valueStream().map(n->n.path("item").asInt()).toList());
                    yield reply("""
                            {"repairs":[{"item":2,"quote":"甲使用队列。任务先进先出。"},{"item":3,"quote":"乙也使用队列。"}]}
                            """);
                }
                case 4 -> {
                    assertEquals(1,request.path("targets").size());
                    assertEquals(3,request.path("targets").path(0).path("item").asInt());
                    yield reply("""
                            {"repairs":[{"item":3,"quote":"乙使用队列。"}]}
                            """);
                }
                default -> throw new AssertionError("Unexpected request");
            };
        };
        var service=new LivePractice(db,(c,p,s)->chunks,root.resolve("budget"),sender);
        var frame=JSON.createObjectNode().put("projectId","P").put("scopeRef","S").put("index",0)
                .put("credential","synthetic").put("confirmed",true);
        for (int i=1;i<=4;i++) {
            if (i==3) service=new LivePractice(WorkspaceDatabase.open(dbPath),(c,p,s)->chunks,root.resolve("budget"),sender);
            var preview=service.run(frame.deepCopy().put("action","preview"));
            assertEquals(i-1,calls.get());
            var step=service.run(frame.deepCopy().put("action","prepare-step").put("digest",preview.get("digest").toString())
                    .put("requestId",String.format("%032x",i)));
            var diagnostic=JSON.valueToTree(step.get("diagnostic"));
            if (i==2 || i==3) {
                assertEquals(i==2?"POINT_EVIDENCE_AMBIGUOUS":"POINT_EVIDENCE_NOT_FOUND",diagnostic.path("reason").asText());
                assertEquals(i,diagnostic.path("item").asInt());
                assertEquals(i-1,diagnostic.path("accepted").asInt());
                assertEquals(4-i,diagnostic.path("remaining").asInt());
                assertEquals(0,JSON.valueToTree(preview.get("preparation")).path("passagesDone").asInt());
            } else assertNull(step.get("code"),step.toString());
            assertEquals(i,calls.get());
        }
        try(var c=db.connect()) {
            assertEquals(0,WorkspaceDatabase.integer(c,"SELECT count(*) FROM material_command_receipt WHERE operation='practice.pointRepair'"));
            assertEquals(0,WorkspaceDatabase.integer(c,"SELECT count(*) FROM material_command_receipt WHERE operation='practice.question'"));
            var saved=WorkspaceMaterials.first(c,"SELECT response_json FROM material_command_receipt WHERE operation='practice.points'");
            assertEquals(3,JSON.readTree(saved).path("points").size());
        }
    }

    @Test void returnsSpecificValidationFailuresAndKeepsCheckpoint(@TempDir Path root) throws Exception {
        var db=WorkspaceDatabase.open(root.resolve("workspace.sqlite3"));
        try (var c=db.connect();var sql=c.createStatement()) {
            sql.execute("INSERT INTO project VALUES('P','test')");
            sql.execute("UPDATE material_project_scope SET scope_ref='S' WHERE project_id='P'");
        }
        var chunks=List.of(source("f1","栈遵循后进先出。",0));
        var output=new java.util.concurrent.atomic.AtomicReference<String>();
        var service=new LivePractice(db,(c,p,s)->chunks,root.resolve("budget"),(credential,prompt)->reply(output.get()));
        var frame=JSON.createObjectNode().put("projectId","P").put("scopeRef","S").put("index",0)
                .put("credential","synthetic").put("confirmed",true).put("action","preview");
        var before=service.run(frame);
        frame.put("digest",before.get("digest").toString()).put("action","question");
        var cases=List.of("{}", "{\"summary\":42}", "{\"summary\":\" \"}", "{");
        var reasons=List.of("FIELD_MISSING","FIELD_NOT_TEXT","FIELD_EMPTY","MODEL_JSON_INVALID");
        for (int i=0;i<cases.size();i++) {
            output.set(cases.get(i));
            var failure=service.run(frame.put("requestId",String.format("%032x",i+1)));
            JsonNode diagnostic=JSON.valueToTree(failure.get("diagnostic"));
            assertEquals(reasons.get(i),diagnostic.path("reason").asText(),failure.toString());
            assertEquals("document-context",diagnostic.path("stage").asText());
            assertEquals(1,diagnostic.path("batch").asInt());
            assertEquals(before.get("preparation"),service.run(frame.deepCopy().put("action","preview")).get("preparation"));
        }
        String summary="甲".repeat(240)+"。要点位于摘要结尾，请完整保留它。";
        assertEquals(257,summary.length());
        output.set(JSON.createObjectNode().put("summary",summary).toString());
        JsonNode progress=JSON.valueToTree(service.run(frame.put("requestId","a".repeat(32))).get("preparation"));
        assertEquals(1,progress.path("contextsDone").asInt());
        try (var c=db.connect();var q=c.createStatement();
             var result=q.executeQuery("SELECT response_json FROM material_command_receipt WHERE operation='practice.documentContext'")) {
            assertTrue(result.next());
            JsonNode saved=JSON.readTree(result.getString(1));
            assertEquals(summary,saved.path("summary").asText());
            assertEquals(0,saved.path("start").asInt(-1));
            assertEquals(chunks.get(0).end(),saved.path("end").asInt(-1));
        }
    }

    @Test void preparesAllDocumentsBeforeIssuingAnyQuestionAndResumesFromDisk(@TempDir Path root) throws Exception {
        var dbPath=root.resolve("workspace.sqlite3");
        var db=WorkspaceDatabase.open(dbPath);
        try (var c=db.connect();var sql=c.createStatement()) {
            sql.execute("INSERT INTO project VALUES('P','test')");
            sql.execute("UPDATE material_project_scope SET scope_ref='S' WHERE project_id='P'");
        }
        String first="栈遵循后进先出。", second="队列遵循先进先出。";
        var chunks=List.of(source("f1",first,0),
                new WorkspaceChecks.Source("r2","f1",second,0,second.length(),true));
        var calls=new java.util.ArrayList<String>();
        LivePractice.Sender sender=(key,prompt)->{
            var data=JSON.readTree(prompt);
            String task=data.path("task").asText();
            calls.add(task);
            return switch (task) {
                case SemanticPractice.CONTEXT -> reply("{\"summary\":\"数据结构资料\"}");
                case SemanticPractice.EXTRACT -> reply(JSON.createObjectNode().set("points",JSON.createArrayNode().add(
                        JSON.createObjectNode().put("title","取出顺序").put("quote",data.path("passage").asText())
                                .put("kind","ANSWERABLE"))).toString());
                case SemanticPractice.QUESTION -> reply("{\"question\":\"栈按照什么顺序取出元素？\"}");
                default -> throw new AssertionError(task);
            };
        };
        var ledger=root.resolve("budget");
        var live=new LivePractice(db,(c,p,s)->chunks,ledger,sender);
        var frame=JSON.createObjectNode().put("projectId","P").put("scopeRef","S").put("index",0)
                .put("credential","synthetic").put("confirmed",true).put("action","preview");
        var state=live.run(frame);
        for (int step=0;step<=4;step++) {
            if (step==3) {
                live=new LivePractice(WorkspaceDatabase.open(dbPath),(c,p,s)->chunks,ledger,sender);
                state=live.run(frame.deepCopy().put("action","preview").put("index",-1));
            }
            JsonNode progress=JSON.valueToTree(state.get("preparation"));
            assertEquals(2,progress.path("contextsTotal").asInt());
            assertEquals(2,progress.path("passagesTotal").asInt());
            assertEquals(Math.min(step,2),progress.path("contextsDone").asInt());
            assertEquals(Math.max(0,step-2),progress.path("passagesDone").asInt());
            assertEquals(Math.max(0,step-2),progress.path("points").asInt());
            assertEquals(4-step,progress.path("requestsRemaining").asInt());
            assertEquals(step==4,progress.path("complete").asBoolean());
            assertEquals(step,calls.size());
            assertNull(state.get("question"));
            state=live.run(frame.put("action","question").put("digest",state.get("digest").toString())
                    .put("requestId",String.format("%032x",step+1)));
        }
        assertNotNull(state.get("question"));
        assertEquals(List.of(SemanticPractice.CONTEXT,SemanticPractice.CONTEXT,SemanticPractice.EXTRACT,
                SemanticPractice.EXTRACT,SemanticPractice.QUESTION),calls);
    }

    private static WorkspaceChecks.Source source(String fragment,String text,int start) {
        return new WorkspaceChecks.Source("r",fragment,text,start,start+text.length(),true);
    }

    private static DeepSeekFlash.Reply reply(String text) { return new DeepSeekFlash.Reply(text,10,10); }
}
