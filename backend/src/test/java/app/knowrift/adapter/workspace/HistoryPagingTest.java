package app.knowrift.adapter.workspace;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

class HistoryPagingTest {
    @Test void olderSessionsAreReachableEvenWithoutSavepoints(@TempDir Path root) throws Exception {
        var db=WorkspaceDatabase.open(root.resolve("history.sqlite3"));
        try(var c=db.connect()) {
            WorkspaceMaterials.update(c,"INSERT INTO project VALUES('P','test')");
            for(int i=0;i<55;i++) WorkspaceMaterials.update(c,
                    "INSERT INTO session(sid,project_id,mode,topic) VALUES(?,'P','DAILY','同名')","s"+(100+i));
        }
        var checks=new WorkspaceChecks(db,null,root,false);
        var json=new JsonMapper();
        var first=json.valueToTree(checks.history("P",null));
        assertEquals(50,first.path("items").size());
        var second=json.valueToTree(checks.history("P",first.path("nextCursor").asText()));
        assertEquals(5,second.path("items").size());
        assertEquals("s150",second.at("/items/0/sessionId").asText());
        assertTrue(second.path("nextCursor").isNull());
        assertThrows(RuntimeException.class,()->checks.history("P","-1"));
    }
}
