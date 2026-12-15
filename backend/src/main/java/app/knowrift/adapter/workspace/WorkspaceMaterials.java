package app.knowrift.adapter.workspace;

import app.knowrift.materials.api.Materials;
import app.knowrift.materials.api.Projects;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.json.JsonMapper;

final class WorkspaceMaterials implements Materials {
    private static final JsonMapper JSON = new JsonMapper();
    private final WorkspaceDatabase db;
    private final ImportFiles files;
    private final ScheduledExecutorService worker;
    private final Map<String, Integer> retryCounts = new LinkedHashMap<>();
    private long lastQueueRow;

    WorkspaceMaterials(WorkspaceDatabase db, Path path, String instance, String token) {
        this.db = db;
        this.files = new ImportFiles(path, instance, token, JSON);
        try {
            files.recover(new java.util.HashSet<>(read(c -> list(c, "SELECT revision_id FROM material_import_task"))));
        } catch (IOException | Rejected unavailable) {
            System.err.println("KNOWRIFT_MATERIAL_INVENTORY_UNAVAILABLE");
        }
        worker = Executors.newSingleThreadScheduledExecutor();
        worker.scheduleWithFixedDelay(this::processQueued, 0, 250, TimeUnit.MILLISECONDS);
    }

    @Override
    public Result createProject(String key, String name) {
        return write((c, now) -> once(c, "createProject", "", key, name, 201, 200, () -> {
            var id = id();
            update(c, "INSERT INTO project VALUES (?,?)", id, name);
            return new Projects.Project(id, name);
        }));
    }

    @Override
    public Result importSources(String key, ImportRequest request) {
        var written = new ArrayList<String>();
        var registered = new ArrayList<String>();
        try {
            var result = write((c, now) -> once(c, "importSources", request.projectId(), key, request, 202, 202, () -> {
                requireProject(c, request.projectId());
                var items = new ArrayList<Map<String, Object>>();
                for (var choice : request.files()) {
                    var item = new LinkedHashMap<String, Object>();
                    item.put("fileRef", choice.fileRef());
                    items.add(item);
                    if (!"WHOLE_DOCUMENT".equals(choice.scope()) || !"LOCAL_MARKDOWN".equals(request.preference())) {
                        item.put("reason", "UNSUPPORTED_IMPORT_OPTION");
                        continue;
                    }
                    if (first(c, "SELECT task_id FROM material_import_task WHERE file_ref=?", choice.fileRef()) != null) {
                        item.put("reason", "FILE_REF_CONSUMED");
                        continue;
                    }
                    ImportFiles.Manifest manifest;
                    try {
                        manifest = files.authorize(request.projectId(), choice.fileRef());
                    } catch (IOException | tools.jackson.core.JacksonException invalid) {
                        item.put("reason", "FILE_NOT_AUTHORIZED");
                        continue;
                    }
                    var revision = id();
                    byte[] bytes;
                    try {
                        bytes = files.verifyStaged(choice.fileRef(), manifest);
                    } catch (IOException changed) {
                        item.put("reason", "SOURCE_COPY_MISMATCH");
                        continue;
                    }
                    try {
                        files.persist(revision, bytes);
                    } catch (IOException failed) {
                        item.put("reason", "MANAGED_COPY_UNAVAILABLE");
                        continue;
                    }
                    written.add(revision);
                    var task = id();
                    update(c, "INSERT INTO material_import_task VALUES (?,?,?,?,?,?,?,'QUEUED',NULL)",
                            task, request.projectId(), choice.fileRef(), revision, manifest.displayName(),
                            manifest.byteCount(), manifest.sha256());
                    registered.add(choice.fileRef());
                    item.put("taskId", task);
                    item.put("revisionId", revision);
                }
                return Map.of("items", items);
            }));
            registered.forEach(files::discardStaged);
            return result;
        } catch (RuntimeException error) {
            written.forEach(files::discardManaged);
            throw error;
        }
    }

