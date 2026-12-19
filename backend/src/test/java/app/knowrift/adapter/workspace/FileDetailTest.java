package app.knowrift.adapter.workspace;

import app.knowrift.materials.api.Materials.Rejected;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import static app.knowrift.adapter.workspace.WorkspaceMaterials.update;
import static org.junit.jupiter.api.Assertions.*;

class FileDetailTest {
    @Test void previewIsProjectBoundAndIndependentOfStudyScope(@TempDir Path temp) throws Exception {
        var root = temp.toRealPath();
        var db = WorkspaceDatabase.open(root.resolve("test.sqlite3"));
        var token = "ab".repeat(32);
        var files = new ImportFiles(root, "local", token, new JsonMapper());
        var rev = UUID.randomUUID().toString();
        var bad = UUID.randomUUID().toString();
        var text = "# A\r\n" + "知".repeat(23994) + "📝尾";
        try (var c = db.connect()) {
            update(c, "INSERT INTO project VALUES('P','fixture'),('Q','other')");
            for (String id : new String[]{rev, bad}) {
                var bytes = id.equals(rev) ? text.getBytes(StandardCharsets.UTF_8) : new byte[]{(byte)0xff};
                files.persist(id, bytes);
                update(c, "INSERT INTO material_import_task VALUES(?,'P',?,?,'a.md',?,?,'QUEUED',NULL)",
                    id, id, id, bytes.length, ImportFiles.sha(bytes));
            }
            try (var materials = new WorkspaceMaterials(db, root, "local", token)) {
                for (int i=0; i<100 && materials.fileDetail("P",rev).state().equals("QUEUED"); i++) Thread.sleep(100);
                assertEquals("SUCCEEDED", materials.fileDetail("P",rev).stage());
                assertFalse(materials.readParsed("P",rev,null).fragments().isEmpty());
                assertThrows(Rejected.class, () -> materials.readOriginal("P",rev,0,null,null));
                assertThrows(Rejected.class, () -> materials.readParsed("Q",rev,null));
                assertThrows(Rejected.class, () -> materials.fileDetail("Q",rev));
                assertThrows(Rejected.class, () -> materials.readMarkdownSource("Q",rev,0));
                assertThrows(Rejected.class, () -> materials.readMarkdownSource("P",bad,0));
                var first = materials.readMarkdownSource("P",rev,0);
                assertEquals(23999, first.nextOffset());
                var last = materials.readMarkdownSource("P",rev,first.nextOffset());
                assertNull(last.nextOffset());
                assertEquals(text, first.text()+last.text());
            }
        }
    }
}
