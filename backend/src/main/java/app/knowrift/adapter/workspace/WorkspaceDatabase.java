package app.knowrift.adapter.workspace;

import app.knowrift.materials.api.Materials;
import app.knowrift.materials.api.Projects;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;

public final class WorkspaceDatabase {
    private static final int APPLICATION_ID = 0x4b4e5246;
    private static final int VERSION = 3;
    private final Path directory;
    private static final int PAGE_SIZE = 100;
    private final String jdbcUrl;
    private final Clock clock;
    private final CommitCheckpoint checkpoint;
    private final ThreadLocal<Transaction> current = new ThreadLocal<>();

    @FunctionalInterface
    interface Work<T> {
        T run(Connection connection, long startedAtMs) throws SQLException;
    }

    @FunctionalInterface
    interface CommitCheckpoint {
        void beforeCommit() throws SQLException;
    }

    private static final class Transaction {
        final Connection connection;
        final long startedAtMs;
        boolean rollbackOnly;

        Transaction(Connection connection, long startedAtMs) {
            this.connection = connection;
            this.startedAtMs = startedAtMs;
        }
    }

    public static WorkspaceDatabase open(Path file) throws SQLException, IOException {
        return new WorkspaceDatabase(file, Clock.systemUTC(), () -> {});
    }

    WorkspaceDatabase(Path file, Clock clock, CommitCheckpoint checkpoint) throws SQLException, IOException {
        this(file, clock, checkpoint, () -> {});
    }

    WorkspaceDatabase(Path file, Clock clock, CommitCheckpoint checkpoint, CommitCheckpoint migrationCheckpoint)
            throws SQLException, IOException {
        var absolute = file.toAbsolutePath().normalize();
        directory = absolute.getParent();
        Files.createDirectories(directory);
        jdbcUrl = "jdbc:sqlite:" + absolute.toUri().toASCIIString();
        this.clock = clock;
        this.checkpoint = checkpoint;
        initialize(migrationCheckpoint);
    }

    private static Connection connect(String url) throws SQLException {
        var connection = DriverManager.getConnection(url);
        try (var sql = connection.createStatement()) {
            sql.execute("PRAGMA busy_timeout = 2000");
            sql.execute("PRAGMA foreign_keys = ON");
            sql.execute("PRAGMA recursive_triggers = ON");
            if (integer(connection, "PRAGMA foreign_keys") != 1
                    || integer(connection, "PRAGMA recursive_triggers") != 1) {
                throw new SQLException("SQLite connection constraints unavailable");
            }
            return connection;
        } catch (SQLException | RuntimeException error) {
            try {
                connection.close();
            } catch (SQLException close) {
                error.addSuppressed(close);
            }
            throw error;
        }
    }

    long now() { return clock.millis(); }

    Path workspaceDirectory() { return directory; }

    Connection connect() throws SQLException {
        return connect(jdbcUrl);
    }

