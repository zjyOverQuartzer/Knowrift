package app.knowrift.adapter.workspace;

import app.knowrift.session.api.Checks;
import app.knowrift.materials.api.Materials.Scope;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import static app.knowrift.adapter.workspace.WorkspaceMaterials.*;
import static org.junit.jupiter.api.Assertions.*;

class ReviewFlowTest {
    interface Clock extends com.sun.jna.win32.StdCallLibrary { long GetTickCount64(); }

    @Test void savedReviewAndDiscardAreSeparate(@TempDir Path temp) throws Exception {
        var root=temp.toRealPath();
        var db=WorkspaceDatabase.open(root.resolve("test.sqlite3"));
        var mapper=new JsonMapper();
        var token="ab".repeat(32);
        var files=new ImportFiles(root,"local",token,mapper);
        String rev=UUID.randomUUID().toString();
        var bytes="# 知隙检验夹具\n\n进程拥有独立的地址空间。\n\n同一进程的线程共享地址空间。".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        files.persist(rev,bytes);
        try(var c=db.connect()) {
            update(c,"INSERT INTO project VALUES('P','fixture')");
            update(c,"INSERT INTO material_import_task VALUES('t','P','ref',?,'a.md',?,?,'QUEUED',NULL)",rev,bytes.length,ImportFiles.sha(bytes));
            var checks=new WorkspaceChecks(db,files,root,true);
            try(var materials=new WorkspaceMaterials(db,root,"local",token)) {
                var scope=materials.readScope("P",null);
                for(int i=0;i<100 && !scope.pending().isEmpty();i++) {
                    Thread.sleep(100);
                    scope=materials.readScope("P",null);
                }
                var saved=(Scope)materials.selectScope("P","choose",scope.scopeVersion(),List.of(rev)).data();
                checks.start("P",saved.scopeRef(),"start");
            }
            var sid=first(c,"SELECT sid FROM session");
            var did=first(c,"SELECT did FROM draft");
            var pos=mapper.readTree(first(c,"SELECT position_json FROM draft"));
            var qid=pos.path("questionId").asString();
            var identity=new Checks.Identity("P",sid,did,0,pos.at("/presentation/presentationId").asString(),qid);
            var segment=pos.at("/input/segmentId").asString();
            var answer="进程各有独立的地址空间。";
            checks.present(identity,"show",10);
            checks.edit(identity,"edit",segment,0,answer);
            long tick=com.sun.jna.Native.load("kernel32",Clock.class).GetTickCount64();
            checks.submit("submit",new Checks.Answer(identity,1,segment,1,answer,900,tick,tick+60000));
            for(int i=0;i<100 && first(c,"SELECT eid FROM adoption")==null;i++) Thread.sleep(100);
            var eid=first(c,"SELECT eid FROM adoption");
            assertNotNull(eid,first(c,"SELECT reason FROM attempt"));
            var aid=first(c,"SELECT aid FROM answer");
            checks.progress("P",sid,did,2,qid,aid,"next");
            checks.close("P",sid,did,3,null,"SAVE","save",0);
            var base=first(c,"SELECT head_save_id FROM session");
            checks.continueSession("P",sid,base,"continue");
            var draft=first(c,"SELECT did FROM draft WHERE state='ACTIVE'");
            update(c,"CREATE TRIGGER fail_progress BEFORE INSERT ON progress BEGIN SELECT RAISE(ABORT,'injected'); END");
            assertThrows(RuntimeException.class,()->checks.review("P",sid,draft,0,aid,eid,"核对证据","review"));
            assertEquals("1",first(c,"SELECT count(*) FROM evaluation"));
            update(c,"DROP TRIGGER fail_progress");
            assertEquals(201,checks.review("P",sid,draft,0,aid,eid,"核对证据","review").status());
            assertEquals(200,checks.review("P",sid,draft,0,aid,eid,"核对证据","review").status());
            assertEquals("2",first(c,"SELECT count(*) FROM evaluation"));
            checks.close("P",sid,draft,1,base,"DISCARD","discard",0);
            assertEquals("1",first(c,"SELECT count(*) FROM evaluation"));
            assertEquals(eid,first(c,"SELECT eid FROM adoption"));
            checks.continueSession("P",sid,base,"again");
            var last=first(c,"SELECT did FROM draft WHERE state='ACTIVE'");
            checks.review("P",sid,last,0,aid,eid,"重新核对","save-review");
            checks.close("P",sid,last,1,base,"SAVE","save2",0);
            assertEquals("2",first(c,"SELECT count(*) FROM adoption"));
            assertEquals("1",first(c,"SELECT count(*) FROM advancement"));
            assertEquals("2",first(c,"SELECT count(*) FROM question"));
            assertEquals("1",first(c,"SELECT count(*) FROM evaluation WHERE reviewed_eid=?",eid));
            assertEquals(WorkspaceChecks.metrics(c,sid,base),WorkspaceChecks.metrics(c,sid,first(c,"SELECT head_save_id FROM session")));
            for(int i=0;i<100 && !"2".equals(first(c,"SELECT count(*) FROM summary_task WHERE state='SUCCEEDED'"));i++) Thread.sleep(100);
            assertEquals("2",first(c,"SELECT count(*) FROM summary_task WHERE state='SUCCEEDED'"));
            synchronized(checks) { assertNull(first(c,"PRAGMA foreign_key_check")); }
            var reopened=WorkspaceDatabase.open(root.resolve("test.sqlite3"));
            var restored=new WorkspaceChecks(reopened,files,root,true);
            var head=first(c,"SELECT head_save_id FROM session");
            restored.continueSession("P",sid,head,"resume");
            var resumed=first(c,"SELECT did FROM draft WHERE state='ACTIVE'");
            var next=mapper.readTree(first(c,"SELECT position_json FROM draft WHERE state='ACTIVE'"));
            var second=next.path("questionId").asString();
            assertNotEquals(qid,second);
            var secondIdentity=new Checks.Identity("P",sid,resumed,0,next.at("/presentation/presentationId").asString(),second);
            var segment2=next.at("/input/segmentId").asString();
            var answer2="同一进程内的线程共享地址空间。";
            restored.present(secondIdentity,"show2",20);
            restored.edit(secondIdentity,"edit2",segment2,0,answer2);
            long tick2=com.sun.jna.Native.load("kernel32",Clock.class).GetTickCount64();
            restored.submit("submit2",new Checks.Answer(secondIdentity,1,segment2,1,answer2,1200,tick2,tick2+60000));
            for(int i=0;i<100 && first(c,"SELECT eid FROM adoption WHERE did=?",resumed)==null;i++) Thread.sleep(100);
            var aid2=first(c,"SELECT aid FROM answer WHERE did=?",resumed);
            restored.progress("P",sid,resumed,2,second,aid2,"finish");
            restored.close("P",sid,resumed,3,head,"SAVE","final",0);
            var finalHead=first(c,"SELECT head_save_id FROM session");
            for(int i=0;i<100 && !"SUCCEEDED".equals(first(c,"SELECT state FROM summary_task WHERE save_id=?",finalHead));i++) Thread.sleep(100);
            synchronized(restored) {
                var saved=mapper.valueToTree(restored.savepoint("P",sid,finalHead));
                var markdown=saved.path("summaryMarkdown").asString();
                assertTrue(markdown.contains(answer) && markdown.contains(answer2),markdown);
                assertTrue(markdown.contains("本轮用时 2100 毫秒"),markdown);
                assertTrue(markdown.contains("清单进度 2/2"),markdown);
                assertTrue(markdown.contains("独立覆盖率 2/2"),markdown);
                restored.updateSummary("P",sid,finalHead,saved.path("summaryVersion").asInt(),"EDIT",markdown+"个人备注","edit-summary");
                assertTrue(mapper.valueToTree(restored.savepoint("P",sid,finalHead)).path("summaryMarkdown").asString().endsWith("个人备注"));
                assertNull(first(c,"PRAGMA foreign_key_check"));
            }
        }
    }
}
