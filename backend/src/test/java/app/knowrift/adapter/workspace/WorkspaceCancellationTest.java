package app.knowrift.adapter.workspace;

import static org.junit.jupiter.api.Assertions.*;
import app.knowrift.materials.api.Materials.Scope;
import app.knowrift.session.api.Checks;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/** Observes that closing or discarding a draft cancels the in-flight evaluation and releases its state. */
@Timeout(30)
class WorkspaceCancellationTest {
    interface Clock extends com.sun.jna.win32.StdCallLibrary { long GetTickCount64(); }

    private record Fixture(Path root, WorkspaceDatabase db, WorkspaceChecks checks, String sid, String did,
                           String qid, Checks.Identity identity, String segment, String answer) {}

    private static Fixture startFixture(Path root) throws Exception {
        root = root.toRealPath();
        Files.createDirectories(root);
        var db = WorkspaceDatabase.open(root.resolve("cancel.sqlite3"));
        var mapper = new JsonMapper();
        var token = "ab".repeat(32);
        var files = new ImportFiles(root, "local", token, mapper);
        var revision = UUID.randomUUID().toString();
        var bytes = "# 知隙检验夹具\n\n进程拥有独立的地址空间。\n\n同一进程的线程共享地址空间。".getBytes(StandardCharsets.UTF_8);
        files.persist(revision, bytes);
        var checks = new WorkspaceChecks(db, files, root, true);
        try (var c = db.connect(); var sql = c.createStatement()) {
            sql.execute("INSERT INTO project VALUES('P','fixture')");
            var insert = c.prepareStatement("INSERT INTO material_import_task VALUES('t','P','ref',?,'a.md',?,?,'QUEUED',NULL)");
            insert.setString(1, revision);
            insert.setInt(2, bytes.length);
            insert.setString(3, ImportFiles.sha(bytes));
            insert.executeUpdate();
        }
        try (var materials = new WorkspaceMaterials(db, root, "local", token)) {
            var scope = materials.readScope("P", null);
            for (int i = 0; i < 100 && !scope.pending().isEmpty(); i++) {
                Thread.sleep(100);
                scope = materials.readScope("P", null);
            }
            var saved = (Scope) materials.selectScope("P", "choose", scope.scopeVersion(), List.of(revision)).data();
            checks.start("P", saved.scopeRef(), "start");
        }
        String sid, did, qid, segment;
        try (var c = db.connect(); var sql = c.createStatement()) {
            sid = WorkspaceMaterials.first(c, "SELECT sid FROM session");
            did = WorkspaceMaterials.first(c, "SELECT did FROM draft");
            var position = mapper.readTree(WorkspaceMaterials.first(c, "SELECT position_json FROM draft WHERE did='" + did + "'"));
            qid = position.path("questionId").asString();
            segment = position.at("/input/segmentId").asString();
            var identity = new Checks.Identity("P", sid, did, 0,
                    position.at("/presentation/presentationId").asString(), qid);
            checks.present(identity, "show", 10);
            checks.edit(identity, "edit", segment, 0, "共享地址空间。");
            return new Fixture(root, db, checks, sid, did, qid, identity, segment, "共享地址空间。");
        }
    }