    private void processQueued() {
        Job activeJob = null;
        try {
            activeJob = read(c -> {
                try (var q = query(c, """
                        SELECT task_id,project_id,revision_id,byte_count,source_hash,rowid FROM material_import_task
                        WHERE state='QUEUED' AND rowid>? ORDER BY rowid LIMIT 1
                        """, lastQueueRow); var row = q.executeQuery()) {
                    return row.next() ? new Job(row.getString(1), row.getString(2), row.getString(3),
                            row.getInt(4), row.getString(5), row.getLong(6)) : null;
                }
            });
            if (activeJob == null) {
                lastQueueRow = 0;
                return;
            }
            var current = activeJob;
            lastQueueRow = current.row;
            if (retryCounts.getOrDefault(current.task, 0) >= 3) {
                failJob(current);
                retryCounts.remove(current.task);
                return;
            }
            ImportFiles.Parsed parsed;
            try {
                parsed = ImportFiles.parse(files.readManaged(current.revision, current.size, current.hash));
            } catch (java.nio.charset.CharacterCodingException invalidEncoding) {
                parsed = new ImportFiles.Parsed("", List.of(), "INVALID_UTF8_MARKDOWN");
            } catch (IOException invalidCopy) {
                parsed = new ImportFiles.Parsed("", List.of(), "MANAGED_COPY_MISMATCH");
            }
            var published = parsed;
            write((c, now) -> {
                var job = current;
                if (!"QUEUED".equals(first(c, "SELECT state FROM material_import_task WHERE task_id=?", job.task))) {
                    return null;
                }
                var state = "FAILED";
                if (!published.fragments().isEmpty()) {
                    var version = "markdown-v1";
                    update(c, """
                            INSERT INTO material_revision(project_id,revision_id,document_id,source_version,
                                parse_version,chunk_version,scope_hash,fragment_count) VALUES (?,?,?,?,?,?,?,?)
                            """, job.project, job.revision, job.revision, job.hash, version, version,
                            ImportFiles.sha(("WHOLE_DOCUMENT:" + job.hash).getBytes(StandardCharsets.UTF_8)),
                            published.fragments().size());
                    int ordinal = 0;
                    for (var fragment : published.fragments()) {
                        var fragmentId = "f" + (ordinal + 1);
                        var headings = java.util.Arrays.stream(fragment.headings()).filter(java.util.Objects::nonNull).toList();
                        var locator = JSON.writeValueAsString(Map.of("start", fragment.start(), "end", fragment.end(),
                                "lineStart", fragment.lineStart(), "lineEnd", fragment.lineEnd(), "titles", headings));
                        var body = published.text().substring(fragment.start(), fragment.end());
                        update(c, "INSERT INTO material_fragment VALUES (?,?,?,?,?,?)", job.project, job.revision,
                                fragmentId, locator, ImportFiles.sha(body.getBytes(StandardCharsets.UTF_8)), fragmentId);
                        update(c, "INSERT INTO material_fragment_text VALUES (?,?,?,?,?,?,?,?)", job.project,
                                job.revision, fragmentId, ordinal++, "[]",
                                fragment.lineStart(), fragment.lineEnd(), "");
                    }
                    update(c, "UPDATE material_revision SET state='READY' WHERE project_id=? AND revision_id=?",
                            job.project, job.revision);
                    state = published.reason() == null ? "SUCCEEDED" : "PARTIAL";
                }
                update(c, "UPDATE material_import_task SET state=?,reason=? WHERE task_id=?",
                        state, published.reason(), job.task);
                return null;
            });
            retryCounts.remove(current.task);
        } catch (RuntimeException unavailable) {
            if (activeJob != null) retryCounts.compute(activeJob.task, (key, retries) -> retries == null ? 1 : Math.min(retries + 1, 3));
        }
    }

    private void failJob(Job job) {
        write((c, now) -> update(c, """
                UPDATE material_import_task SET state='FAILED',reason='PROCESSING_UNAVAILABLE'
                WHERE task_id=? AND state='QUEUED'
                """, job.task));
    }

