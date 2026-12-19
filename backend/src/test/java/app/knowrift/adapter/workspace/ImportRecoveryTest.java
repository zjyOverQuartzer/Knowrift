package app.knowrift.adapter.workspace;

import app.knowrift.materials.api.Materials.Rejected;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import static app.knowrift.adapter.workspace.WorkspaceMaterials.update;
import static org.junit.jupiter.api.Assertions.*;

class ImportRecoveryTest {
    @Test void restartFinalizesCancellationAndPreservesOriginal(@TempDir Path temp) throws Exception {
        var root = temp.toRealPath();
        var db = WorkspaceDatabase.open(root.resolve("test.sqlite3"));
        var token = "ab".repeat(32);
        var files = new ImportFiles(root, "local", token, new JsonMapper());
        var rev = UUID.randomUUID().toString();
        var untouched = UUID.randomUUID().toString();
        byte[] bytes = "原件仍须保存".getBytes(StandardCharsets.UTF_8);
        files.persist(rev, bytes);
        files.persist(untouched, bytes);
        var workerDir = Files.createDirectories(root.resolve("local-runtime/job-abandoned"));
        Files.writeString(workerDir.resolve("worker.py"), "abandoned");
        var other = Files.writeString(workerDir.getParent().resolve("unrelated"), "keep");
        db.write((c, now) -> {
            update(c, "INSERT INTO project VALUES('P','fixture'),('Q','other')");
            update(c, "INSERT INTO material_import_task VALUES('cancel','P','ref',?,'a.md',?,?,'QUEUED','IMPORT_CANCEL_REQUESTED')",
                    rev, bytes.length, ImportFiles.sha(bytes));
            update(c, "INSERT INTO material_import_task VALUES('other','Q','other',?,'b.md',?,?,'QUEUED',NULL)",
                    untouched, bytes.length, ImportFiles.sha(bytes));
            return null;
        });
        try (var materials = new WorkspaceMaterials(db, root, "local", token)) {
            assertFalse(Files.exists(workerDir));
            assertTrue(Files.exists(other));
            assertEquals("FAILED",materials.fileDetail("P",rev).state());
            assertEquals("IMPORT_CANCELLED",materials.fileDetail("P",rev).reason());
            assertArrayEquals(bytes,files.readManaged(rev,bytes.length,ImportFiles.sha(bytes)));
            assertEquals(200,materials.cancelImport("P",rev).status());
            assertThrows(Rejected.class, () -> materials.cancelImport("Q",rev));
            for (int i=0; i<50 && materials.fileDetail("Q",untouched).state().equals("QUEUED"); i++) Thread.sleep(100);
            assertEquals("SUCCEEDED",materials.fileDetail("Q",untouched).state());
            assertEquals(200,materials.cancelImport("Q",untouched).status());
            assertEquals("SUCCEEDED",materials.fileDetail("Q",untouched).state());
        }
    }
}
