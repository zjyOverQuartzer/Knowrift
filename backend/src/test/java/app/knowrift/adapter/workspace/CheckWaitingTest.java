package app.knowrift.adapter.workspace;

import static org.junit.jupiter.api.Assertions.*;
import app.knowrift.materials.api.Materials.Scope;
import app.knowrift.session.api.Checks;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Observes per-question waiting: no stem and no clock until material is ready, then automatic presentation. */
@Timeout(30)
class CheckWaitingTest {
    interface Clock extends com.sun.jna.win32.StdCallLibrary { long GetTickCount64(); }

    private static final String SOURCE = "# 知隙检验夹具\n\n进程拥有独立的地址空间。\n\n同一进程的线程共享地址空间。";

    @Test void startAndNextQuestionWaitWithoutStemThenPresentAutomatically(@TempDir Path temp) throws Exception {
        Path root = temp.toRealPath();
        var db = WorkspaceDatabase.open(root.resolve("waiting.sqlite3"));
        var mapper = new JsonMapper();
        var token = "ab".repeat(32);
        var files = new ImportFiles(root, "local", token, mapper);
        var revision = UUID.randomUUID().toString();
        var bytes = SOURCE.getBytes(StandardCharsets.UTF_8);
        files.persist(revision, bytes);
        try (var c = db.connect(); var sql = c.createStatement()) {
            sql.execute("INSERT INTO project VALUES('P','fixture')");
        }
        try (var c = db.connect(); var insert = c.prepareStatement(
                "INSERT INTO material_import_task VALUES('t','P','ref',?,'a.md',?,?,'QUEUED',NULL)")) {
            insert.setString(1, revision);
            insert.setInt(2, bytes.length);
            insert.setString(3, ImportFiles.sha(bytes));
            insert.executeUpdate();
        }
        var checks = new WorkspaceChecks(db, files, root, true);
        String scopeRef;
        try (var materials = new WorkspaceMaterials(db, root, "local", token)) {
            var scope = materials.readScope("P", null);
            for (int i = 0; i < 100 && !scope.pending().isEmpty(); i++) {
                Thread.sleep(100);
                scope = materials.readScope("P", null);
            }
            scopeRef = ((Scope) materials.selectScope("P", "choose", scope.scopeVersion(), List.of(revision)).data()).scopeRef();
        }

        // Materials not ready: the check starts in WAITING with no question rows and zero elapsed time.
        Files.writeString(root.resolve("check-wait-material"), "wait");
        var started = checks.start("P", scopeRef, "start");
        assertEquals(201, started.status());
        var waitingSnap = json(started.data());
        assertEquals("WAITING", waitingSnap.at("/presentation/phase").asString());
        assertEquals(0, waitingSnap.at("/presentation/elapsedMs").asInt());
        assertEquals("", waitingSnap.path("questionId").asString());
        String sid = waitingSnap.path("sessionId").asString(), did = waitingSnap.path("draftId").asString();
        assertEquals(0L, count(db, "SELECT count(*) FROM question WHERE sid='" + sid + "'"));
        assertEquals(0L, count(db, "SELECT count(*) FROM check_item WHERE sid='" + sid + "'"));
        assertEquals(0L, count(db, "SELECT count(*) FROM presentation_receipt WHERE sid='" + sid + "'"));
        var position = mapper.readTree(first(db, "SELECT position_json FROM draft WHERE did='" + did + "'"));
        String waitingPresentation = position.at("/presentation/presentationId").asString();

        // Waiting refuses display and clock and carries no stem, input or visible question.
        var visibleWaiting = json(checks.visible("P", sid, did, waitingPresentation, 0, 0));
        assertEquals("WAITING", visibleWaiting.path("phase").asString());
        assertEquals(List.of("EXIT"), mapper.convertValue(visibleWaiting.path("allowedActions"), List.class));
        assertFalse(visibleWaiting.has("questionText"));
        assertFalse(visibleWaiting.has("visibleQuestionId"));
        assertFalse(visibleWaiting.has("input"));
        assertFalse(visibleWaiting.has("questionId"));
        var waitingIdentity = new Checks.Identity("P", sid, did, 0, waitingPresentation, "");
        var refusedPresent = assertThrows(Checks.Rejected.class, () -> checks.present(waitingIdentity, "show", 10));
        assertEquals("STALE_VERSION", refusedPresent.code());
        var refusedClock = assertThrows(Checks.Rejected.class, () -> checks.clock(waitingIdentity, "", 500));
        assertEquals("STALE_VERSION", refusedClock.code());
        Thread.sleep(300);
        var stillWaiting = json(checks.read("P", sid));
        assertEquals("WAITING", stillWaiting.at("/presentation/phase").asString());
        assertEquals(0, stillWaiting.at("/presentation/elapsedMs").asInt());
        assertEquals(0L, count(db, "SELECT elapsed_ms FROM draft WHERE did='" + did + "'"));
        assertEquals(0L, count(db, "SELECT count(*) FROM presentation_receipt WHERE sid='" + sid + "'"));

        // Removing the readiness gate promotes on the next read without a new user action.
        Files.delete(root.resolve("check-wait-material"));
        var promoted = json(checks.read("P", sid));
        assertEquals("PRESENTING", promoted.at("/presentation/phase").asString());
        assertNotEquals("", promoted.path("questionId").asString());
        assertEquals(2L, count(db, "SELECT count(*) FROM question WHERE sid='" + sid + "'"));
        assertEquals(2L, count(db, "SELECT count(*) FROM check_item WHERE sid='" + sid + "'"));
        assertEquals(2L, count(db, "SELECT count(*) FROM rubric WHERE sid='" + sid + "'"));
        assertEquals(2L, count(db, "SELECT count(*) FROM question_source WHERE sid='" + sid + "'"));
        long cv = promoted.path("contentVersion").asLong();
        long cp = promoted.path("checkpointVersion").asLong();
        assertTrue(cp >= 1, "promotion must checkpoint the waiting draft");
        String shownId = promoted.at("/presentation/presentationId").asString();
        String qid = promoted.path("questionId").asString();
        var visibleReady = json(checks.visible("P", sid, did, shownId, cv, cp));
        assertEquals("PRESENTING", visibleReady.path("phase").asString());
        assertEquals(qid, visibleReady.path("visibleQuestionId").asString());
        assertTrue(visibleReady.path("questionText").asString().contains("不同进程如何隔离各自的地址空间"));
        assertTrue(visibleReady.path("allowedActions").toString().contains("DISPLAY"));
        assertEquals("TEXT", visibleReady.at("/input/kind").asString());
        // A second read stays stable and does not rebuild questions.
        var repeated = json(checks.read("P", sid));
        assertEquals(cp, repeated.path("checkpointVersion").asLong());
        assertEquals(2L, count(db, "SELECT count(*) FROM question WHERE sid='" + sid + "'"));

        // Presenting and answering resume the normal clock from zero.
        var identity = new Checks.Identity("P", sid, did, cv, shownId, qid);
        assertEquals(201, checks.present(identity, "show", 10).status());
        String segment = visibleReady.at("/input/segmentId").asString();
        assertEquals(800L, checks.clock(identity, segment, 800));
        assertEquals(800L, count(db, "SELECT elapsed_ms FROM draft WHERE did='" + did + "'"));
        var afterClock = json(checks.read("P", sid));
        assertEquals(800, afterClock.at("/presentation/elapsedMs").asInt());
        assertEquals("ANSWERING", afterClock.at("/presentation/phase").asString());
        String answer = "进程各有独立的地址空间。";
        assertEquals(201, checks.edit(identity, "edit", segment, 0, answer).status());
        long tick = com.sun.jna.Native.load("kernel32", Clock.class).GetTickCount64();
        assertEquals(201, checks.submit("submit", new Checks.Answer(identity, 1, segment, 1, answer, 900, tick, tick + 60_000)).status());
        long deadline = System.nanoTime() + 8_000_000_000L;
        while (count(db, "SELECT count(*) FROM adoption WHERE sid='" + sid + "'") == 0) {
            if (System.nanoTime() >= deadline) fail("evaluation did not adopt");
            Thread.sleep(25);
        }
        String aid = first(db, "SELECT aid FROM answer WHERE sid='" + sid + "'");

        // The next question can wait for its own material without exposing its stem or starting its clock.
        Files.writeString(root.resolve("check-wait-material"), "wait");
        long cvBeforeProgress = count(db, "SELECT cv FROM draft WHERE did='" + did + "'");
        var progressed = checks.progress("P", sid, did, cvBeforeProgress, qid, aid, "next");
        assertEquals(201, progressed.status());
        var waitingNext = json(checks.read("P", sid));
        assertEquals("WAITING", waitingNext.at("/presentation/phase").asString());
        String nextQid = waitingNext.path("questionId").asString();
        assertNotEquals(qid, nextQid);
        assertEquals(0, waitingNext.at("/presentation/elapsedMs").asInt());
        assertEquals(2L, count(db, "SELECT count(*) FROM question WHERE sid='" + sid + "'"));
        var nextPosition = mapper.readTree(first(db, "SELECT position_json FROM draft WHERE did='" + did + "'"));
        String nextShown = nextPosition.at("/presentation/presentationId").asString();
        long nextCv = count(db, "SELECT cv FROM draft WHERE did='" + did + "'");
        long nextCp = count(db, "SELECT cp FROM draft WHERE did='" + did + "'");
        var nextWaitingView = json(checks.visible("P", sid, did, nextShown, nextCv, nextCp));
        assertEquals("WAITING", nextWaitingView.path("phase").asString());
        assertFalse(nextWaitingView.has("questionText"));
        long receiptsBefore = count(db, "SELECT count(*) FROM presentation_receipt WHERE sid='" + sid + "'");
        assertThrows(Checks.Rejected.class, () -> checks.present(new Checks.Identity("P", sid, did, nextCv, nextShown, nextQid), "show-next", 20));
        Thread.sleep(250);
        assertEquals(0L, count(db, "SELECT json_extract(position_json,'$.presentation.elapsedMs') FROM draft WHERE did='" + did + "'"));
        assertEquals(receiptsBefore, count(db, "SELECT count(*) FROM presentation_receipt WHERE sid='" + sid + "'"));

        Files.delete(root.resolve("check-wait-material"));
        var nextReady = json(checks.read("P", sid));
        assertEquals("PRESENTING", nextReady.at("/presentation/phase").asString());
        assertEquals(nextQid, nextReady.path("questionId").asString());
        assertEquals(2L, count(db, "SELECT count(*) FROM question WHERE sid='" + sid + "'"));
        assertEquals(2L, count(db, "SELECT count(*) FROM check_item WHERE sid='" + sid + "'"));
        String nextShownReady = nextReady.at("/presentation/presentationId").asString();
        long readyCp = nextReady.path("checkpointVersion").asLong();
        var nextView = json(checks.visible("P", sid, did, nextShownReady, nextCv, readyCp));
        assertEquals("PRESENTING", nextView.path("phase").asString());
        assertEquals(nextQid, nextView.path("visibleQuestionId").asString());
        assertTrue(nextView.path("questionText").asString().contains("线程"));
        var nextIdentity = new Checks.Identity("P", sid, did, nextCv, nextShownReady, nextQid);
        assertEquals(201, checks.present(nextIdentity, "show-next-ready", 20).status());
        String nextSegment = nextView.at("/input/segmentId").asString();
        assertEquals(600L, checks.clock(nextIdentity, nextSegment, 600));
        assertEquals(600L, count(db, "SELECT json_extract(position_json,'$.presentation.elapsedMs') FROM draft WHERE did='" + did + "'"));
        assertEquals("ok", first(db, "PRAGMA integrity_check"));
        assertEquals(0L, count(db, "SELECT count(*) FROM pragma_foreign_key_check"));
    }

    private static JsonNode json(Object value) {
        return new JsonMapper().valueToTree(value);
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
