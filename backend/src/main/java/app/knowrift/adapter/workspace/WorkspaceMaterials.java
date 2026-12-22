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
    private final LocalIndex index;
    private final ScheduledExecutorService worker;
    private final Map<String, Integer> retryCounts = new LinkedHashMap<>();
    private long lastQueueRow;
    private volatile Job runningJob;
    private final Object workerState = new Object();
    private Thread runningThread;
    private boolean cancelSignalled;
    private static final String CANCEL_REQUESTED = "IMPORT_CANCEL_REQUESTED";
    private static final String CANCELLED = "IMPORT_CANCELLED";

    WorkspaceMaterials(WorkspaceDatabase db, Path path, String instance, String token) {
        this.db = db;
        this.index=new LocalIndex(db,path);
        this.files = new ImportFiles(path, instance, token, JSON);
        try {
            LocalModels.recover(path);
            files.recover(new java.util.HashSet<>(read(c -> list(c, "SELECT revision_id FROM material_import_task"))));
        } catch (IOException | Rejected unavailable) {
            System.err.println("KNOWRIFT_MATERIAL_INVENTORY_UNAVAILABLE");
        }
        write((c, now) -> update(c, "UPDATE material_import_task SET state='FAILED',reason=? WHERE state='QUEUED' AND reason=?", CANCELLED, CANCEL_REQUESTED));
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
                        files.persistImages(revision,choice.fileRef(),manifest);
                    } catch (IOException failed) {
                        files.discardManaged(revision);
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
                        SELECT task_id,project_id,revision_id,byte_count,source_hash,rowid,display_name FROM material_import_task
                        WHERE state='QUEUED' AND reason IS NULL AND rowid>? ORDER BY rowid LIMIT 1
                        """, lastQueueRow); var row = q.executeQuery()) {
                    return row.next() ? new Job(row.getString(1), row.getString(2), row.getString(3),
                            row.getInt(4), row.getString(5), row.getLong(6), row.getString(7)) : null;
                }
            });
            if (activeJob == null) {
                lastQueueRow = 0;
                return;
            }
            var current = activeJob;
            synchronized (workerState) {
                runningJob = current;
                runningThread = Thread.currentThread();
            }
            if (read(c -> first(c, "SELECT task_id FROM material_import_task WHERE task_id=? AND state='QUEUED' AND reason IS NULL", current.task)) == null) return;
            lastQueueRow = current.row;
            if (retryCounts.getOrDefault(current.task, 0) >= 3) {
                failJob(current);
                retryCounts.remove(current.task);
                return;
            }
            ImportFiles.Parsed parsed;
            int originalLength = Integer.MAX_VALUE;
            try {
                var bytes = files.readManaged(current.revision, current.size, current.hash);
                try {
                    parsed = LocalModels.parse(db.workspaceDirectory(), current.name, bytes);
                    if (!LocalModels.document(current.name) && parsed.reason()!=null) {
                        var original=parsed;
                        parsed=MarkdownImages.recognize(db.workspaceDirectory(),original,files.readImages(current.revision));
                        if (!original.text().equals(parsed.text())) originalLength=original.text().length();
                    }
                } catch (IOException model) {
                    if (!LocalModels.document(current.name)) throw model;
                    parsed = new ImportFiles.Parsed("",List.of(),"MINERU_UNAVAILABLE");
                }
            } catch (java.nio.charset.CharacterCodingException invalidEncoding) {
                parsed = new ImportFiles.Parsed("", List.of(), "INVALID_UTF8_MARKDOWN");
            } catch (IOException invalidCopy) {
                parsed = new ImportFiles.Parsed("", List.of(), "MANAGED_COPY_MISMATCH");
            }
            var published = parsed;
            var originalEnd = originalLength;
            var hasOcr = originalEnd != Integer.MAX_VALUE;
            write((c, now) -> {
                var job = current;
                if (first(c, "SELECT task_id FROM material_import_task WHERE task_id=? AND state='QUEUED' AND reason IS NULL", job.task) == null) {
                    return null;
                }
                var state = "FAILED";
                if (!published.fragments().isEmpty()) {
                    var version = LocalModels.document(job.name) ? "mineru-4.3" : hasOcr ? MarkdownImages.VERSION : "markdown-v1";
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
                        var location = new LinkedHashMap<String,Object>(Map.of("start", fragment.start(), "end", fragment.end(),
                                "lineStart", fragment.lineStart(), "lineEnd", fragment.lineEnd(), "titles", headings));
                        if (fragment.start() >= originalEnd && !headings.isEmpty()) {
                            var heading = headings.get(0);
                            var image = MarkdownImages.origin(published.text().substring(heading.start(), heading.end()));
                            if (image != null) location.put("imageOrigin",image);
                        }
                        var locator = JSON.writeValueAsString(location);
                        var body = published.text().substring(fragment.start(), fragment.end());
                        update(c, "INSERT INTO material_fragment VALUES (?,?,?,?,?,?)", job.project, job.revision,
                                fragmentId, locator, ImportFiles.sha(body.getBytes(StandardCharsets.UTF_8)), fragmentId);
                        update(c, "INSERT INTO material_fragment_text VALUES (?,?,?,?,?,?,?,?)", job.project,
                                job.revision, fragmentId, ordinal++, "[]",
                                fragment.lineStart(), fragment.lineEnd(), ordinal==1 && (hasOcr || LocalModels.document(job.name)) ? published.text() : "");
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
        } finally {
            synchronized (workerState) {
                cancelSignalled = false;
                runningThread = null;
                runningJob = null;
                Thread.interrupted();
            }
            if (activeJob != null) {
                try { finishCancellation(activeJob.task); }
                catch (RuntimeException unavailable) {
                    System.err.println("KNOWRIFT_IMPORT_CANCEL_FINALIZE_FAILED");
                }
            }
        }
    }

    @Override
    public Result cancelImport(String project, String revision) {
        var task = write((c, now) -> {
            var id = first(c, "SELECT task_id FROM material_import_task WHERE project_id=? AND revision_id=?", project, revision);
            if (id == null) throw missing();
            update(c, "UPDATE material_import_task SET reason=? WHERE task_id=? AND state='QUEUED' AND reason IS NULL", CANCEL_REQUESTED, id);
            return id;
        });
        synchronized (workerState) {
            if (runningJob != null && task.equals(runningJob.task)) {
                if (!cancelSignalled && CANCEL_REQUESTED.equals(read(c -> first(c, "SELECT reason FROM material_import_task WHERE task_id=?", task)))) {
                    cancelSignalled = true;
                    runningThread.interrupt();
                }
            } else {
                finishCancellation(task);
            }
        }
        return new Result(200, fileDetail(project, revision));
    }

    private void finishCancellation(String task) {
        write((c, now) -> update(c, "UPDATE material_import_task SET state='FAILED',reason=? WHERE task_id=? AND state='QUEUED' AND reason=?", CANCELLED, task, CANCEL_REQUESTED));
    }

    private void failJob(Job job) {
        write((c, now) -> update(c, """
                UPDATE material_import_task SET state='FAILED',reason='PROCESSING_UNAVAILABLE'
                WHERE task_id=? AND state='QUEUED' AND reason IS NULL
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
    public Object search(String project, long scopeVersion, String text, int limit, SearchMode mode) {
        if (text == null || text.isBlank() || text.length() > 500 || limit < 1 || limit > 20)
            throw new Rejected(400, "INVALID_REQUEST", "EDIT");
        var terms = new java.util.LinkedHashSet<>(tokens(text));
        if (terms.isEmpty()) throw new Rejected(400, "INVALID_REQUEST", "EDIT");
        var snapshot = read(c -> {
            if (version(c,project)!=scopeVersion)
                throw stale();
            var docs = new ArrayList<SearchDoc>();
            var sourceCache = new java.util.HashMap<String,String>();
            try (var q = query(c, """
                    SELECT t.revision_id,t.byte_count,t.source_hash,t.display_name,f.fragment_id,f.locator,
                           f.content_hash,b.line_start,b.line_end
                    FROM material_project_scope_member m
                    JOIN material_revision r USING(project_id,revision_id)
                    JOIN material_import_task t USING(project_id,revision_id)
                    JOIN material_fragment f USING(project_id,revision_id)
                    JOIN material_fragment_text b USING(project_id,revision_id,fragment_id)
                    WHERE m.project_id=? AND m.scope_version=? AND r.state='READY' AND t.state IN ('SUCCEEDED','PARTIAL')
                    ORDER BY m.ordinal,b.ordinal
                    """, project, scopeVersion); var rows = q.executeQuery()) {
                while (rows.next()) {
                    var original = sourceCache.get(rows.getString(1));
                    if (original == null) {
                        original = content(c,files,project,rows.getString(1),rows.getInt(2),rows.getString(3));
                        sourceCache.put(rows.getString(1), original);
                    }
                    var locator = JSON.readTree(rows.getString(6));
                    int start = locator.path("start").asInt(-1), end = locator.path("end").asInt(-1);
                    if (start < 0 || end <= start || end > original.length()) throw unavailable();
                    var body = original.substring(start, end);
                    if (!ImportFiles.sha(body.getBytes(StandardCharsets.UTF_8)).equals(rows.getString(7))) throw unavailable();
                    docs.add(new SearchDoc(rows.getString(1), rows.getString(4), rows.getString(5),
                            rows.getInt(8), rows.getInt(9), body, Map.of(),0, imageOrigin(locator)));
                }
            } catch (IOException | tools.jackson.core.JacksonException damaged) {
                throw unavailable();
            }
            return docs;
        });
        var documents = new LinkedHashMap<String,List<String>>();
        for (var doc:snapshot) documents.computeIfAbsent(doc.revision,k->new ArrayList<>()).add(doc.body);
        List<SearchDoc> docs = snapshot;
        if (mode != SearchMode.SEMANTIC_ONLY) {
            var indexed = new ArrayList<SearchDoc>();
            for (var group:documents.entrySet()) {
                for(var data:index.keywords(project,group.getKey(),group.getValue())) {
                    var doc=snapshot.get(indexed.size());
                    indexed.add(new SearchDoc(doc.revision,doc.name,doc.fragment,doc.lineStart,doc.lineEnd,doc.body,data.tf(),data.length(),doc.imageOrigin));
                }
            }
            docs = indexed;
        }
        var result = rank(project,documents,docs,text,terms,scopeVersion,limit,mode);
        if (read(c -> version(c,project)) != scopeVersion) throw stale();
        return result;
    }

    static Map<SearchDoc,Double> bm25(List<SearchDoc> docs,java.util.Set<String> terms) {
            var df = new java.util.HashMap<String,Integer>();
            for (var term : terms) for (var doc : docs) if (doc.tf.containsKey(term)) df.merge(term, 1, Integer::sum);
            double average = docs.stream().mapToInt(d -> d.length).average().orElse(1.0);
            var keywords = new java.util.LinkedHashMap<SearchDoc,Double>();
            for (var doc : docs) {
                double score = 0;
                for (var term : terms) {
                    int tf = doc.tf.getOrDefault(term, 0), n = df.getOrDefault(term, 0);
                    if (tf == 0) continue;
                    double idf = Math.log(1.0 + (docs.size() - n + 0.5) / (n + 0.5));
                    score += idf * (tf * 2.2) / (tf + 1.2 * (0.25 + 0.75 * doc.length / average));
                }
                if (score > 0) keywords.put(doc,score);
            }
            return keywords;
    }

    static Map<SearchDoc,Double> cosine(List<SearchDoc> docs,double[][] vectors) {
                var semantic = new java.util.LinkedHashMap<SearchDoc,Double>();
                for (int i=0;i<docs.size();i++) {
                    double sim=0;
                    for (int j=0;j<1024;j++) sim+=vectors[0][j]*vectors[i+1][j];
                    semantic.put(docs.get(i),sim);
                }
                return semantic;
    }

    static void fuse(Map<SearchDoc,Double> scores, Map<SearchDoc,Double> combined) {
        var top = scores.entrySet().stream().sorted(Map.Entry.<SearchDoc,Double>comparingByValue().reversed())
                .limit(10).toList();
        for (int i=0;i<top.size();i++) combined.merge(top.get(i).getKey(),1.0/(61+i),Double::sum);
    }

    private Object rank(String project,Map<String,List<String>> documents,List<SearchDoc> docs,String text,java.util.Set<String> terms,long scopeVersion,int limit,SearchMode mode) {
            Map<SearchDoc,Double> keywords = mode == SearchMode.SEMANTIC_ONLY ? Map.of() : bm25(docs,terms);
            var scores = new java.util.LinkedHashMap<SearchDoc,Double>();
            var gaps = new ArrayList<String>();
            var effective = mode;
            if (mode == SearchMode.KEYWORD_ONLY) scores.putAll(keywords);
            else if (!docs.isEmpty()) try {
                var vectors = index.vectors(project,text,documents);
                var semantic = cosine(docs,vectors);
                if (mode == SearchMode.SEMANTIC_ONLY) scores.putAll(semantic);
                else {
                    fuse(keywords,scores);
                    fuse(semantic,scores);
                }
            } catch (IOException failure) {
                if (mode == SearchMode.HYBRID) {
                    gaps.add("本地向量模型不可用，已切换为关键词检索。");
                    scores.putAll(keywords);
                    effective = SearchMode.KEYWORD_ONLY;
                } else gaps.add("本地向量模型不可用。可切换到关键词检索。");
            }
            if (effective == SearchMode.KEYWORD_ONLY && keywords.isEmpty()) gaps.add("没有关键词命中，请核对原文");
            String engine = switch (effective) {
                case KEYWORD_ONLY -> "BM25";
                case HYBRID -> "BM25 + BGE-M3";
                case SEMANTIC_ONLY -> "BGE-M3";
            };
            var results = scores.entrySet().stream().sorted(Map.Entry.<SearchDoc,Double>comparingByValue().reversed())
                    .limit(Math.min(limit,5)).map(entry -> {
                        var doc=entry.getKey();
                        String snippet=doc.body.length()<=500?doc.body:doc.body.substring(0,prefixLength(doc.body,0,500));
                        var result = new LinkedHashMap<String,Object>(Map.of("revisionId",doc.revision,"displayName",doc.name,"fragmentId",doc.fragment,
                                "lineStart",doc.lineStart,"lineEnd",doc.lineEnd,"snippet",snippet,"score",entry.getValue(),"engine",engine));
                        if (doc.imageOrigin != null) result.put("imageOrigin",doc.imageOrigin);
                        return result;
                    }).toList();
            return Map.of("scopeVersion",scopeVersion,"mode",effective.name(),"engine",engine,
                    "results",results,"gaps",gaps);
    }

    static List<String> tokens(String text) {
        var result = new ArrayList<String>();
        var matcher = java.util.regex.Pattern.compile("[\\p{IsHan}]+|[\\p{L}\\p{N}_]+", java.util.regex.Pattern.UNICODE_CHARACTER_CLASS).matcher(text.toLowerCase(java.util.Locale.ROOT));
        while (matcher.find()) {
            String run = matcher.group();
            int[] points = run.codePoints().toArray();
            if (run.codePoints().allMatch(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN)) {
                for (int i=0;i<points.length;i++) {
                    result.add(new String(points,i,1));
                    if (i+1<points.length) result.add(new String(points,i,2));
                }
            } else result.add(run);
        }
        return result;
    }

    static Map<String,Integer> frequencies(List<String> tokens) {
        var values = new java.util.HashMap<String,Integer>();
        for (var token : tokens) values.merge(token,1,Integer::sum);
        return values;
    }

    @Override
    public Result selectScope(String project, String key, long expected, List<String> revisions) {
        return reviseGraph(project,key,expected,revisions,null);
    }

    @Override
    public Result reviseGraph(String project,String key,long expected,List<String> revisions,GraphEdit change) {
        return write((c, now) -> once(c, "selectScope", project, key, change==null ? List.of(expected,revisions) : List.of(expected,revisions,change), 201, 200, () -> {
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
            var gid = id();
            var inputs = new ArrayList<StudyGraph.Node>();
            var bodies = new LinkedHashMap<String,String>();
            for (var revision : revisions) {
                try (var q=query(c,"""
                        SELECT t.display_name,t.byte_count,t.source_hash,b.fragment_id,b.heading_path,f.locator,f.content_hash
                        FROM material_import_task t JOIN material_fragment_text b USING(project_id,revision_id)
                        JOIN material_fragment f USING(project_id,revision_id,fragment_id)
                        WHERE t.project_id=? AND t.revision_id=? AND b.ordinal=0
                        """,project,revision);var row=q.executeQuery()) {
                    if(!row.next()) throw unavailable();
                    var source=content(c,files,project,revision,row.getInt(2),row.getString(3));
                    var locator=JSON.readTree(row.getString(6));
                    var body=source.substring(locator.path("start").asInt(),locator.path("end").asInt());
                    if(!ImportFiles.sha(body.getBytes(StandardCharsets.UTF_8)).equals(row.getString(7))) throw unavailable();
                    var headings=previewHeadings(source,locator.path("titles"),row.getString(5));
                    var label=headings.isEmpty() || LocalModels.document(row.getString(1)) ? row.getString(1) : headings.get(0);
                    inputs.add(new StudyGraph.Node(revision,label,0,row.getString(4),"EXTRACTED"));
                    bodies.put(revision,body);
                } catch(IOException ex) { throw unavailable(); }
            }
            var order=StudyGraph.publish(c,project,gid,now,inputs,change,bodies);
            update(c, "INSERT INTO material_project_scope VALUES (?,?,?)", project, next, gid);
            for (int i = 0; i < order.size(); i++) {
                update(c, "INSERT INTO material_project_scope_member VALUES (?,?,?,?)", project, next, order.get(i), i);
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
        return new Scope(version, ready, pending, excluded, 0, ready.size(), reference,StudyGraph.read(c,project,reference));
    }

    @Override
    public FileDetail fileDetail(String project, String revision) {
        return read(c -> fileDetail(c,project,revision));
    }

    private FileDetail fileDetail(Connection c, String project, String revision) throws SQLException {
        try (var q = query(c, """
                SELECT display_name,state,reason,byte_count,source_hash FROM material_import_task
                WHERE project_id=? AND revision_id=?
                """, project, revision); var row = q.executeQuery()) {
            if (!row.next()) throw missing();
            var name = row.getString(1);
            var state = row.getString(2);
            var active = runningJob;
            var stage = "QUEUED".equals(state) && active != null && project.equals(active.project)
                    && revision.equals(active.revision) ? "PROCESSING" : state;
            var extension = name.substring(name.lastIndexOf('.')+1).toLowerCase(java.util.Locale.ROOT);
            return new FileDetail(revision,name,state,stage,row.getString(3),extension,row.getInt(4),row.getString(5));
        }
    }

    @Override
    public RawMarkdown readMarkdownSource(String project, String revision, int offset) {
        return read(c -> {
            var detail = fileDetail(c,project,revision);
            if (!List.of("md","markdown").contains(detail.extension())) throw missing();
            try {
                var bytes=files.readManaged(revision,detail.byteCount(),detail.sourceHash());
                var source=StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
                if (offset<0 || offset>source.length() || (offset<source.length() && Character.isLowSurrogate(source.charAt(offset)))) throw missing();
                int end=offset+prefixLength(source,offset,24_000);
                return new RawMarkdown(source.substring(offset,end),end<source.length()?end:null);
            } catch (java.nio.charset.CharacterCodingException invalid) {
                throw new Rejected(422,"INVALID_UTF8_MARKDOWN","EDIT");
            } catch (IOException invalidCopy) {
                throw unavailable();
            }
        });
    }

    @Override
    public Object readMarkdownImages(String project, String revision, String image) {
        return read(c -> {
            var detail = fileDetail(c,project,revision);
            if (!List.of("md","markdown").contains(detail.extension())) throw missing();
            try {
                var original=ImportFiles.parse(files.readManaged(revision,detail.byteCount(),detail.sourceHash()));
                var assets=MarkdownImages.referenced(original,files.readImages(revision));
                if (image == null) return MarkdownImages.statuses(assets,
                        "QUEUED".equals(detail.state()) ? "QUEUED" : detail.reason());
                var asset=assets.stream().filter(a -> image.equals(a.id())).findFirst().orElseThrow(WorkspaceMaterials::missing);
                var preview=MarkdownImages.thumbnail(asset);
                if (preview==null) throw missing();
                return Map.of("jpeg",java.util.Base64.getEncoder().encodeToString(preview));
            } catch (IOException invalidCopy) {
                throw unavailable();
            }
        });
    }

    @Override
    public Original readParsed(String project, String revision, String page) {
        return readPreview(project,revision,null,null,page);
    }

    @Override
    public Original readOriginal(String project, String revision, long scopeVersion, String fragment, String page) {
        return readPreview(project,revision,scopeVersion,fragment,page);
    }

    private Original readPreview(String project, String revision, Long scopeVersion, String fragment, String page) {
        var position = page == null ? new int[]{0, 0} : java.util.Arrays.stream(page.split("-", -1))
                .mapToInt(Integer::parseInt).toArray();
        return read(c -> {
            if (scopeVersion != null && version(c, project) != scopeVersion) throw stale();
            String displayName;
            String source;
            String reason;
            try (var q = query(c, """
                    SELECT t.display_name,t.byte_count,t.source_hash,t.reason FROM material_import_task t
                    JOIN material_revision r USING(project_id,revision_id)
                    WHERE t.project_id=? AND t.revision_id=? AND r.state='READY'
                      AND (? IS NULL OR EXISTS (
                          SELECT 1 FROM material_project_scope_member m WHERE m.project_id=t.project_id
                            AND m.revision_id=t.revision_id AND m.scope_version=?))
                    """, project, revision, scopeVersion, scopeVersion); var row = q.executeQuery()) {
                if (!row.next()) throw missing();
                displayName = row.getString(1);
                reason = row.getString(4);
                try {
                    source = content(c,files,project,revision,row.getInt(2),row.getString(3));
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
                            original.substring(offset, end), imageOrigin(locator)));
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

    private static ImageOrigin imageOrigin(tools.jackson.databind.JsonNode locator) {
        var origin=locator.path("imageOrigin");
        int line=origin.path("line").asInt(), index=origin.path("index").asInt();
        return line>0 && index>0 ? new ImageOrigin(line,index) : null;
    }

    static String content(Connection c, ImportFiles files, String project, String revision, int size, String hash)
            throws SQLException, IOException {
        var bytes=files.readManaged(revision,size,hash);
        var text=first(c,"""
                SELECT b.body FROM material_fragment_text b JOIN material_revision r USING(project_id,revision_id)
                WHERE b.project_id=? AND b.revision_id=? AND b.ordinal=0 AND r.parse_version IN ('mineru-4.3','markdown-ocr-v1')
                """,project,revision);
        return text==null ? ImportFiles.decode(bytes) : text;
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

    static PreparedStatement query(Connection c, String sql, Object... values) throws SQLException {
        var statement = c.prepareStatement(sql);
        try {
            for (int i = 0; i < values.length; i++) statement.setObject(i + 1, values[i]);
            return statement;
        } catch (SQLException error) {
            statement.close();
            throw error;
        }
    }

    static int update(Connection c, String sql, Object... values) throws SQLException {
        try (var statement = query(c, sql, values)) { return statement.executeUpdate(); }
    }

    static String first(Connection c, String sql, Object... values) throws SQLException {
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

    private record Job(String task, String project, String revision, int size, String hash, long row,String name) {}
    record SearchDoc(String revision, String name, String fragment, int lineStart, int lineEnd,
                             String body, Map<String,Integer> tf, int length, ImageOrigin imageOrigin) {
        SearchDoc(String revision, String name, String fragment, int lineStart, int lineEnd,
                  String body, Map<String,Integer> tf, int length) {
            this(revision,name,fragment,lineStart,lineEnd,body,tf,length,null);
        }
    }
}