    @Test void saveCancelsRunningEvaluationAndLatePublishLeavesNoRows(@TempDir Path temp) throws Exception {
        var f = startFixture(temp);
        var pause = f.root().resolve("evaluation-publication-pause");
        Files.writeString(pause, "paused");
        submit(f);
        waitRunning(f);
        assertTrue(evaluationWorkerPresent(), "fixture evaluation worker must be paused in the background");
        long cv = Long.parseLong(first(f.db(), "SELECT cv FROM draft WHERE sid='" + f.sid() + "' AND did='" + f.did() + "'"));
        var closed = f.checks().close("P", f.sid(), f.did(), cv, null, "SAVE", "save", 0);
        assertEquals(200, closed.status());
        assertEquals("SAVED", first(f.db(), "SELECT state FROM draft WHERE did='" + f.did() + "'"));
        assertEquals("1", first(f.db(), "SELECT count(*) FROM savepoint_record WHERE finished=0"));
        assertEquals("1", first(f.db(), "SELECT count(*) FROM outbox WHERE kind='EVALUATE' AND state='CANCELLED'"));
        assertEquals("0", first(f.db(), "SELECT count(*) FROM outbox WHERE kind='EVALUATE' AND state IN ('PENDING','CLAIMED','RUNNING')"));
        assertEquals("CANCELLED", first(f.db(), "SELECT state FROM attempt"));
        assertEquals("SAVE_CANCELLED", first(f.db(), "SELECT reason FROM attempt"));
        assertEquals("1", first(f.db(), "SELECT retryable FROM attempt"));
        assertEquals(0L, count(f.db(), "SELECT count(*) FROM evaluation WHERE sid='" + f.sid() + "'"));
        assertEquals(0L, count(f.db(), "SELECT count(*) FROM adoption WHERE sid='" + f.sid() + "'"));
        assertEquals(0L, count(f.db(), "SELECT count(*) FROM progress WHERE sid='" + f.sid() + "'"));
        assertEquals(0L, count(f.db(), "SELECT count(*) FROM advancement WHERE sid='" + f.sid() + "'"));
        String closedPosition = first(f.db(), "SELECT position_json FROM draft WHERE did='" + f.did() + "'");
        String closedCp = first(f.db(), "SELECT cp FROM draft WHERE did='" + f.did() + "'");

        Files.deleteIfExists(pause);
        waitUntil(() -> Files.exists(f.root().resolve("evaluation-publication-attempted")));
        waitUntil(() -> !evaluationWorkerPresent());
        waitNoActiveOutbox(f.db(), "kind='EVALUATE'");
        assertEquals(closedPosition, first(f.db(), "SELECT position_json FROM draft WHERE did='" + f.did() + "'"));
        assertEquals(closedCp, first(f.db(), "SELECT cp FROM draft WHERE did='" + f.did() + "'"));
        assertEquals(0L, count(f.db(), "SELECT count(*) FROM evaluation WHERE sid='" + f.sid() + "'"));
        assertEquals(0L, count(f.db(), "SELECT count(*) FROM adoption WHERE sid='" + f.sid() + "'"));
        assertEquals("CANCELLED", first(f.db(), "SELECT state FROM attempt"));
        assertEquals("1", first(f.db(), "SELECT count(*) FROM answer WHERE sid='" + f.sid() + "'"));
        waitNoActiveOutbox(f.db(), "1=1");
        assertEquals(0L, count(f.db(), "SELECT count(*) FROM outbox WHERE state IN ('PENDING','CLAIMED','RUNNING')"));
        assertEquals("ok", first(f.db(), "PRAGMA integrity_check"));
        assertEquals(0L, count(f.db(), "SELECT count(*) FROM pragma_foreign_key_check"));
    }

