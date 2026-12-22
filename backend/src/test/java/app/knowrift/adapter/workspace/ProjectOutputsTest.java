package app.knowrift.adapter.workspace;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static app.knowrift.adapter.workspace.WorkspaceMaterials.update;
import static org.junit.jupiter.api.Assertions.*;

class ProjectOutputsTest {
    @Test void exportsCommittedVersionsAndPreservesAnExternalEdit(@TempDir Path temp) throws Exception {
        var work=Files.createDirectory(temp.toRealPath().resolve("workspace"));
        var source=Files.createDirectory(temp.toRealPath().resolve("数据结构 复习"));
        Files.writeString(source.resolve("原有资料.md"),"原始资料");
        var db=WorkspaceDatabase.open(work.resolve("test.sqlite3"));
        var p=UUID.randomUUID().toString();
        var sid=UUID.randomUUID().toString();
        var save=UUID.randomUUID().toString();
        var did=UUID.randomUUID().toString();
        assertEquals("DEFAULT",ProjectOutputs.sync(db,p));
        var output=Files.createDirectory(source.resolve("知隙输出"));
        var exports=Files.createDirectory(output.resolve("导出"));
        Files.writeString(output.resolve(".knowrift-project"),p);
        var binding=Files.createDirectory(work.resolve("project-output")).resolve(p+".path");
        Files.writeString(binding,source.toString());
        var summaries=Files.createDirectory(work.resolve("summaries"));
        try (var c=db.connect()) {
            update(c,"INSERT INTO project VALUES (?,?)",p,"测试");
            update(c,"INSERT INTO session(sid,project_id,mode,topic) VALUES (?,?,'DAILY','测试')",sid,p);
            update(c,"INSERT INTO draft VALUES (?,?,NULL,'ACTIVE',0,0,0,'{}')",sid,did);
            update(c,"INSERT INTO savepoint_record VALUES (?,?,?,1,0)",sid,save,did);
            assertEquals("PENDING",ProjectOutputs.sync(db,p));
            var v1=summary(summaries,sid,save,1,"初版总结");
            update(c,"INSERT INTO summary_task VALUES ('FULL',?,?,'SUCCEEDED',?)",sid,save,v1);
            assertEquals("SAVED",ProjectOutputs.sync(db,p,sid,save));
            var latest=output.resolve("学习总结.md");
            assertEquals("初版总结",Files.readString(latest));

            var v2=summary(summaries,sid,save,2,"知隙内编辑");
            update(c,"UPDATE summary_task SET file_ref=? WHERE sid=?",v2,sid);
            db=WorkspaceDatabase.open(work.resolve("test.sqlite3"));
            assertEquals("SAVED",ProjectOutputs.sync(db,p,sid,save));
            assertEquals("知隙内编辑",Files.readString(latest));
            Files.writeString(latest,"用户在编辑器中改过");

            var v3=summary(summaries,sid,save,3,"另一个版本");
            update(c,"UPDATE summary_task SET file_ref=? WHERE sid=?",v3,sid);
            assertEquals("USER_COPY_PRESERVED",ProjectOutputs.sync(db,p,sid,save));
            assertEquals("用户在编辑器中改过",Files.readString(latest));
            assertEquals("另一个版本",Files.readString(exports.resolve("学习总结-"+sid+"-"+save+"-v3.md")));
            try (var entries=Files.list(exports)) { assertEquals(3,entries.count()); }
            assertEquals("原始资料",Files.readString(source.resolve("原有资料.md")));
            Files.writeString(output.resolve(".knowrift-project"),UUID.randomUUID().toString());
            assertEquals("UNAVAILABLE",ProjectOutputs.sync(db,p));
        }
    }

    private static String summary(Path path,String session,String save,int v,String text) throws Exception {
        var reference=session+"-"+save+"-v"+v+"-"+ImportFiles.sha(text.getBytes(StandardCharsets.UTF_8))+".md";
        Files.writeString(path.resolve(reference),text);
        return reference;
    }
}