    @Override
    public Object readTask(String project, String task) {
        if (project == null) throw missing();
        return read(c -> {
            try (var q = query(c, "SELECT state,reason,revision_id FROM material_import_task WHERE task_id=? AND project_id=?",
                    task, project); var row = q.executeQuery()) {
                if (!row.next()) throw missing();
                var state = row.getString(1);
                var result = new LinkedHashMap<String, Object>();
                result.put("taskId", task);
                result.put("state", state);
                result.put("revision", state.equals("QUEUED") ? 0 : 1);
                var reason = row.getString(2);
                if (reason != null) result.put("reason", reason);
                if (state.equals("SUCCEEDED") || state.equals("PARTIAL")) result.put("resultRef", row.getString(3));
                return result;
            }
        });
    }

    @Override
    public Scope readScope(String project, Long requested) {
        return read(c -> scope(c, project, requested == null ? version(c, project) : requested));
    }

    @Override
    public List<Summary> listMaterials(String project) {
        return read(c -> {
            requireProject(c, project);
            var items = new ArrayList<Summary>();
            try (var q = query(c, """
                    SELECT revision_id,display_name,state,reason FROM material_import_task
                    WHERE project_id=? ORDER BY rowid
                    """, project); var rows = q.executeQuery()) {
                while (rows.next()) {
                    items.add(new Summary(rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4)));
                }
            }
            return items;
        });
    }

    @Override
    public Result selectScope(String project, String key, long expected, List<String> revisions) {
        return write((c, now) -> once(c, "selectScope", project, key, List.of(expected, revisions), 201, 200, () -> {
            if (version(c, project) != expected) throw stale();
            for (var revision : revisions) {
                var state = first(c, """
                        SELECT state FROM material_revision WHERE project_id=? AND revision_id=?
                        """, project, revision);
                if (!"READY".equals(state)) {
                    if (state != null || first(c, """
                            SELECT task_id FROM material_import_task WHERE project_id=? AND revision_id=?
                            """, project, revision) != null) throw new Rejected(409, "TASK_STALE", "REFRESH_STATE");
                    throw missing();
                }
            }
            var next = Math.addExact(expected, 1);
            update(c, "INSERT INTO material_project_scope VALUES (?,?,?)", project, next, id());
            for (int i = 0; i < revisions.size(); i++) {
                update(c, "INSERT INTO material_project_scope_member VALUES (?,?,?,?)", project, next, revisions.get(i), i);
            }
            if (update(c, "UPDATE material_project_scope_current SET scope_version=? WHERE project_id=? AND scope_version=?",
                    next, project, expected) != 1) throw stale();
            return scope(c, project, next);
        }));
    }

    private static Scope scope(Connection c, String project, long version) throws SQLException {
        var reference = first(c, "SELECT scope_ref FROM material_project_scope WHERE project_id=? AND scope_version=?",
                project, version);
        if (reference == null) throw missing();
        var ready = list(c, """
                SELECT revision_id FROM material_project_scope_member
                WHERE project_id=? AND scope_version=? ORDER BY ordinal
                """, project, version);
        var pending = list(c, """
                SELECT revision_id FROM material_import_task WHERE project_id=? AND state='QUEUED' ORDER BY rowid
                """, project);
        var excluded = list(c, """
                SELECT t.revision_id FROM material_import_task t
                WHERE t.project_id=? AND t.state<>'QUEUED' AND NOT EXISTS (
                    SELECT 1 FROM material_project_scope_member m
                    WHERE m.project_id=t.project_id AND m.revision_id=t.revision_id AND m.scope_version=?
                ) ORDER BY t.rowid
                """, project, version);
        // Mastery belongs to the later assessment workflow.
        return new Scope(version, ready, pending, excluded, 0, ready.size(), reference);
    }

    @Override
    public Original readOriginal(String project, String revision, long scopeVersion, String fragment, String page) {
        var position = page == null ? new int[]{0, 0} : java.util.Arrays.stream(page.split("-", -1))
                .mapToInt(Integer::parseInt).toArray();
        return read(c -> {
            if (version(c, project) != scopeVersion) throw stale();
            String displayName;
            String source;
            String reason;
            try (var q = query(c, """
                    SELECT t.display_name,t.byte_count,t.source_hash,t.reason FROM material_import_task t
                    JOIN material_project_scope_member m USING(project_id,revision_id)
                    JOIN material_revision r USING(project_id,revision_id)
                    WHERE t.project_id=? AND t.revision_id=? AND m.scope_version=? AND r.state='READY'
                    """, project, revision, scopeVersion); var row = q.executeQuery()) {
                if (!row.next()) throw missing();
                displayName = row.getString(1);
                reason = row.getString(4);
                try {
                    source = ImportFiles.decode(files.readManaged(revision, row.getInt(2), row.getString(3)));
                } catch (IOException invalidCopy) {
                    throw unavailable();
                }
            }
            var fragments = new ArrayList<Fragment>();
            String next = null;
            int budget = 24_000;
            try (var q = query(c, """
                    SELECT t.fragment_id,t.heading_path,t.line_start,t.line_end,t.ordinal,f.locator,f.content_hash
                    FROM material_fragment_text t JOIN material_fragment f USING(project_id,revision_id,fragment_id)
                    WHERE project_id=? AND revision_id=? AND
                      ((? IS NULL AND ordinal>=?) OR fragment_id=?) ORDER BY ordinal LIMIT 9
                    """, project, revision, fragment, position[0], fragment); var rows = q.executeQuery()) {
                while (rows.next()) {
                    int ordinal = rows.getInt(5);
                    int offset = fragments.isEmpty() ? position[1] : 0;
                    if (fragments.size() == 8 || budget == 0) {
                        next = ordinal + "-0";
                        break;
                    }
                    int lineStart = rows.getInt(3);
                    int lineEnd = rows.getInt(4);
                    var locator = JSON.readTree(rows.getString(6));
                    int[] range;
                    try {
                        range = locator.has("start") ? new int[]{locator.path("start").asInt(-1), locator.path("end").asInt(-1)}
                                : ImportFiles.lineOffsets(source, lineStart, lineEnd);
                    } catch (IOException invalid) {
                        throw unavailable();
                    }
                    if (locator.path("lineStart").asInt(-1) != lineStart || locator.path("lineEnd").asInt(-1) != lineEnd
                            || range[0] < 0 || range[1] <= range[0] || range[1] > source.length()) throw unavailable();
                    var original = source.substring(range[0], range[1]);
                    if (!ImportFiles.sha(original.getBytes(StandardCharsets.UTF_8)).equals(rows.getString(7))) throw unavailable();
                    if (offset < 0 || offset >= original.length() || Character.isLowSurrogate(original.charAt(offset))) throw missing();
                    var shownHeadings = previewHeadings(source, locator.path("titles"), rows.getString(2));
                    int end = offset + prefixLength(original, offset, budget);
                    fragments.add(new Fragment(rows.getString(1), shownHeadings, lineStart, lineEnd,
                            original.substring(offset, end)));
                    budget -= end - offset;
                    if (end < original.length()) {
                        next = ordinal + "-" + end;
                        break;
                    }
                }
            }
            if (fragments.isEmpty()) throw missing();
            return new Original(revision, displayName, fragments, reason, next);
        });
    }

    private static int prefixLength(String text, int start, int limit) {
        int end = Math.min(text.length(), start + limit);
        if (end < text.length() && Character.isLowSurrogate(text.charAt(end))) end--;
        return end - start;
    }

    private static List<String> previewHeadings(String source, tools.jackson.databind.JsonNode titles,
                                                String legacyHeadings) {
        final int titleLimit = 160;
        if (titles.isMissingNode()) {
            return java.util.Arrays.stream(JSON.readValue(legacyHeadings, String[].class))
                    .map(title -> shownTitle(title, 0, title.length(), titleLimit)).toList();
        }
        if (!titles.isArray() || titles.size() > 6) throw unavailable();
        var headings = new ArrayList<String>();
        for (var title : titles) {
            int start = title.path("start").asInt(-1);
            int end = title.path("end").asInt(-1);
            if (start < 0 || end <= start || end > source.length()) throw unavailable();
            headings.add(shownTitle(source, start, end, titleLimit));
        }
        return headings;
    }

    private static String shownTitle(String source, int start, int end, int limit) {
        if (end - start <= limit) return source.substring(start, end);
        return source.substring(start, start + prefixLength(source, start, limit - 1)) + "…";
    }

    private static Rejected unavailable() { return new Rejected(503, "CORE_NOT_READY", "WAIT"); }
    private static void requireProject(Connection c, String project) throws SQLException {
        if (first(c, "SELECT project_id FROM project WHERE project_id=?", project) == null) throw missing();
    }

    private static long version(Connection c, String project) throws SQLException {
        try (var q = query(c, "SELECT scope_version FROM material_project_scope_current WHERE project_id=?",
                project); var row = q.executeQuery()) {
            if (!row.next()) throw missing();
            return row.getLong(1);
        }
    }

    private static String id() { return UUID.randomUUID().toString(); }
    private static Rejected missing() { return new Rejected(404, "RESOURCE_NOT_FOUND", "STOP"); }
    private static Rejected stale() { return new Rejected(409, "STALE_VERSION", "REFRESH_STATE"); }

    private static PreparedStatement query(Connection c, String sql, Object... values) throws SQLException {
        var statement = c.prepareStatement(sql);
        try {
            for (int i = 0; i < values.length; i++) statement.setObject(i + 1, values[i]);
            return statement;
        } catch (SQLException error) {
            statement.close();
            throw error;
        }
    }

    private static int update(Connection c, String sql, Object... values) throws SQLException {
        try (var statement = query(c, sql, values)) { return statement.executeUpdate(); }
    }

    private static String first(Connection c, String sql, Object... values) throws SQLException {
        try (var statement = query(c, sql, values); var rows = statement.executeQuery()) {
            return rows.next() ? rows.getString(1) : null;
        }
    }

    private static List<String> list(Connection c, String sql, Object... values) throws SQLException {
        var list = new ArrayList<String>();
        try (var statement = query(c, sql, values); var rows = statement.executeQuery()) {
            while (rows.next()) list.add(rows.getString(1));
        }
        return list;
    }

    @FunctionalInterface
    private interface Read<T> { T run(Connection connection) throws SQLException; }
    @FunctionalInterface
    private interface Command { Object run() throws SQLException; }

    private static Result once(Connection c, String operation, String project, String key, Object content,
                               int created, int replayed, Command command) throws SQLException {
        var hash = ImportFiles.sha(JSON.writeValueAsBytes(content));
        try (var q = query(c, """
                SELECT request_hash,response_json FROM material_command_receipt
                WHERE operation=? AND project_key=? AND operation_key=?
                """, operation, project, key); var rows = q.executeQuery()) {
            if (rows.next()) {
                if (!hash.equals(rows.getString(1))) throw new Rejected(409, "CONTENT_CONFLICT", "EDIT");
                return new Result(replayed, JSON.readTree(rows.getString(2)));
            }
        }
        var data = command.run();
        update(c, "INSERT INTO material_command_receipt VALUES (?,?,?,?,?)", operation, project, key, hash,
                JSON.writeValueAsString(data));
        return new Result(created, data);
    }

    private <T> T read(Read<T> read) {
        try (var connection = db.connect()) {
            connection.setAutoCommit(false);
            try {
                return read.run(connection);
            } finally {
                connection.rollback();
            }
        } catch (SQLException error) {
            throw new Rejected(503, "CORE_NOT_READY", "WAIT");
        }
    }

    private <T> T write(WorkspaceDatabase.Work<T> write) {
        try {
            return db.write(write);
        } catch (SQLException error) {
            throw new Rejected(503, "CORE_NOT_READY", "WAIT");
        }
    }

    @Override
    public void close() {
        worker.shutdown();
        try {
            if (!worker.awaitTermination(3, TimeUnit.SECONDS)) worker.shutdownNow();
        } catch (InterruptedException interrupted) {
            worker.shutdownNow();
            Thread.currentThread().interrupt();
        }
        files.clearKey();
    }

    private record Job(String task, String project, String revision, int size, String hash, long row) {}
}