    @Test void discardCancelsRunningEvaluationDeletesDraftRowsAndStaysDiscarded(@TempDir Path temp) throws Exception {
        var f = startFixture(temp);
        var pause = f.root().resolve("evaluation-publication-pause");
        Files.writeString(pause, "paused");
        submit(f);
        waitRunning(f);
        assertTrue(evaluationWorkerPresent());
        long cv = Long.parseLong(first(f.db(), "SELECT cv FROM draft WHERE sid='" + f.sid() + "' AND did='" + f.did() + "'"));
        var discarded = f.checks().close("P", f.sid(), f.did(), cv, null, "DISCARD", "discard", 0);
        assertEquals(200, discarded.status());
        assertEquals("DISCARDED", first(f.db(), "SELECT state FROM draft WHERE did='" + f.did() + "'"));
        assertNull(first(f.db(), "SELECT head_save_id FROM session WHERE sid='" + f.sid() + "'"));
        assertEquals(0L, count(f.db(), "SELECT count(*) FROM savepoint_record WHERE sid='" + f.sid() + "'"));
        assertEquals(0L, count(f.db(), "SELECT count(*) FROM outbox WHERE state IN ('PENDING','CLAIMED','RUNNING')"));
        assertEquals("CANCELLED", first(f.db(), "SELECT state FROM outbox"));
        assertEquals(0L, count(f.db(), "SELECT count(*) FROM attempt WHERE sid='" + f.sid() + "'"));
        assertEquals(0L, count(f.db(), "SELECT count(*) FROM evaluation WHERE sid='" + f.sid() + "'"));
        assertEquals(0L, count(f.db(), "SELECT count(*) FROM answer WHERE sid='" + f.sid() + "'"));
        assertEquals(0L, count(f.db(), "SELECT count(*) FROM question WHERE sid='" + f.sid() + "'"));
        assertEquals(0L, count(f.db(), "SELECT count(*) FROM check_item WHERE sid='" + f.sid() + "'"));
        assertEquals(0L, count(f.db(), "SELECT count(*) FROM interaction WHERE sid='" + f.sid() + "'"));
        assertEquals(0L, count(f.db(), "SELECT count(*) FROM answer_receipt WHERE sid='" + f.sid() + "' AND aid IS NOT NULL"));
        assertEquals(1L, count(f.db(), "SELECT count(*) FROM answer_receipt WHERE sid='" + f.sid() + "'"));

        Files.deleteIfExists(pause);
        waitUntil(() -> Files.exists(f.root().resolve("evaluation-publication-attempted")));
        waitUntil(() -> !evaluationWorkerPresent());
        waitNoActiveOutbox(f.db(), "kind='EVALUATE'");
        assertEquals("DISCARDED", first(f.db(), "SELECT state FROM draft WHERE did='" + f.did() + "'"));
        assertEquals(0L, count(f.db(), "SELECT count(*) FROM attempt WHERE sid='" + f.sid() + "'"));
        assertEquals(0L, count(f.db(), "SELECT count(*) FROM answer WHERE sid='" + f.sid() + "'"));
        assertEquals(0L, count(f.db(), "SELECT count(*) FROM evaluation WHERE sid='" + f.sid() + "'"));
        assertEquals(0L, count(f.db(), "SELECT count(*) FROM progress WHERE sid='" + f.sid() + "'"));
        assertEquals(0L, count(f.db(), "SELECT count(*) FROM advancement WHERE sid='" + f.sid() + "'"));
        assertEquals("ok", first(f.db(), "PRAGMA integrity_check"));
        assertEquals(0L, count(f.db(), "SELECT count(*) FROM pragma_foreign_key_check"));
    }

    private static void submit(Fixture f) {
        long tick = com.sun.jna.Native.load("kernel32", Clock.class).GetTickCount64();
        var result = f.checks().submit("submit", new Checks.Answer(f.identity(), 1, f.segment(), 1, f.answer(), 900, tick, tick + 60_000));
        assertEquals(201, result.status(), String.valueOf(result.data()));
    }

    private static boolean evaluationWorkerPresent() {
        return Thread.getAllStackTraces().entrySet().stream()
                .filter(entry -> !entry.getKey().equals(Thread.currentThread()))
                .anyMatch(entry -> Arrays.stream(entry.getValue()).anyMatch(frame ->
                        frame.getClassName().equals(WorkspaceChecks.class.getName())
                                && ("evaluate".equals(frame.getMethodName()) || "publish".equals(frame.getMethodName())
                                || "assess".equals(frame.getMethodName()))));
    }

    private static void waitRunning(Fixture f) throws Exception {
        long deadline = System.nanoTime() + 8_000_000_000L;
        while (count(f.db(), "SELECT count(*) FROM outbox WHERE state='RUNNING'") != 1
                || count(f.db(), "SELECT count(*) FROM attempt WHERE state='RUNNING'") != 1) {
            if (System.nanoTime() >= deadline) fail("evaluation worker did not reach the pause point");
            Thread.sleep(25);
        }
    }

    private static void waitNoActiveOutbox(WorkspaceDatabase db, String filter) throws Exception {
        long deadline = System.nanoTime() + 8_000_000_000L;
        while (count(db, "SELECT count(*) FROM outbox WHERE " + filter + " AND state IN ('PENDING','CLAIMED','RUNNING')") != 0) {
            if (System.nanoTime() >= deadline) fail("outbox entries did not drain or cancel");
            Thread.sleep(25);
        }
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + 8_000_000_000L;
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadline) fail("timed out waiting for observable state");
            Thread.sleep(25);
        }
    }

    private static long count(WorkspaceDatabase db, String sql) throws Exception {
        return Long.parseLong(first(db, sql));
    }

    private static String first(WorkspaceDatabase db, String sql) throws Exception {
        try (var c = db.connect(); var stmt = c.createStatement(); var rows = stmt.executeQuery(sql)) {
            assertTrue(rows.next(), sql);
            return rows.getString(1);
        }
    }
}
