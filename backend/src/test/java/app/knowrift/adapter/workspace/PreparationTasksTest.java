package app.knowrift.adapter.workspace;

import static org.junit.jupiter.api.Assertions.*;
import app.knowrift.adapter.agent.springai.DeepSeekFlash;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class PreparationTasksTest {
    private static final JsonMapper JSON=new JsonMapper();

    @Test void reportsProgressWithoutWaitingForModelAndResumesAfterPause(@TempDir Path root) throws Exception {
        var db=workspace(root);
        var entered=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        var calls=new AtomicInteger();
        var practice=new LivePractice(db,(c,p,s)->List.of(source()),root.resolve("budget"),(key,prompt)->{
            if (calls.incrementAndGet()==1) {
                entered.countDown();
                try { if (!release.await(8,TimeUnit.SECONDS)) throw new IOException("TIMEOUT"); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException(e); }
                return reply("{\"summary\":\"数据库连接池背景\"}");
            }
            assertEquals("SEMANTIC_EXTRACT",JSON.readTree(prompt).path("task").asText());
            return reply("{\"points\":[{\"title\":\"连接复用\",\"quote\":\"连接池在借用后复用连接。\",\"kind\":\"ANSWERABLE\"}]}");
        });
        var tasks=new PreparationTasks(db,practice,v->true);
        try {
            assertNotNull(tasks.start(frame()).get("task"));
            assertTrue(entered.await(4,TimeUnit.SECONDS));
            assertEquals("running",first(tasks).path("state").asText());
            assertEquals(0,first(tasks).path("progress").path("contextsDone").asInt());
            assertNotNull(tasks.start(frame()).get("task"));
            assertEquals(1,calls.get());
            assertEquals("pausing",JSON.valueToTree(tasks.pause(frame()).get("task")).path("state").asText());
        } finally { release.countDown(); }
        var paused=await(tasks,"paused");
        assertEquals(1,paused.path("progress").path("contextsDone").asInt());
        assertEquals(1,calls.get());
        var reopened=new PreparationTasks(WorkspaceDatabase.open(root.resolve("workspace.sqlite3")),practice,v->true);
        assertEquals("paused",first(reopened).path("state").asText());
        reopened.start(frame());
        var complete=await(reopened,"complete");
        assertEquals(1,complete.path("progress").path("points").asInt());
        assertEquals(2,calls.get());
        assertFalse(complete.toString().contains("synthetic-secret"));
    }

    @Test void surfacesFailureAndRequiresNewConfirmation(@TempDir Path root) throws Exception {
        var db=workspace(root);
        var calls=new AtomicInteger();
        var practice=new LivePractice(db,(c,p,s)->List.of(source()),root.resolve("budget"),(key,prompt)->{
            calls.incrementAndGet();
            return reply("{}");
        });
        var tasks=new PreparationTasks(db,practice,v->true);
        var frame=frame();
        assertEquals("INVALID_SETTINGS_REQUEST",tasks.start(frame.deepCopy().put("confirmed",false)).get("code"));
        tasks.start(frame);
        var failed=await(tasks,"failed");
        assertEquals("FIELD_MISSING",failed.path("error").path("diagnostic").path("reason").asText());
        assertEquals(1,calls.get());
        var reopened=new PreparationTasks(db,practice,v->true);
        assertEquals("failed",first(reopened).path("state").asText());
        assertEquals(1,calls.get());
    }

    private static WorkspaceDatabase workspace(Path root) throws Exception {
        var db=WorkspaceDatabase.open(root.resolve("workspace.sqlite3"));
        try (var c=db.connect();var sql=c.createStatement()) {
            sql.execute("INSERT INTO project VALUES('P','项目')");
            sql.execute("UPDATE material_project_scope SET scope_ref='S' WHERE project_id='P'");
        }
        return db;
    }
    private static WorkspaceChecks.Source source() {
        String text="连接池在借用后复用连接。";
        return new WorkspaceChecks.Source("r1","f1",text,0,text.length(),true);
    }
    private static tools.jackson.databind.node.ObjectNode frame() {
        return JSON.createObjectNode().put("projectId","P").put("scopeRef","S").put("configVersion",1)
                .put("credential","synthetic-secret").put("confirmed",true);
    }
    private static DeepSeekFlash.Reply reply(String reply) { return new DeepSeekFlash.Reply(reply,10,10); }
    private static JsonNode first(PreparationTasks tasks) throws Exception {
        return JSON.valueToTree(tasks.list().get("items")).path(0);
    }
    private static JsonNode await(PreparationTasks tasks,String state) throws Exception {
        for (int i=0;i<180;i++) {
            var item=first(tasks);
            if (state.equals(item.path("state").asText()) && !tasks.active("P","S")) return item;
            Thread.sleep(25);
        }
        throw new AssertionError("Expected "+state+", actual "+first(tasks));
    }
}
