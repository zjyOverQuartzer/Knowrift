package app.knowrift.adapter.workspace;

import static org.junit.jupiter.api.Assertions.*;

import app.knowrift.session.api.Checks;
import java.nio.file.Path;
import java.time.Clock;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AnswerReplayTest {
    @Test
    void uniqueConflictRollsBackBeforeLookingUpTheCommittedReceipt(@TempDir Path root) throws Exception {
        var conflict = new AtomicBoolean();
        var file = root.resolve("knowrift.sqlite3");
        var db = new WorkspaceDatabase(file, Clock.systemUTC(), () -> {
            if (conflict.getAndSet(false)) {
                throw new org.sqlite.SQLiteException("injected S22-02", org.sqlite.SQLiteErrorCode.SQLITE_CONSTRAINT_UNIQUE);
            }
        });
        try (var connection = db.connect(); var sql = connection.createStatement()) {
            sql.execute("INSERT INTO project VALUES('P','test')");
            sql.execute("INSERT INTO session VALUES('S','P','DAILY','test',NULL)");
            sql.execute("""
                    INSERT INTO draft VALUES('S','D',NULL,'ACTIVE',7,12,7900,
                    '{"questionId":"Q","presentation":{"phase":"ANSWERING","channel":"TEXT","presentationId":"V",
                    "visibleQuestionId":"Q","elapsedMs":7900,"canContinue":false},
                    "input":{"kind":"TEXT","inputVersion":5,"segmentId":"G","text":"answer"}}')
                    """);
            sql.execute("INSERT INTO check_item VALUES('S','I','D','C',NULL)");
            sql.execute("INSERT INTO question VALUES('S','Q','I','D',0,3,'test','LOCAL','VERIFIED')");
            sql.execute("INSERT INTO presentation_receipt VALUES('S','D','press','h','V','Q','TEXT_VISIBLE',12)");
        }
        var checks = db.checks("0".repeat(32), "1".repeat(64));
        var command = new Checks.Answer(new Checks.Identity("P","S","D",7,"V","Q"), 3, "G",5,"answer",7900,8000,8001);
        var accepted = checks.submit("same", command);
        assertEquals(201, accepted.status());
        conflict.set(true);
        var replay = checks.submit("same", command);
        assertFalse(conflict.get());
        assertEquals(200, replay.status());
        assertEquals(accepted.data(), replay.data());
        try (var connection = db.connect()) {
            assertEquals(1, WorkspaceDatabase.integer(connection, "SELECT count(*) FROM answer_receipt"));
            assertEquals(1, WorkspaceDatabase.integer(connection, "SELECT count(*) FROM attempt WHERE state='TIMED_OUT'"));
            assertEquals(0, WorkspaceDatabase.integer(connection, "SELECT count(*) FROM outbox"));
            assertEquals(1, WorkspaceDatabase.integer(connection, "SELECT count(*) FROM draft WHERE cv=8 AND cp=13"));
        }
    }
}
