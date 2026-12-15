package app.knowrift.adapter.workspace;

import static app.knowrift.adapter.workspace.WorkspaceDatabase.integer;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkspaceDatabaseTest {
    @TempDir Path temp;

    @Test
    void initializesFrozenObjectsAndRejectsUnknownVersionOrSchema() throws Exception {
        var file = temp.resolve("测试 # 1").resolve("knowrift.sqlite3");
        var db = WorkspaceDatabase.open(file);
        try (var first = db.connect(); var second = db.connect()) {
            for (var connection : new java.sql.Connection[]{first, second}) {
                assertEquals(1, integer(connection, "PRAGMA foreign_keys"));
                assertEquals(1, integer(connection, "PRAGMA recursive_triggers"));
                assertEquals(2, integer(connection, "PRAGMA user_version"));
                assertEquals(57, integer(connection, "SELECT count(*) FROM sqlite_schema WHERE type='table'"));
                assertEquals(27, integer(connection, "SELECT count(*) FROM sqlite_schema WHERE type='index' AND sql IS NOT NULL"));
                assertEquals(155, integer(connection, "SELECT count(*) FROM sqlite_schema WHERE type='trigger'"));
            }
        }
        assertTrue(Files.isRegularFile(file));
        assertTrue(WorkspaceDatabase.open(file).projects().read(null).items().isEmpty());
        try (var connection = db.connect(); var statement = connection.createStatement()) {
            statement.execute("PRAGMA user_version=99");
        }
        assertThrows(SQLException.class, () -> WorkspaceDatabase.open(file));
        try (var connection = db.connect(); var statement = connection.createStatement()) {
            assertEquals(99, integer(connection, "PRAGMA user_version"));
            statement.execute("PRAGMA user_version=2");
            statement.execute("DROP INDEX ix_session_project");
        }
        assertThrows(SQLException.class, () -> WorkspaceDatabase.open(file));
    }

    @Test
    void upgradesOnlyTheV1CopyAndRollsBackFailedMigration() throws Exception {
        var prior = temp.resolve("frozen-v1.sqlite3");
        try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + prior);
             var sql = connection.createStatement();
             var resource = WorkspaceDatabase.class.getResourceAsStream("/db/V1__workspace.sql")) {
            var ddl = new String(resource.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            for (var statement : ddl.split("\n-- knowrift:statement\n")) {
                sql.execute(statement);
            }
            sql.execute("PRAGMA application_id=0x4b4e5246");
            sql.execute("PRAGMA user_version=1");
            sql.execute("INSERT INTO project VALUES('legacy','旧项目')");
            sql.execute("INSERT INTO session(sid,project_id,mode,topic) VALUES('legacy-session','legacy','DAILY','旧主题')");
        }
        var digest = ImportFiles.sha(Files.readAllBytes(prior));
        var target = Files.copy(prior, temp.resolve("knowrift.sqlite3"));
        var injected = assertThrows(SQLException.class, () -> new WorkspaceDatabase(
                target, Clock.systemUTC(), () -> {}, () -> { throw new SQLException("migration checkpoint"); }));
        assertEquals("migration checkpoint", injected.getMessage());
        try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + target)) {
            assertEquals(1, integer(connection, "PRAGMA user_version"));
            assertEquals(0, integer(connection, "SELECT count(*) FROM sqlite_schema WHERE name LIKE 'material_project_scope%'"));
            assertEquals(1, integer(connection, "SELECT count(*) FROM session WHERE sid='legacy-session' AND topic='旧主题'"));
        }
        var database = WorkspaceDatabase.open(target);
        try (var connection = database.connect()) {
            assertEquals(2, integer(connection, "PRAGMA user_version"));
            assertEquals(1, integer(connection, "SELECT count(*) FROM session WHERE sid='legacy-session' AND topic='旧主题'"));
            assertEquals(1, integer(connection, "SELECT count(*) FROM material_project_scope_current WHERE project_id='legacy' AND scope_version=0"));
        }
        assertEquals("旧项目", database.projects().read(null).items().get(0).name());
        assertEquals(digest, ImportFiles.sha(Files.readAllBytes(prior)));
    }

    @Test
    void usesOneConnectionAndIndependentReaderSeesOnlyCommittedRows() throws Exception {
        var pause = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var clock = Clock.fixed(Instant.ofEpochMilli(42), ZoneOffset.UTC);
        var db = new WorkspaceDatabase(temp.resolve("knowrift.sqlite3"), clock, () -> {
            pause.countDown();
            try {
                if (!resume.await(5, TimeUnit.SECONDS)) throw new SQLException("Checkpoint deadline");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new SQLException("Checkpoint interrupted", interrupted);
            }
        });
        var executor = Executors.newSingleThreadExecutor();
        try {
            var write = executor.submit(() -> db.write((outer, time) -> db.write((inner, nestedTime) -> {
                assertSame(outer, inner);
                assertEquals(42, time);
                assertEquals(time, nestedTime);
                try (var sql = inner.createStatement()) {
                    sql.executeUpdate("INSERT INTO project VALUES('p','本地项目')");
                    return integer(inner, "SELECT changes()");
                }
            })));
            assertTrue(pause.await(5, TimeUnit.SECONDS));
            assertTrue(db.projects().read(null).items().isEmpty());
            resume.countDown();
            assertEquals(1, write.get(5, TimeUnit.SECONDS));
            assertEquals("本地项目", db.projects().read(null).items().get(0).name());
        } finally {
            resume.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void rollsBackInvalidWritesAndDeferredCommitFailure() throws Exception {
        var db = WorkspaceDatabase.open(temp.resolve("knowrift.sqlite3"));
        for (String bad : new String[]{
                "INSERT INTO project VALUES('p','duplicate')",
                "INSERT INTO session(sid,project_id,mode,topic) VALUES('s','missing','DAILY','x')"
        }) {
            assertThrows(SQLException.class, () -> db.write((connection, time) -> {
                try (var sql = connection.createStatement()) {
                    sql.execute("INSERT INTO project VALUES('p','new')");
                    return sql.executeUpdate(bad);
                }
            }));
            assertTrue(db.projects().read(null).items().isEmpty());
        }
        assertThrows(SQLException.class, () -> db.write((connection, time) -> {
            try (var sql = connection.createStatement()) {
                sql.execute("INSERT INTO project VALUES('p','new')");
                sql.execute("PRAGMA defer_foreign_keys=ON");
                assertEquals(1, sql.executeUpdate("INSERT INTO session(sid,project_id,mode,topic) VALUES('s','missing','DAILY','x')"));
                assertEquals(1, integer(connection, "SELECT count(*) FROM session"));
            }
            return null;
        }));
        try (var reader = db.connect()) {
            assertEquals(0, integer(reader, "SELECT count(*) FROM project"));
            assertEquals(0, integer(reader, "SELECT count(*) FROM session"));
        }
    }
}