    private static String[] ddl(String resource) throws IOException {
        try (var stream = WorkspaceDatabase.class.getResourceAsStream(resource)) {
            if (stream == null) throw new IOException("Workspace initialization resource absent");
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8).split("\n-- knowrift:statement\n");
        }
    }

    private synchronized void initialize(CommitCheckpoint migrationCheckpoint) throws SQLException, IOException {
        var v1 = ddl("/db/V1__workspace.sql");
        var v2 = ddl("/db/V2__workspace_materials.sql");
        var v3 = ddl("/db/V3__model_profiles.sql");
        List<SchemaObject> baseline;
        List<SchemaObject> versionTwo;
        List<SchemaObject> expected;
        try (var reference = connect("jdbc:sqlite::memory:")) {
            apply(reference, v1);
            baseline = schema(reference);
            apply(reference, v2);
            versionTwo = schema(reference);
            apply(reference, v3);
            expected = schema(reference);
        }
        try (var connection = connect()) {
            connection.setAutoCommit(false);
            try {
                int id = integer(connection, "PRAGMA application_id");
                int version = integer(connection, "PRAGMA user_version");
                if (id == APPLICATION_ID && version == VERSION) {
                    verify(connection, expected);
                } else {
                    if (id == 0 && version == 0 && schema(connection).isEmpty()) {
                        apply(connection, v1);
                        try (var sql = connection.createStatement()) {
                            sql.execute("PRAGMA application_id = " + APPLICATION_ID);
                        }
                    } else if (id == APPLICATION_ID && version == 1) {
                        verify(connection, baseline);
                    } else if (id == APPLICATION_ID && version == 2) {
                        verify(connection, versionTwo);
                    } else {
                        throw new SQLException("Unsupported workspace database version");
                    }
                    if (version < 2) apply(connection, v2);
                    apply(connection, v3);
                    try (var sql = connection.createStatement()) {
                        sql.execute("PRAGMA user_version = " + VERSION);
                    }
                    verify(connection, expected);
                    if (integer(connection, "PRAGMA user_version") != VERSION
                            || integer(connection, "PRAGMA application_id") != APPLICATION_ID) {
                        throw new SQLException("Workspace migration version mismatch");
                    }
                    migrationCheckpoint.beforeCommit();
                }
                connection.commit();
            } catch (SQLException | RuntimeException | Error error) {
                rollback(connection, error);
                throw error;
            }
        }
    }

    public app.knowrift.session.api.Checks checks(String instance, String token) {
        var json = new tools.jackson.databind.json.JsonMapper();
        boolean fixture = "1".equals(System.getenv("KNOWRIFT_DEV_CHECK_FIXTURE"))
                && directory.toString().equals(System.getenv("KNOWRIFT_DEV_WORKSPACE"));
        return new WorkspaceChecks(this, new ImportFiles(directory, instance, token, json), directory, fixture);
    }

    public Materials materials(String instance, String token) {
        return new WorkspaceMaterials(this, directory, instance, token);
    }

    private static void verify(Connection connection, List<SchemaObject> expected) throws SQLException {
        if (!expected.equals(schema(connection))) throw new SQLException("Workspace schema differs");
        try (var sql = connection.createStatement()) {
            try (var rows = sql.executeQuery("PRAGMA quick_check")) {
                if (!rows.next() || !"ok".equals(rows.getString(1)) || rows.next()) {
                    throw new SQLException("Workspace integrity check failed");
                }
            }
            try (var rows = sql.executeQuery("PRAGMA foreign_key_check")) {
                if (rows.next()) throw new SQLException("Workspace foreign key check failed");
            }
        }
    }

    private static void apply(Connection connection, String[] statements) throws SQLException {
        try (var sql = connection.createStatement()) {
            for (var statement : statements) sql.execute(statement);
        }
    }

    private record SchemaObject(String type, String name, String table, String sql) {}

    private static List<SchemaObject> schema(Connection connection) throws SQLException {
        try (var sql = connection.createStatement();
             var rows = sql.executeQuery("SELECT type,name,tbl_name,sql FROM sqlite_schema ORDER BY type,name")) {
            var result = new ArrayList<SchemaObject>();
            while (rows.next()) {
                result.add(new SchemaObject(rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4)));
            }
            return result;
        }
    }

    static int integer(Connection connection, String query) throws SQLException {
        try (var sql = connection.createStatement(); var rows = sql.executeQuery(query)) {
            if (!rows.next()) throw new SQLException("Expected a SQLite scalar value");
            return rows.getInt(1);
        }
    }

    synchronized <T> T write(Work<T> action) throws SQLException {
        var nested = current.get();
        if (nested != null) return participate(nested, action);
        try (var connection = connect()) {
            connection.setAutoCommit(false);
            var transaction = new Transaction(connection, clock.millis());
            current.set(transaction);
            try {
                var result = participate(transaction, action);
                if (transaction.rollbackOnly) throw new SQLException("Workspace transaction marked for rollback");
                checkpoint.beforeCommit();
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException | Error error) {
                rollback(connection, error);
                throw error;
            } finally {
                current.remove();
            }
        }
    }

    private static <T> T participate(Transaction transaction, Work<T> action) throws SQLException {
        try {
            return action.run(transaction.connection, transaction.startedAtMs);
        } catch (SQLException | RuntimeException | Error error) {
            transaction.rollbackOnly = true;
            throw error;
        }
    }

    private static void rollback(Connection connection, Throwable original) {
        try {
            connection.rollback();
        } catch (SQLException error) {
            original.addSuppressed(error);
        }
    }

    public Projects projects() {
        return after -> {
            var query = after == null
                    ? "SELECT project_id,name FROM project ORDER BY project_id LIMIT ?"
                    : "SELECT project_id,name FROM project WHERE project_id > ? ORDER BY project_id LIMIT ?";
            try (var connection = connect(); var sql = connection.prepareStatement(query)) {
                if (after != null) sql.setString(1, after);
                sql.setInt(after == null ? 1 : 2, PAGE_SIZE + 1);
                var items = new ArrayList<Projects.Project>();
                try (var rows = sql.executeQuery()) {
                    while (rows.next()) items.add(new Projects.Project(rows.getString(1), rows.getString(2)));
                }
                var more = items.size() > PAGE_SIZE;
                if (more) items.remove(PAGE_SIZE);
                return new Projects.Page(List.copyOf(items), more ? items.get(items.size() - 1).projectId() : null);
            } catch (SQLException error) {
                throw new Projects.Unavailable();
            }
        };
    }
}
