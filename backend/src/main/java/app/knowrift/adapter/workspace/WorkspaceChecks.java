package app.knowrift.adapter.workspace;

import app.knowrift.agent.FixtureCheck;
import app.knowrift.adapter.agent.springai.SpringAiModelAdapter;
import app.knowrift.session.api.Checks;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

final class WorkspaceChecks implements Checks {
    private static final JsonMapper JSON = new JsonMapper();
    private static final String FIXTURE = "# 知隙检验夹具\n\n进程拥有独立的地址空间。\n\n同一进程的线程共享地址空间。";
    private final WorkspaceDatabase database;
    private final ImportFiles files;
    private final boolean fixture;
    private final FixtureCheck localCheck = new FixtureCheck(SpringAiModelAdapter::forLocalFixture);
    private final Path workspace;
    private final Path summaries;
    private static final java.util.concurrent.ExecutorService SUMMARIES = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        var thread = new Thread(r, "knowrift-local-summary");
        thread.setDaemon(true);
        return thread;
    });
    private static final java.util.concurrent.ExecutorService EVALUATIONS = java.util.concurrent.Executors.newCachedThreadPool(r -> {
        var thread = new Thread(r, "knowrift-local-evaluation"); thread.setDaemon(true); return thread;
    });

    WorkspaceChecks(WorkspaceDatabase database, ImportFiles files, Path workspace, boolean fixture) {
        this.database = database;
        this.files = files;
        this.workspace = workspace;
        this.summaries = workspace.resolve("summaries");
        this.fixture = fixture;
        SUMMARIES.execute(this::drainSummaries);
    }

    private record Row(String session, String draft, long cv, long cp, long elapsed, String base, ObjectNode position) {}
    record Source(String revision, String fragment, String markdown, int start, int end, boolean semantic) {
        Source(String revision, String fragment, String markdown) { this(revision,fragment,markdown,0,markdown.length(),false); }
        Source(String revision, String fragment, String markdown, int start, int end) { this(revision,fragment,markdown,start,end,false); }
    }

    public Result start(String project, String scopeRef, String key, String retestFinding) {
        return write((db, now) -> {
            String hash = retestFinding == null ? digest(scopeRef) : digest(scopeRef,retestFinding);
            var saved = receipt(db, "check.start", project, key, hash);
            if (saved != null) return new Result(200, saved);
            validateScope(db, project, scopeRef);
            var sid = id();
            var did = id();
            if (materialWaiting(db, project, scopeRef)) {
                if (retestFinding != null) throw reject(409,"SOURCE_UNAVAILABLE","STOP");
                // No stem, no checklist and no clock until the required material is ready.
                var waiting = JSON.createObjectNode();
                waiting.put("scopeRef", scopeRef);
                waiting.putObject("presentation").put("presentationId", id())
                        .put("phase", "WAITING").put("elapsedMs", 0).put("canContinue", false);
                execute(db, "INSERT INTO session(sid,project_id,mode,topic) VALUES(?,?,'DAILY',?)", sid, project, "地址空间");
                execute(db, "INSERT INTO draft VALUES(?,?,NULL,'ACTIVE',0,0,0,?)", sid, did, waiting.toString());
                var waitingResult = snapshot(new Row(sid, did, 0, 0, 0, null, waiting));
                saveReceipt(db, "check.start", project, key, hash, waitingResult);
                return new Result(201, waitingResult);
            }
            var source = source(db, project, scopeRef);
            String retestTitle = null;
            if (retestFinding != null) {
                if (!fixture) throw reject(409,"EVALUATION_UNAVAILABLE","STOP");
                var finding = PracticeInsights.local(db,project,scopeRef).findings().stream()
                        .filter(f -> f.id().equals(retestFinding) && !f.status().equals("FIXED"))
                        .filter(f -> source.revision.equals(f.source().revision()) && source.fragment.equals(f.source().fragment()))
                        .findFirst().orElseThrow(WorkspaceChecks::stale);
                retestTitle = finding.title();
            }
            var qid = id();
            var position = JSON.createObjectNode();
            position.put("scopeRef", scopeRef);
            if (retestTitle != null) position.put("retestFinding", retestFinding);
            position.put("questionId", qid);
            position.putObject("presentation").put("presentationId", id()).put("visibleQuestionId", qid)
                    .put("phase", "PRESENTING").put("channel", "TEXT").put("elapsedMs", 0).put("canContinue", false);
            position.putObject("input").put("kind", "TEXT").put("inputVersion", 0).put("segmentId", id()).put("text", "");
            execute(db, "INSERT INTO session(sid,project_id,mode,topic) VALUES(?,?,'DAILY',?)", sid, project,
                    retestTitle == null ? "地址空间" : "复测 · " + retestTitle);
            execute(db, "INSERT INTO draft VALUES(?,?,NULL,'ACTIVE',0,0,0,?)", sid, did, position.toString());
            prepareQuestions(db, sid, did, qid, source, retestTitle);
            var result = snapshot(new Row(sid, did, 0, 0, 0, null, position));
            saveReceipt(db, "check.start", project, key, hash, result);
            return new Result(201, result);
        });
    }

    private void prepareQuestions(Connection db, String sid, String did, String qid, Source source) throws SQLException {
        prepareQuestions(db,sid,did,qid,source,null);
    }

    private void prepareQuestions(Connection db, String sid, String did, String qid, Source source, String retestTitle) throws SQLException {
        var items = localCheck.prepare(source.markdown);
        if (retestTitle != null) {
            items = items.stream().filter(item -> item.title().equals(retestTitle)).toList();
            if (items.size() != 1) throw stale();
        }
        for (int i = 0; i < items.size(); i++) {
            var candidate = items.get(i);
            var item = id();
            var question = i == 0 ? qid : id();
            execute(db, "INSERT INTO check_item VALUES(?,?,?,?,NULL)", sid, item, did, candidate.title());
            execute(db, "INSERT INTO rubric VALUES(?,?,?,?)", sid, item, id(), candidate.requirement());
            execute(db, "INSERT INTO question VALUES(?,?,?,?,0,1,?,'LOCAL','VERIFIED')", sid, question, item, did,
                    retestTitle == null ? candidate.prompt() : FixtureCheck.followUp(candidate.prompt(), 2));
            execute(db, "INSERT INTO question_source(sid,qid,source_id,revision_id,fragment_id) VALUES(?,?,?,?,?)",
                    sid, question, id(), source.revision, source.fragment);
        }
    }

    private static void validateScope(Connection db, String project, String scopeRef) throws SQLException {
        var requested = query(db, "SELECT project_id FROM material_project_scope WHERE scope_ref=?", r -> r.getString(1), scopeRef);
        if (requested == null) throw stale();
        if (!project.equals(requested)) throw reject(403, "SCOPE_FORBIDDEN", "STOP");
        if (query(db, """
                SELECT 1 FROM material_project_scope s JOIN material_project_scope_current c USING(project_id,scope_version)
                WHERE s.project_id=? AND s.scope_ref=?
                """, r -> r.getInt(1), project, scopeRef) == null) throw stale();
    }

    private boolean materialWaiting(Connection db, String project, String scopeRef) throws SQLException {
        if (fixture && java.nio.file.Files.exists(workspace.resolve("check-wait-material"), LinkOption.NOFOLLOW_LINKS)) return true;
        var version = query(db, "SELECT scope_version FROM material_project_scope WHERE project_id=? AND scope_ref=?",
                r -> r.getLong(1), project, scopeRef);
        if (version == null) throw stale();
        int members = query(db, "SELECT count(*) FROM material_project_scope_member WHERE project_id=? AND scope_version=?",
                r -> r.getInt(1), project, version);
        int ready = query(db, """
                SELECT count(*) FROM material_project_scope_member m
                JOIN material_revision r USING(project_id,revision_id)
                JOIN material_import_task t USING(project_id,revision_id)
                WHERE m.project_id=? AND m.scope_version=? AND r.state='READY' AND t.state='SUCCEEDED'
                """, r -> r.getInt(1), project, version);
        return members == 0 || ready != members;
    }

    private boolean questionWaiting(Connection db, String sid, ObjectNode position, String qid) throws SQLException {
        var project = query(db, "SELECT project_id FROM session WHERE sid=?", r -> r.getString(1), sid);
        if (project == null) return true;
        var scopeRef = text(position, "scopeRef");
        if (!scopeRef.isEmpty() && materialWaiting(db, project, scopeRef)) return true;
        return query(db, """
                SELECT 1 FROM question_source s
                JOIN material_revision r ON r.project_id=? AND r.revision_id=s.revision_id
                JOIN material_import_task t ON t.project_id=r.project_id AND t.revision_id=r.revision_id
                WHERE s.sid=? AND s.qid=? AND r.state='READY' AND t.state='SUCCEEDED'
                """, r -> true, project, sid, qid) == null;
    }

    private void promoteWaiting(String project, String session) {
        boolean waiting;
        try {
            waiting = read(db -> "WAITING".equals(text(active(db, project, session).position.path("presentation"), "phase")));
        } catch (RuntimeException notWaiting) {
            return;
        }
        if (!waiting) return;
        try {
            write((db, now) -> {
                var row = active(db, project, session);
                var shown = row.position.withObject("presentation");
                if (!"WAITING".equals(text(shown, "phase"))) return null;
                var scopeRef = text(row.position, "scopeRef");
                if (scopeRef.isEmpty() || materialWaiting(db, project, scopeRef)) return null;
                var qid = text(row.position, "questionId");
                if (qid.isEmpty()) {
                    var source = source(db, project, scopeRef);
                    qid = id();
                    prepareQuestions(db, session, row.draft, qid, source);
                    row.position.put("questionId", qid);
                }
                shown.put("presentationId", id()).put("visibleQuestionId", qid).put("phase", "PRESENTING")
                        .put("channel", "TEXT").put("elapsedMs", 0).put("canContinue", false);
                row.position.withObject("input").put("kind", "TEXT").put("inputVersion", 0).put("segmentId", id()).put("text", "");
                row.position.put("status", "ACTIVE");
                merge(db, row, row.elapsed);
                return null;
            });
        } catch (Rejected | IllegalStateException stillWaiting) {
            // Delivery is retried on the next read; invalid or changing sources do not expose a stem.
        }
    }

    private Source source(Connection db, String project, String scopeRef) throws SQLException {
        validateScope(db, project, scopeRef);
        return sources(db, project, scopeRef, false).get(0);
    }

    List<Source> sources(Connection db, String project, String scopeRef, boolean live) throws SQLException {
        validateScope(db, project, scopeRef);
        if (!live && !fixture) throw reject(409, "SOURCE_FIXTURE_UNAVAILABLE", "EDIT");
        try (var stmt = prepare(db, """
                SELECT r.revision_id,t.byte_count,t.source_hash,r.source_version,r.parse_version,r.chunk_version,
                       f.fragment_id,f.content_hash,b.ordinal,b.line_start,b.line_end,f.locator,r.document_id,r.scope_hash,r.fragment_count
                FROM material_project_scope s
                JOIN material_project_scope_member m USING(project_id,scope_version)
                JOIN material_revision r USING(project_id,revision_id)
                JOIN material_import_task t USING(project_id,revision_id)
                JOIN material_fragment f USING(project_id,revision_id)
                JOIN material_fragment_text b USING(project_id,revision_id,fragment_id)
                WHERE s.project_id=? AND s.scope_ref=? AND r.state='READY' AND (t.state='SUCCEEDED' OR (? AND t.state='PARTIAL' AND t.reason LIKE 'MARKDOWN_IMAGE_GAPS:%'))
                ORDER BY m.ordinal,b.ordinal
                """, project, scopeRef,live); var rows = stmt.executeQuery()) {
            var sources = new java.util.ArrayList<Source>();
            var documents = new java.util.LinkedHashMap<String,ImportFiles.Parsed>();
            int verifiedFragments = 0;
            while (rows.next()) {
                if (!live && sources.size() >= 1) throw fixtureUnavailable();
                var revision = rows.getString(1);
                var parsed = documents.get(revision);
                if (parsed == null) {
                    parsed = ImportFiles.parse(WorkspaceMaterials.content(db,files,project,revision,rows.getInt(2),rows.getString(3)).getBytes(StandardCharsets.UTF_8));
                    documents.put(revision,parsed);
                }
                int ordinal = rows.getInt(9);
                if (ordinal < 0 || ordinal >= parsed.fragments().size()) throw fixtureUnavailable();
                var part = parsed.fragments().get(ordinal);
                var body = parsed.text().substring(part.start(), part.end());
                var excerpt = parsed.fragments().size() == 1 ? parsed.text() : body.stripTrailing();
                var locator = JSON.readTree(rows.getString(12));
                if ((live ? !excerpt.isBlank() && (parsed.reason() == null
                              || MarkdownImages.VERSION.equals(rows.getString(5)) || parsed.reason().startsWith("IMAGE_REFERENCES_UNPROCESSED:"))
                          : FIXTURE.equals(parsed.text().replace("\r\n", "\n").stripTrailing()))
                        && rows.getString(3).equals(rows.getString(4))
                        && ("markdown-v1".equals(rows.getString(5)) || live && List.of("mineru-4.3",MarkdownImages.VERSION).contains(rows.getString(5)))
                        && rows.getString(5).equals(rows.getString(6))
                        && ImportFiles.sha(body.getBytes(StandardCharsets.UTF_8)).equals(rows.getString(8))
                        && ("f" + (ordinal + 1)).equals(rows.getString(7))
                        && rows.getInt(10) == part.lineStart() && rows.getInt(11) == part.lineEnd()
                        && locator.path("start").asInt(-1) == part.start() && locator.path("end").asInt(-1) == part.end()
                        && revision.equals(rows.getString(13)) && rows.getInt(15) == parsed.fragments().size()
                        && ImportFiles.sha(("WHOLE_DOCUMENT:" + rows.getString(3)).getBytes(StandardCharsets.UTF_8)).equals(rows.getString(14))) {
                    verifiedFragments++;
                    if (live) {
                        for (int offset = 0; offset < excerpt.length();) {
                            int end = Math.min(excerpt.length(), offset + 400);
                            if (end < excerpt.length()) {
                                int boundary = excerpt.lastIndexOf('\n', end);
                                if (boundary > offset + 120) end = boundary;
                                if (end > offset && Character.isHighSurrogate(excerpt.charAt(end - 1))) end--;
                            }
                            if (end <= offset) throw fixtureUnavailable();
                            sources.add(new Source(revision, rows.getString(7), excerpt.substring(offset,end),
                                    part.start() + offset, part.start() + end, true));
                            offset = end;
                            while (offset < excerpt.length() && excerpt.charAt(offset) == '\n') offset++;
                        }
                    } else sources.add(new Source(revision, rows.getString(7), excerpt));
                } else throw fixtureUnavailable();
            }
            int members = query(db, """
                SELECT count(*) FROM material_project_scope JOIN material_project_scope_member USING(project_id,scope_version)
                WHERE project_id=? AND scope_ref=?
                """, r -> r.getInt(1), project, scopeRef);
            if (!sources.isEmpty() && members == documents.size()
                    && verifiedFragments == documents.values().stream().mapToInt(p -> p.fragments().size()).sum())
                return List.copyOf(sources);
        } catch (IOException error) {
            throw reject(409, "SOURCE_FIXTURE_UNAVAILABLE", "EDIT");
        }
        throw reject(409, "SOURCE_FIXTURE_UNAVAILABLE", "EDIT");
    }

    public Object read(String project, String session) {
        promoteWaiting(project, session);
        return read(db -> {
            var row = active(db, project, session);
            var result = snapshot(row);
            // A competing submitter can only rely on an answer backed by its receipt and live attempt.
            if (result.get("answerId") != null) {
                var state = query(db, """
                        SELECT t.state FROM answer a
                        JOIN attempt t ON t.sid=a.sid AND t.aid=a.aid
                        WHERE a.sid=? AND a.qid=? AND a.aid=? AND t.tid=?
                        AND NOT EXISTS (SELECT 1 FROM attempt n WHERE n.sid=t.sid
                            AND n.aid=t.aid AND n.previous_tid=t.tid)
                        """, r -> r.getString(1), session, result.get("questionId"),
                        result.get("answerId"), text(row.position, "attemptId"));
                if (state == null) throw stale();
                result.put("status", "TIMED_OUT".equals(state) ? "INCOMPLETE" : "ACCEPTED");
                result.put("currentAttempt", currentAttempt(db, session, String.valueOf(result.get("answerId"))));
                var adopted = adoptedEvaluation(db, session, row.draft, String.valueOf(result.get("answerId")));
                result.put("adoptedEvaluationId", adopted);
                if("ENDED".equals(text(row.position.path("presentation"),"phase"))) result.put("status", "COMPLETED");
            }
            return result;
        });
    }

    public Object visible(String project, String session, String draft, String presentation, long cv, long cp) {
        return read(db -> {
            var row = active(db, project, session);
            var shown = row.position.path("presentation");
            if (!row.draft.equals(draft) || !text(shown, "presentationId").equals(presentation) || row.cv != cv || row.cp != cp) throw stale();
            var phase = text(shown, "phase");
            var view = new LinkedHashMap<String, Object>(Map.of("sessionId", session, "draftId", draft,
                    "presentationId", presentation, "contentVersion", cv, "checkpointVersion", cp,
                    "mode", "DAILY", "phase", phase, "allowedActions", List.of("EXIT")));
            var reviews=new java.util.ArrayList<Map<String,String>>();
            try(var stmt=prepare(db,"SELECT a.aid,q.prompt FROM answer a JOIN question q USING(sid,qid) WHERE a.sid=? ORDER BY a.rowid",session);
                var rows=stmt.executeQuery()) {
                while(rows.next()) {
                    var aid=rows.getString(1);
                    var eid=adoptedEvaluation(db,session,draft,aid);
                    if(eid!=null && !"FOLLOW_UP".equals(progression(db,session,eid).decision())) reviews.add(Map.of("answer",aid,"prompt",rows.getString(2),"evaluation",eid,
                        "conclusion",query(db,"SELECT conclusion FROM evaluation WHERE sid=? AND eid=?",r->r.getString(1),session,eid)));
                }
            }
            view.put("reviews",reviews);
            if ("WAITING".equals(phase) || "ENDED".equals(phase)) return view;
            if (!"PRESENTING".equals(phase) && !"ANSWERING".equals(phase) && !"REVIEWING".equals(phase)) throw stale();
            var question = text(shown, "visibleQuestionId");
            var prompt = query(db, "SELECT prompt,snapshot_version,ordinal,item_id FROM question WHERE sid=? AND qid=?",
                    r -> Map.of("questionText", r.getString(1), "visibleSnapshotVersion", r.getLong(2),
                            "followUpIndex", r.getInt(3), "itemId", r.getString(4)), session, question);
            if (prompt == null) throw stale();
            view.putAll(prompt);
            addQuestionContext(db, session, row.draft, question, view);
            view.put("visibleQuestionId", question);
            view.put("allowedActions", switch (phase) {
                case "PRESENTING" -> List.of("DISPLAY", "EXIT");
                case "ANSWERING" -> List.of("EDIT", "SUBMIT", "EXIT");
                default -> List.of("CHECK_RECEIPT", "EXIT");
            });
            view.put("input", row.position.path("input"));
            view.put("deliveredHints", List.of());
            var hint = row.position.path("hint");
            var hintState = hint.path("state").stringValue("");
            if ("SHOWN".equals(hintState)) {
                view.put("hint", hint);
                view.put("deliveredHints", List.of(hint));
            } else if ("UNRESOLVED".equals(hintState)) {
                view.put("hint", Map.of("hintId", text(hint,"hintId"), "state", hintState));
            }
            view.put("questionId",question);
            var answer=row.position.path("answerId").stringValue(null); view.put("answerId",answer);
            if(answer!=null){
                if ("ACCEPTED".equals(row.position.path("input").path("kind").asText())) {
                    var confirmed = query(db, "SELECT confirmed_text FROM answer WHERE sid=? AND aid=? AND qid=?",
                            r -> r.getString(1), session, answer, question);
                    if (confirmed == null) throw stale();
                    view.put("input", row.position.withObject("input").deepCopy().put("text", confirmed));
                }
                view.put("currentAttempt",currentAttempt(db,session,answer));
                var eid = adoptedEvaluation(db, session, draft, answer);
                view.put("adoptedEvaluationId",eid);
                if(eid!=null){
                    boolean follow = "FOLLOW_UP".equals(progression(db, session, eid).decision());
                    view.put("willFollowUp", follow);
                    view.put("feedback", feedback(db, session, eid, follow));
                    view.put("allowedActions",List.of("CHECK_RECEIPT","PROGRESS","EXIT"));
                }
            }
            return view;
        });
    }

    private static void addQuestionContext(Connection db, String session, String draft, String question,
                                           Map<String,Object> view) throws SQLException {
        var prior = new java.util.ArrayList<Map<String,Object>>();
        try (var stmt = prepare(db, """
                WITH RECURSIVE layers(did) AS (
                    SELECT ? UNION ALL SELECT p.did FROM layers l JOIN draft d ON d.sid=? AND d.did=l.did
                    JOIN savepoint_record p ON p.sid=d.sid AND p.save_id=d.base_save_id
                )
                SELECT i.item_id FROM check_item i JOIN layers l ON l.did=i.did
                WHERE i.sid=? ORDER BY i.rowid
                """, draft, session, session); var rows=stmt.executeQuery()) {
            int index=0, total=0;
            while (rows.next()) {
                total++;
                if (rows.getString(1).equals(view.get("itemId"))) index=total;
            }
            if (index>0) { view.put("itemNumber",index); view.put("itemTotal",total); }
        }
        if (!Integer.valueOf(0).equals(view.get("followUpIndex"))) {
            try (var stmt = prepare(db, """
                    WITH RECURSIVE layers(did) AS (
                        SELECT ? UNION ALL SELECT p.did FROM layers l JOIN draft d ON d.sid=? AND d.did=l.did
                        JOIN savepoint_record p ON p.sid=d.sid AND p.save_id=d.base_save_id
                    )
                    SELECT q.qid,q.prompt,a.confirmed_text,a.aid,q.ordinal
                    FROM question current JOIN question q ON q.sid=current.sid AND q.item_id=current.item_id
                    JOIN advancement v ON v.sid=q.sid AND v.qid=q.qid
                    JOIN layers l ON l.did=v.did
                    JOIN answer a ON a.sid=v.sid AND a.aid=v.aid
                    WHERE current.sid=? AND current.qid=? AND q.ordinal<current.ordinal
                    ORDER BY q.ordinal
                    """, draft, session, session, question); var rows=stmt.executeQuery()) {
                while (rows.next()) {
                    var turn = new LinkedHashMap<String,Object>();
                    turn.put("id",rows.getString(1));
                    turn.put("prompt",rows.getString(2));
                    turn.put("answer",rows.getString(3));
                    turn.put("ordinal",rows.getInt(5));
                    var eid=adoptedEvaluation(db,session,draft,rows.getString(4));
                    if (eid!=null) turn.put("feedback",feedback(db,session,eid,true));
                    prior.add(turn);
                }
            }
        }
        view.put("priorTurns",prior);
        view.remove("itemId");
    }

    public List<String> checklist(String project, String session) {
        return read(db -> {
            var row = active(db, project, session);
            var result = new java.util.ArrayList<String>();
            try (var stmt = prepare(db, "WITH RECURSIVE layers(did,depth) AS (SELECT ?,0 UNION ALL SELECT p.did,l.depth+1 FROM layers l JOIN draft d ON d.sid=? AND d.did=l.did JOIN savepoint_record p ON p.sid=d.sid AND p.save_id=d.base_save_id) SELECT c.concept_id FROM check_item c JOIN layers l ON l.did=c.did WHERE c.sid=? ORDER BY l.depth DESC,c.rowid", row.draft,session,session);
                 var records = stmt.executeQuery()) {
                while (records.next()) result.add(records.getString(1));
            }
            return result;
        });
    }

    public Result present(Identity identity, String key, long tick) {
        return write((db, now) -> {
            authorize(db, identity.project(), identity.session());
            var hash = digest(identity, tick);
            var old = query(db, """
                    SELECT digest,presentation_id,event,result_cp FROM presentation_receipt
                    WHERE sid=? AND did=? AND op_key=?
                    """, r -> {
                if (!hash.equals(r.getString(1))) throw conflict();
                return presentationResult(key, r.getString(2), r.getString(3), r.getLong(4));
            }, identity.session(), identity.draft(), key);
            if (old != null) return new Result(200, old);
            var row = matching(db, identity, "PRESENTING");
            var shown = row.position.withObject("presentation");
            if (!"TEXT".equals(text(shown, "channel"))) throw stale();
            shown.put("phase", "ANSWERING");
            merge(db, row, row.elapsed);
            execute(db, "INSERT INTO presentation_receipt VALUES(?,?,?,?,?,?,'TEXT_VISIBLE',?)", row.session, row.draft,
                    key, hash, identity.presentation(), identity.question(), row.cp + 1);
            return new Result(201, presentationResult(key, identity.presentation(), "TEXT_VISIBLE", row.cp + 1));
        });
    }

    @Override
    public Result hint(Identity identity, String key, String hintId, String state, long tick) {
        return write((db, now) -> {
            var row = matching(db, identity, "ANSWERING");
            if (!fixture || !"TEXT".equals(text(row.position.path("input"), "kind"))
                    || !"TEXT".equals(text(row.position.path("presentation"), "channel"))) throw stale();
            String owner = identity.project() + "/" + row.session + "/" + row.draft;
            String hash = digest(identity, hintId, state, tick);
            var replay = receipt(db, "check.hint", owner, key, hash);
            if (replay != null) return new Result(200, replay);
            var target = query(db, """
                    SELECT q.item_id,i.concept_id,r.point_id FROM question q
                    JOIN session s USING(sid) JOIN check_item i USING(sid,item_id)
                    JOIN rubric r USING(sid,item_id)
                    WHERE q.sid=? AND q.qid=? AND s.mode='DAILY'
                    """, r -> new String[]{r.getString(1),r.getString(2),r.getString(3)},row.session,identity.question());
            if (target == null) throw stale();
            var hint = row.position.withObject("hint");
            String before = hint.path("state").stringValue("");
            boolean request = "REQUEST".equals(state);
            if (request && before.isEmpty()) {
                String content = switch (target[1]) {
                    case "进程地址空间" -> "想一想，两个进程使用相同的虚拟地址时，访问的一定是同一份数据吗？";
                    case "线程共享边界" -> "想一想，为什么同一进程中的两个线程可以读写同一个全局变量？";
                    default -> throw stale();
                };
                hint.put("hintId", id()).put("text", content).put("pointId",target[2])
                        .put("state",state).put("generatedAt",now).put("contentVersion",row.cv);
            } else if (!request) {
                if (!hintId.equals(text(hint,"hintId")) || tick < 0) throw stale();
                if (!before.equals(state)) {
                    if (!("REQUEST".equals(before) && "UNRESOLVED".equals(state))
                            && !("UNRESOLVED".equals(before) && "SHOWN".equals(state))) throw stale();
                    hint.put("state",state).put("channel","TEXT").put("occurredAtTickMs",tick);
                    if ("SHOWN".equals(state)) hint.put("start",0).put("end",text(hint,"text").length());
                }
            }
            String current = text(hint, "state");
            boolean changed = !before.equals(current);
            if (changed) {
                long seq = query(db,"SELECT coalesce(max(seq),0)+1 FROM interaction WHERE sid=? AND item_id=?",
                        r -> r.getLong(1),row.session,target[0]);
                execute(db,"INSERT INTO interaction VALUES(?,?,?,?,?,?,?,?,?)",row.session,target[0],seq,
                        identity.question(),row.draft,"hint:" + text(hint,"hintId") + ":" + current,
                        request ? "HINT_REQUEST" : "HINT_DELIVERY",now,hint.toString());
                merge(db,row,row.elapsed);
            }
            var data = Map.of("hintId",text(hint,"hintId"),"text",text(hint,"text"),"state",current,
                    "contentVersion",row.cv,"checkpointVersion",row.cp+(changed ? 1 : 0));
            saveReceipt(db,"check.hint",owner,key,hash,data);
            return new Result(changed ? 201 : 200,data);
        });
    }

    public Result edit(Identity identity, String key, String segment, long version, String text) {
        return write((db, now) -> {
            authorize(db, identity.project(), identity.session());
            var hash = digest(identity, segment, version, text);
            var owner = identity.project() + "/" + identity.session() + "/" + identity.draft();
            var old = receipt(db, "check.edit", owner, key, hash);
            if (old != null) return new Result(200, old);
            var row = matching(db, identity, "ANSWERING");
            var input = row.position.withObject("input");
            if (!"TEXT".equals(text(input, "kind")) || !segment.equals(text(input, "segmentId"))
                    || input.path("inputVersion").asLong() != version) throw stale();
            input.put("text", text).put("inputVersion", version + 1);
            merge(db, row, row.elapsed);
            var data = new LinkedHashMap<String, Object>(Map.of("segmentId", segment, "inputVersion", version + 1,
                    "contentVersion", row.cv, "checkpointVersion", row.cp + 1));
            data.put("recordingId", null);
            saveReceipt(db, "check.edit", owner, key, hash, data);
            return new Result(201, data);
        });
    }

    public long clock(Identity identity, String segment, long delta) {
        if (delta < 0 || delta > 1800) throw new IllegalArgumentException();
        return write((db, now) -> {
            var row = matching(db, identity, "ANSWERING");
            var input = row.position.path("input");
            if (!"TEXT".equals(text(input, "kind")) || !segment.equals(text(input, "segmentId"))) throw stale();
            var shown = row.position.withObject("presentation");
            long elapsed = shown.path("elapsedMs").asLong() + delta;
            if (delta > 0) {
                shown.put("elapsedMs", elapsed);
                merge(db, row, row.elapsed + delta);
            }
            return elapsed;
        });
    }

    @Override
    public Result retry(String project, String session, String draft, long cv, String answer,
                        String previous, String key, long submittedAt, long deadline) {
        if (!fixture) throw reject(409, "EVALUATION_UNAVAILABLE", "STOP");
        var hash = digest(project, session, draft, cv, answer, previous);
        var result = write((db, now) -> {
            authorize(db, project, session);
            var old = query(db, "SELECT digest,tid,accepted_cv FROM retry_receipt WHERE sid=? AND aid=? AND retry_key=?",
                    r -> { if (!hash.equals(r.getString(1))) throw conflict(); return new Object[]{r.getString(2),r.getLong(3)}; }, session, answer, key);
            if (old != null) return retryAccepted(db, session, answer, previous, (String)old[0], (long)old[1]);
            var row = active(db, project, session);
            if (!row.draft.equals(draft) || row.cv != cv || !answer.equals(text(row.position, "answerId"))) throw stale();
            var current = currentAttempt(db, session, answer);
            if (current == null || !previous.equals(current.get("attemptId")) || !Boolean.TRUE.equals(current.get("retryable"))) throw stale();
            long tick = KernelClock.INSTANCE.GetTickCount64();
            if (submittedAt > tick || deadline <= tick || deadline - submittedAt > 60_000) throw reject(400,"INVALID_ARGUMENT","STOP");
            var attempt = id();
            execute(db, "INSERT INTO attempt(sid,tid,aid,did,previous_tid,state,reason,retryable,start_tick,deadline_tick) VALUES(?,?,?,?,?,'QUEUED',NULL,0,?,?)",
                    session, attempt, answer, draft, previous, submittedAt, deadline);
            execute(db, "INSERT INTO retry_receipt(sid,aid,retry_key,did,tid,digest,accepted_cv) VALUES(?,?,?,?,?,?,?)", session, answer, key, draft, attempt, hash, cv + 1);
            execute(db, "INSERT INTO outbox(sid,event_id,did,kind,dedup_key,body_ref,created_at,max_attempts) VALUES(?,?,?,'EVALUATE',?,?,?,1)", session, id(), draft, attempt, attempt, now);
            execute(db, "UPDATE draft SET cv=cv+1,cp=cp+1,position_json=json_set(position_json,'$.attemptId',?) WHERE sid=? AND did=? AND cv=? AND cp=?",attempt,session,draft,cv,row.cp);
            checkpoint("evaluation-retry-accepted");
            EVALUATIONS.submit(() -> evaluate(session, draft, answer, attempt, previous));
            return new Result(201, retryPayload(session, answer, previous, attempt, cv + 1));
        });
        return result;
    }

    @Override
    public Object retryReceipt(String project, String session, String answer, String key) {
        return read(db -> {
            authorize(db, project, session);
            var receipt = query(db, "SELECT t.previous_tid,r.tid,r.accepted_cv FROM retry_receipt r JOIN attempt t ON t.sid=r.sid AND t.aid=r.aid AND t.tid=r.tid WHERE r.sid=? AND r.aid=? AND r.retry_key=?",
                    r -> Map.of("answerId",answer,"previousAttemptId",r.getString(1),"attemptId",r.getString(2),"status","ACCEPTED","contentVersion",r.getLong(3)), session, answer, key);
            if (receipt == null) return Map.of("receiptStatus", "NOT_FOUND");
            var result = new LinkedHashMap<String,Object>(); result.put("receipt",receipt);
            var current = currentAttempt(db, session, answer); var sanitized=new LinkedHashMap<String,Object>();
            for(var k:List.of("attemptId","state","retryable","reason")) if(current.containsKey(k) && current.get(k)!=null) sanitized.put(k,current.get(k));
            result.put("currentAttempt", sanitized);
            return result;
        });
    }

    @Override
    public Result progress(String project, String session, String draft, long cv, String question, String answer, String key) {
        if (!fixture) throw reject(409, "EVALUATION_UNAVAILABLE", "STOP");
        var hash = digest(project,session,draft,cv,question,answer);
        return write((db,now) -> {
            authorize(db,project,session);
            var replay = receipt(db,"check.progress",project+"/"+session+"/"+draft,key,hash);
            if (replay != null) return new Result(200, JSON.convertValue(replay, Map.class));
            var row = active(db,project,session);
            if (!row.draft.equals(draft) || row.cv != cv || !question.equals(text(row.position,"questionId"))
                    || !answer.equals(text(row.position,"answerId"))) throw stale();
            var adopted = adoptedEvaluation(db, session, draft, answer);
            if (adopted == null) throw stale();
            var item = query(db,"SELECT item_id FROM question WHERE sid=? AND qid=?",r->r.getString(1),session,question);
            var next = query(db, """
                    WITH RECURSIVE layers(did,depth) AS (
                        SELECT ?,0 UNION ALL
                        SELECT p.did,l.depth+1 FROM layers l
                        JOIN draft d ON d.sid=? AND d.did=l.did
                        JOIN savepoint_record p ON p.sid=d.sid AND p.save_id=d.base_save_id
                    ), ordered AS (
                        SELECT q.qid, lead(q.qid) OVER (ORDER BY l.depth DESC,i.rowid,q.ordinal) AS next_qid
                        FROM question q JOIN check_item i ON i.sid=q.sid AND i.item_id=q.item_id
                        JOIN layers l ON l.did=i.did WHERE q.sid=? AND q.did IN (SELECT did FROM layers)
                    )
                    SELECT next_qid FROM ordered WHERE qid=?
                    """, r -> r.getString(1), draft, session, session, question);
            var source=query(db,"WITH RECURSIVE layers(did,depth) AS (SELECT ?,0 UNION ALL SELECT p.did,l.depth+1 FROM layers l JOIN draft d ON d.sid=? AND d.did=l.did JOIN savepoint_record p ON p.sid=d.sid AND p.save_id=d.base_save_id) SELECT s.revision_id,s.fragment_id FROM question_source s JOIN layers l ON l.did=(SELECT did FROM question WHERE sid=s.sid AND qid=s.qid) WHERE s.sid=? AND s.qid=? ORDER BY l.depth LIMIT 1",r->new String[]{r.getString(1),r.getString(2)},draft,session,session,question);
            if(source==null || source[0]==null || source[1]==null) throw reject(409,"SOURCE_UNAVAILABLE","STOP");
            var plan = progression(db, session, adopted);
            String decision = row.position.hasNonNull("retestFinding") && "FOLLOW_UP".equals(plan.decision())
                    ? "NEEDS_REVIEW" : plan.decision();
            boolean follow = "FOLLOW_UP".equals(decision);
            int count = plan.ordinal() + (follow ? 1 : 0);
            if (follow) {
                next = id();
                execute(db,"INSERT INTO question VALUES(?,?,?,?,?,1,?,'LOCAL','VERIFIED')",
                        session,next,item,draft,count,FixtureCheck.followUp(plan.mainPrompt(),count));
                execute(db,"INSERT INTO question_source(sid,qid,source_id,revision_id,fragment_id) VALUES(?,?,?,?,?)",
                        session,next,id(),source[0],source[1]);
            }
            execute(db,"INSERT INTO advancement VALUES(?,?,?,?,?,?,?,?)",session,question,item,draft,answer,adopted,decision,next);
            execute(db,"""
                    INSERT INTO progress(sid,did,item_id,mastery,followups,elapsed_ms) VALUES(?,?,?,?,?,?)
                    ON CONFLICT(sid,did,item_id) DO UPDATE SET mastery=excluded.mastery,
                        followups=excluded.followups,elapsed_ms=excluded.elapsed_ms
                    """,session,draft,item,follow ? "IN_PROGRESS" : decision,count,row.elapsed);
            if (next != null) {
                row.position.remove("hint");
                row.position.put("questionId",next); row.position.remove("answerId"); row.position.remove("attemptId"); row.position.remove("questionAnswerId"); row.position.remove("adoptedEvaluationId");
                boolean waiting = questionWaiting(db, session, row.position, next);
                var shown=row.position.withObject("presentation"); shown.put("presentationId",id()).put("visibleQuestionId",next).put("phase",waiting?"WAITING":"PRESENTING").put("channel","TEXT").put("elapsedMs",0).put("canContinue",false);
                row.position.put("status","ACTIVE").remove("contentVersion");
                row.position.withObject("input").put("kind","TEXT").put("inputVersion",0).put("segmentId",id()).put("text","");
            } else { row.position.withObject("presentation").put("phase","ENDED").put("canContinue",false); row.position.put("status","COMPLETED"); }
            if(execute(db,"UPDATE draft SET cv=cv+1,cp=cp+1,position_json=? WHERE sid=? AND did=? AND cv=? AND cp=?",row.position.toString(),session,draft,cv,row.cp)!=1) throw stale();
            var data=new LinkedHashMap<String,Object>(); data.put("idempotencyKey",key); data.put("questionId",question); data.put("answerId",answer); data.put("adoptedEvaluationId",adopted); data.put("decision",decision); data.put("nextQuestionId",next); data.put("progressionPending",false); data.put("contentVersion",cv+1); data.put("checkpointVersion",row.cp+1);
            saveReceipt(db,"check.progress",project+"/"+session+"/"+draft,key,hash,data); return new Result(201,data);
        });
    }

    @Override
    public Result close(String project,String session,String draft,long cv,String base,String operation,String key,long sourceCp){
        if(!"SAVE".equals(operation)&&!"DISCARD".equals(operation)) throw reject(400,"INVALID_ARGUMENT","STOP");
        var hash=digest(project,session,draft,cv,base,operation);
        Result closed = write((db,now)->{
            authorize(db,project,session);
            var old=query(db,"SELECT digest,kind,did,result_save_id FROM op_receipt WHERE sid=? AND op_key=?",r->{if(!hash.equals(r.getString(1))||!operation.equals(r.getString(2))||!draft.equals(r.getString(3)))throw conflict();return new String[]{r.getString(2),r.getString(4)};},session,key);
            if(old!=null)return new Result(200,operationResult(operation,old[1],base));
            var row=active(db,project,session);
            if(!row.draft.equals(draft)||row.cv!=cv||!java.util.Objects.equals(row.base,base))throw stale();
            if("DISCARD".equals(operation)){
                execute(db,"INSERT INTO op_receipt VALUES(?,?,?,'DISCARD',?,?,NULL,NULL,NULL,?)",session,key,draft,hash,cv,now);
            var baseDraft=query(db,"SELECT did FROM savepoint_record WHERE sid=? AND save_id IS ?",r->r.getString(1),session,base);
            execute(db,"UPDATE outbox SET state='CANCELLED',finished_at=max(created_at,?),worker_id=NULL,claimed_at=NULL,lease_until=NULL WHERE sid=? AND did=? AND state IN ('PENDING','CLAIMED','RUNNING')",now,session,draft);
            execute(db,"UPDATE attempt SET state='CANCELLED',reason='DISCARDED',retryable=0 WHERE sid=? AND did=? AND state IN ('QUEUED','RUNNING')",session,draft);
            cleanupDraftRows(db,session,draft);
            execute(db,"UPDATE draft SET state='DISCARDED',cp=cp+1 WHERE sid=? AND did=? AND state='ACTIVE' AND cv=? AND cp=?",session,draft,cv,row.cp);
                return new Result(200,operationResult(operation,null,base));
            }
            String save=id(); boolean finished="ENDED".equals(text(row.position.path("presentation"),"phase"));
            var pending=query(db,"SELECT kind,dedup_key,state FROM outbox WHERE sid=? AND did=? AND kind IN ('EVALUATE','ADVANCE') AND state IN ('PENDING','CLAIMED','RUNNING')",r->new String[]{r.getString(1),r.getString(2),r.getString(3)},session,draft);
            if(pending!=null){
                execute(db,"UPDATE outbox SET state='CANCELLED',finished_at=max(created_at,?),worker_id=NULL,claimed_at=NULL,lease_until=NULL WHERE sid=? AND did=? AND kind=? AND dedup_key=? AND state=?",now,session,draft,pending[0],pending[1],pending[2]);
                if("EVALUATE".equals(pending[0]))execute(db,"UPDATE attempt SET state='CANCELLED',reason='SAVE_CANCELLED',retryable=1 WHERE sid=? AND did=? AND state IN ('QUEUED','RUNNING')",session,draft);
            }
            execute(db,"INSERT INTO savepoint_record VALUES(?,?,?,?,?)",session,save,draft,now,finished?1:0);
            execute(db,"INSERT INTO summary_task(audience,sid,save_id,state,file_ref) SELECT CASE WHEN s.mode='INTERVIEW' AND p.finished=0 THEN 'PROGRESS' ELSE 'FULL' END,?,?,'PENDING',NULL FROM session s JOIN savepoint_record p ON p.sid=s.sid AND p.save_id=? WHERE s.sid=?",session,save,save,session);
            execute(db,"INSERT INTO op_receipt VALUES(?,?,?,'SAVE',?,?,NULL,NULL,?,?)",session,key,draft,hash,cv,save,now);
            execute(db,"UPDATE draft SET state='SAVED',cp=cp+1 WHERE sid=? AND did=? AND state='ACTIVE' AND cv=? AND cp=?",session,draft,cv,row.cp);
            execute(db,"UPDATE session SET head_save_id=? WHERE sid=?",save,session);
            execute(db,"INSERT INTO outbox(sid,event_id,did,kind,dedup_key,body_ref,created_at,max_attempts) VALUES(?,?,?,'SUMMARY',?,?,?,3)",session,id(),draft,save,save,now);
            return new Result(200,operationResult(operation,save,base));
        });
        if ("SAVE".equals(operation)) SUMMARIES.execute(this::drainSummaries);
        return closed;
    }

    @Override public Object operationReceipt(String project,String session,String draft,String operation,String key,Long sourceCp){
        return read(db->{authorize(db,project,session); var row=query(db,"SELECT kind,did,digest,result_save_id,source_cp,result_cp,cv FROM op_receipt WHERE sid=? AND op_key=?",r->new Object[]{r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getObject(5),r.getObject(6),r.getLong(7)},session,key);
            if(row==null)return Map.of("receiptStatus","NOT_FOUND"); if(!draft.equals(row[1])||!operation.equals(row[0]))throw conflict();
            if(sourceCp!=null && !sourceCp.equals(row[4]))return Map.of("receiptStatus","NOT_FOUND");
            var data=new LinkedHashMap<String,Object>(); data.put("receiptStatus","ACCEPTED");
            Object result="SAVE".equals(operation)?operationResult("SAVE",(String)row[3],null):"DISCARD".equals(operation)?operationResult("DISCARD",null,baseFromReceipt(db,session,draft)):restoreReceiptValue(db,session,draft,baseFromReceipt(db,session,draft),((Number)row[6]).longValue(),((Number)row[5]).longValue());
            data.put("result",result); return data; });
    }

    @Override public Result restore(String project,String session,String draft,long cv,String base,long cp,String key){
        var hash=digest(project,session,draft,cv,base,cp);
        return write((db,now)->{authorize(db,project,session); var old=query(db,"SELECT digest,result_cp FROM op_receipt WHERE sid=? AND op_key=? AND kind='RESTORE'",r->{if(!hash.equals(r.getString(1)))throw conflict();return r.getLong(2);},session,key); if(old!=null)return new Result(200,restoreResult(db,session,draft,base,cv,old));
            var row=active(db,project,session); if(!row.draft.equals(draft)||row.cv!=cv||row.cp!=cp||!java.util.Objects.equals(row.base,base))throw stale();
            var previous=query(db,"SELECT source_cp FROM op_receipt WHERE sid=? AND did=? AND kind='RESTORE' ORDER BY committed_at DESC LIMIT 1",r->(Long)r.getObject(1),session,draft);
            long resultCp=cp+1; if(previous!=null&&previous==cp)throw stale();
            var restored=row.position.deepCopy();
            if(execute(db,"UPDATE draft SET cp=cp+1,position_json=? WHERE sid=? AND did=? AND state='ACTIVE' AND cv=? AND cp=?",restored.toString(),session,draft,cv,cp)!=1)throw stale();
            execute(db,"INSERT INTO op_receipt VALUES(?,?,?,'RESTORE',?,?,?, ?,NULL,?)",session,key,draft,hash,cv,cp,resultCp,now);
            return new Result(200,restoreResult(db,session,draft,base,cv,resultCp)); });
    }

    @Override public Result continueSession(String project,String session,String base,String key){
        var hash=digest(project,session,base); return write((db,now)->{authorize(db,project,session); var old=query(db,"SELECT digest,did FROM continue_receipt WHERE sid=? AND op_key=?",r->{if(!hash.equals(r.getString(1)))throw conflict();return r.getString(2);},session,key); if(old!=null)return new Result(200,continueResult(session,base,old));
            var head=query(db,"SELECT head_save_id FROM session WHERE sid=?",r->r.getString(1),session); if(!base.equals(head))throw stale();
            if (query(db, "SELECT 1 FROM draft WHERE sid=? AND state='ACTIVE'", r -> r.getInt(1), session) != null) throw stale();
            var point=query(db,"SELECT p.did,p.finished,d.position_json,d.elapsed_ms FROM savepoint_record p JOIN draft d USING(sid,did) WHERE p.sid=? AND p.save_id=? AND d.state='SAVED'",r->new Object[]{r.getString(1),r.getBoolean(2),r.getString(3),r.getLong(4)},session,base);
            if(point==null||Boolean.TRUE.equals(point[1]))throw stale(); String did=id(); ObjectNode position=(ObjectNode)JSON.readTree((String)point[2]);
            execute(db,"INSERT INTO draft VALUES(?,?,?,'ACTIVE',0,0,?,?)",session,did,base,point[3],position.toString());
            execute(db,"INSERT INTO continue_receipt VALUES(?,?,?,?,?,?)",session,key,hash,base,did,now);
            return new Result(201,continueResult(session,base,did)); });
    }

    @Override public Object history(String project,String cursor) {
        return read(db -> {
            var items=new java.util.ArrayList<Map<String,Object>>();
            if (cursor!=null && !cursor.matches("[0-9]{1,9}")) throw reject(400,"INVALID_CURSOR","EDIT");
            int offset=cursor==null ? 0 : Integer.parseInt(cursor);
            String next=null;
            try(var stmt=prepare(db,"""
                    SELECT s.sid,s.mode,s.topic,s.head_save_id,d.did,p.committed_at,p.finished,
                           (SELECT max(a.accepted_at) FROM answer a WHERE a.sid=s.sid) AS answered_at
                    FROM session s
                    LEFT JOIN draft d ON d.sid=s.sid AND d.state='ACTIVE'
                    LEFT JOIN savepoint_record p ON p.sid=s.sid AND p.save_id=s.head_save_id
                    WHERE s.project_id=? ORDER BY p.committed_at DESC,s.sid LIMIT 51 OFFSET ?
                    """,project,offset);var rs=stmt.executeQuery()) {
                while(rs.next()) {
                    if (items.size()==50) { next=Integer.toString(offset+50); break; }
                    String save=rs.getString(4);
                    String status=rs.getString(5)!=null?"RECOVERABLE":save==null?"CHECK_RECEIPT":rs.getBoolean(7)?"FINISHED":"SAVED_INCOMPLETE";
                    var item=new LinkedHashMap<String,Object>();
                    item.put("sessionId",rs.getString(1));item.put("mode",rs.getString(2));item.put("topic",rs.getString(3));
                    item.put("headSavepointId",save);item.put("activeDraftId",rs.getString(5));item.put("status",status);item.put("savedAtMs",rs.getObject(6));
                    item.put("answeredAtMs",rs.getObject(8));items.add(item);
                }
            }
            var page=new LinkedHashMap<String,Object>();page.put("items",items);page.put("nextCursor",next);return page;
        });
    }

    @Override public Object savepoint(String project,String session,String savepoint){var view=read(db->{authorize(db,project,session);var row=query(db,"SELECT s.mode,p.finished,p.did,coalesce(t.audience,'PROGRESS'),t.state FROM savepoint_record p JOIN session s USING(sid) LEFT JOIN summary_task t ON t.sid=p.sid AND t.save_id=p.save_id WHERE p.sid=? AND p.save_id=?",r->new Object[]{r.getString(1),r.getBoolean(2),r.getString(3),r.getString(4),r.getString(5)},session,savepoint);if(row==null)throw reject(404,"RESOURCE_NOT_FOUND","STOP"); var qs=new java.util.ArrayList<Map<String,Object>>();
        try (var stmt = prepare(db, """
                WITH RECURSIVE layers(did) AS (
                    SELECT ? UNION ALL SELECT p.did FROM layers l JOIN draft d ON d.sid=? AND d.did=l.did
                    JOIN savepoint_record p ON p.sid=d.sid AND p.save_id=d.base_save_id
                )
                SELECT q.qid,q.prompt,a.confirmed_text,a.duration_ms,a.aid,q.ordinal
                FROM question q JOIN layers l ON l.did=q.did
                JOIN check_item i ON i.sid=q.sid AND i.item_id=q.item_id
                LEFT JOIN answer a ON a.sid=q.sid AND a.qid=q.qid AND a.did IN (SELECT did FROM layers)
                WHERE q.sid=? ORDER BY i.rowid,q.ordinal
                """, row[2],session,session); var rs=stmt.executeQuery()) {
            while (rs.next()) {
                var q = new LinkedHashMap<String,Object>();
                q.put("questionId",rs.getString(1));
                q.put("questionText",rs.getString(2));
                q.put("confirmedText",rs.getString(3));
                q.put("answerDurationMs",rs.getObject(4));
                q.put("followUpIndex",rs.getInt(6));
                if ("FULL".equals(row[3]) && rs.getString(5) != null) {
                    var eid = adoptedEvaluation(db,session,(String)row[2],rs.getString(5));
                    boolean pending = eid != null && !Boolean.TRUE.equals(row[1]) && "FOLLOW_UP".equals(progression(db,session,eid).decision());
                    q.put("feedback",eid == null ? null : feedback(db,session,eid,pending));
                }
                qs.add(q);
            }
        }
        var result=new LinkedHashMap<String,Object>();result.put("sessionId",session);result.put("savepointId",savepoint);result.put("mode",row[0]);result.put("finished",row[1]);result.put("audience",row[3]);result.put("questions",qs);
        if (row[4]==null) result.put("progressOnly",true);
        String summaryRef=query(db,"SELECT file_ref FROM summary_task WHERE sid=? AND save_id=?",r->r.getString(1),session,savepoint);
        int version=summaryVersion(summaryRef);
        String markdown;
        try { markdown=readSummary(session,savepoint,summaryRef); }
        catch(IOException error) { markdown=null; }
        result.put("summaryVersion",version);result.put("summaryMarkdown",markdown);return result;});
        if (view.get("summaryMarkdown") != null) view.put("outputStatus",ProjectOutputs.sync(database,project,session,savepoint));
        return view;
    }

    @Override
    public synchronized Result updateSummary(String project, String session, String savepoint, long version,
                                             String action, String markdown, String key) {
        String owner = project + "/" + session;
        String hash = digest(savepoint, version, action, markdown);
        var task = read(db -> {
            authorize(db, project, session);
            var previous = receipt(db, "summary.update", owner, key, hash);
            if (previous != null) return new SummaryChange(new Result(200, previous), null, null);
            return query(db, """
                    SELECT t.audience,t.state,t.file_ref,p.did FROM summary_task t JOIN savepoint_record p USING(sid,save_id)
                    WHERE t.sid=? AND t.save_id=?
                    """, row -> {
                if (summaryVersion(row.getString(3)) != version) throw stale();
                var data = Map.of("taskId", savepoint, "savepointId", savepoint, "audience", row.getString(1));
                return new SummaryChange(new Result(202, data), row.getString(2), row.getString(4));
            }, session, savepoint);
        });
        if (task == null) throw reject(404, "RESOURCE_NOT_FOUND", "STOP");
        if (task.result.status() == 200) return summaryOutput(task.result,project,session,savepoint);
        boolean editing = "EDIT".equals(action);
        if (!editing && !"RETRY".equals(action)) throw reject(400, "INVALID_ARGUMENT", "STOP");
        String newReference = editing ? publishSummaryFile(session, savepoint, Math.toIntExact(version + 1), markdown) : null;
        write((db, now) -> {
            if (editing) {
                execute(db, "UPDATE summary_task SET file_ref=?,state='SUCCEEDED' WHERE sid=? AND save_id=?",
                        newReference, session, savepoint);
                execute(db, """
                        UPDATE outbox SET state='CANCELLED',finished_at=max(created_at,?)
                        WHERE sid=? AND kind='SUMMARY' AND body_ref=? AND state='PENDING'
                        """, now, session, savepoint);
            } else if ("FAILED".equals(task.state)) {
                execute(db, "UPDATE summary_task SET state='PENDING' WHERE sid=? AND save_id=?", session, savepoint);
                execute(db, """
                        INSERT INTO outbox(sid,event_id,did,kind,dedup_key,body_ref,created_at,max_attempts)
                        VALUES(?,?,?,'SUMMARY',?,?,?,1)
                        """, session, id(), task.draft, id(), savepoint, now);
            }
            saveReceipt(db, "summary.update", owner, key, hash, task.result.data());
            return null;
        });
        if (!editing && "FAILED".equals(task.state)) SUMMARIES.execute(this::drainSummaries);
        return editing ? summaryOutput(task.result,project,session,savepoint) : task.result;
    }

    private Result summaryOutput(Result result,String project,String session,String savepoint) {
        var payload=JSON.valueToTree(result.data()).asObject();
        payload.put("outputStatus",ProjectOutputs.sync(database,project,session,savepoint));
        return new Result(result.status(),payload);
    }

    private record SummaryChange(Result result, String state, String draft) {}
    private record SummaryJob(String session, String savepoint, String audience, String event, String project) {}

    private synchronized void drainSummaries() {
        var jobs = read(db -> {
            var pending = new java.util.ArrayList<SummaryJob>();
            try (var stmt = db.prepareStatement("""
                    SELECT t.sid,t.save_id,t.audience,o.event_id,s.project_id FROM summary_task t
                    JOIN session s USING(sid)
                    JOIN outbox o ON o.sid=t.sid AND o.body_ref=t.save_id AND o.kind='SUMMARY'
                    WHERE t.state='PENDING' AND o.state='PENDING'
                    ORDER BY o.created_at,o.event_id
                    """); var rows = stmt.executeQuery()) {
                while (rows.next()) pending.add(new SummaryJob(rows.getString(1), rows.getString(2),
                        rows.getString(3), rows.getString(4), rows.getString(5)));
            }
            return pending;
        });
        for (var job : jobs) {
            String reference;
            try {
                Path marker = workspace.resolve("summary-fail-once");
                if (fixture && Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) && Files.deleteIfExists(marker)) {
                    throw new IOException("Synthetic summary write failure");
                }
                reference = publishSummaryFile(job.session, job.savepoint, 1,
                        generateSummary(job.session, job.savepoint, job.audience));
            } catch (IOException | SQLException | RuntimeException error) {
                reference = null;
            }
            String published = reference;
            write((db, now) -> {
                if (execute(db, """
                        UPDATE outbox SET state='CLAIMED',attempt_count=attempt_count+1,claim_version=claim_version+1,
                            worker_id='summary',claimed_at=max(created_at,?),lease_until=max(created_at,?)+60000
                        WHERE sid=? AND event_id=? AND state='PENDING'
                        """, now, now, job.session, job.event) == 0) return null;
                execute(db, "UPDATE outbox SET state='RUNNING' WHERE sid=? AND event_id=?", job.session, job.event);
                execute(db, """
                        UPDATE outbox SET state=?,worker_id=NULL,claimed_at=NULL,lease_until=NULL,
                            finished_at=max(created_at,?),last_error_code=? WHERE sid=? AND event_id=?
                        """, published == null ? "FAILED" : "SUCCEEDED", now,
                        published == null ? "SUMMARY_WRITE_FAILED" : null, job.session, job.event);
                execute(db, "UPDATE summary_task SET state=?,file_ref=? WHERE sid=? AND save_id=? AND state='PENDING'",
                        published == null ? "FAILED" : "SUCCEEDED", published, job.session, job.savepoint);
                return null;
            });
            if (published!=null) ProjectOutputs.sync(database,job.project,job.session,job.savepoint);
        }
    }

    private static final java.util.regex.Pattern SUMMARY_NAME = java.util.regex.Pattern.compile(
            "[0-9a-f-]{36}-[0-9a-f-]{36}-v([1-9][0-9]{0,8})-([a-f0-9]{64})\\.md");

    private static int summaryVersion(String reference) {
        if (reference == null) return 0;
        var match = SUMMARY_NAME.matcher(reference);
        return match.matches() ? Integer.parseInt(match.group(1)) : 0;
    }

    private String publishSummaryFile(String session, String savepoint, int version, String markdown) {
        byte[] bytes = markdown.getBytes(StandardCharsets.UTF_8);
        String reference = session + "-" + savepoint + "-v" + version + "-" + ImportFiles.sha(bytes) + ".md";
        try {
            Files.createDirectories(summaries);
            Path path = summaryPath(session, savepoint, reference);
            if (path == null) throw new IOException("Unsafe summary path");
            if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                    && java.util.Arrays.equals(bytes, Files.readAllBytes(path))) return reference;
            Path temporary = Files.createTempFile(path.getParent(), "summary-", ".tmp");
            try {
                Files.write(temporary, bytes);
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(temporary);
            }
            return reference;
        } catch (IOException error) {
            throw new IllegalStateException("SUMMARY_WRITE_FAILED", error);
        }
    }

    private Path summaryPath(String session, String savepoint, String reference) throws IOException {
        if (summaryVersion(reference) == 0 || !reference.startsWith(session + "-" + savepoint + "-v")
                || !Files.isDirectory(summaries, LinkOption.NOFOLLOW_LINKS)) return null;
        Path root = summaries.toRealPath();
        if (!root.equals(workspace.toRealPath().resolve("summaries"))) return null;
        Path path = root.resolve(reference);
        return Files.isSymbolicLink(path) ? null : path;
    }

    private String readSummary(String session, String savepoint, String reference) throws IOException {
        Path path = summaryPath(session, savepoint, reference);
        if (path == null || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 512_000) return null;
        var match = SUMMARY_NAME.matcher(reference);
        if (!match.matches()) return null;
        byte[] bytes = Files.readAllBytes(path);
        return ImportFiles.sha(bytes).equals(match.group(2)) ? new String(bytes, StandardCharsets.UTF_8) : null;
    }

    static String metrics(Connection db,String sid,String save) throws SQLException {
        try (var stmt=prepare(db,"""
                WITH RECURSIVE layers(did,depth) AS (
                    SELECT did,0 FROM savepoint_record WHERE sid=? AND save_id=?
                    UNION ALL
                    SELECT sp.did,l.depth+1 FROM layers l JOIN draft d ON d.sid=? AND d.did=l.did
                    JOIN savepoint_record sp ON sp.sid=d.sid AND sp.save_id=d.base_save_id
                ), items AS (
                    SELECT i.* FROM check_item i JOIN layers USING(did) WHERE i.sid=?
                ), questions AS (
                    SELECT q.* FROM question q JOIN layers USING(did) WHERE q.sid=?
                ), answers AS (
                    SELECT a.*,json_extract(i.payload_json,'$.assistance') mode,
                        (SELECT x.eid FROM adoption x JOIN layers lx USING(did)
                         WHERE x.sid=a.sid AND x.aid=a.aid ORDER BY lx.depth LIMIT 1) chosen
                    FROM answer a JOIN layers USING(did)
                    LEFT JOIN interaction i ON i.sid=a.sid AND i.event_key='answer:'||a.aid WHERE a.sid=?
                ), points AS (
                    SELECT r.item_id,r.point_id,max(f.independent=1 AND f.judgement='COVERED') covered,
                           max(f.judgement='UNCERTAIN') uncertain,count(f.eid) evidence
                    FROM items JOIN rubric r USING(sid,item_id)
                    LEFT JOIN finding f ON f.sid=r.sid AND f.item_id=r.item_id AND f.point_id=r.point_id
                        AND f.eid IN (SELECT chosen FROM answers)
                    GROUP BY r.item_id,r.point_id
                )
                SELECT (SELECT elapsed_ms FROM draft JOIN layers USING(did) WHERE sid=? AND depth=0),
                    (SELECT count(*) FROM questions WHERE ordinal>0),
                    (SELECT count(*) FROM answers WHERE mode='INDEPENDENT'),
                    (SELECT count(*) FROM answers WHERE mode='ASSISTED'),
                    (SELECT count(*) FROM answers WHERE mode IS NULL OR mode NOT IN ('INDEPENDENT','ASSISTED')),
                    (SELECT count(*) FROM items WHERE (SELECT p.mastery FROM progress p JOIN layers USING(did)
                        WHERE p.sid=items.sid AND p.item_id=items.item_id ORDER BY depth LIMIT 1)='PASSED'),
                    (SELECT count(*) FROM items),sum(covered),count(*),sum(uncertain OR evidence=0)
                FROM points
                """,sid,save,sid,sid,sid,sid,sid); var rows=stmt.executeQuery()) {
            rows.next();
            String unknown="无法可靠计算";
            String modes=rows.getInt(5)>0?unknown:rows.getInt(3)+" 次独立，"+rows.getInt(4)+" 次辅助";
            String coverage=rows.getInt(9)==0 || rows.getInt(10)>0?unknown:rows.getInt(8)+"/"+rows.getInt(9);
            String progress=rows.getInt(7)==0?unknown:rows.getInt(6)+"/"+rows.getInt(7);
            return "## 本轮复盘\n\n- 本轮用时 "+(rows.getObject(1)==null?unknown:rows.getLong(1)+" 毫秒")
                    +"\n- 追问 "+rows.getInt(2)+" 次\n- 作答方式 "+modes+"\n- 独立覆盖率 "+coverage
                    +"\n- 清单进度 "+progress+"\n\n";
        }
    }

    private String generateSummary(String sid,String save,String audience) throws SQLException {
        var lines=new StringBuilder("# 检验总结\n\n");
        try (var db = database.connect(); var stmt = prepare(db, """
                WITH RECURSIVE layers(did,depth) AS (
                    SELECT did,0 FROM savepoint_record WHERE sid=? AND save_id=?
                    UNION ALL
                    SELECT sp.did,l.depth+1 FROM layers l JOIN draft d ON d.sid=? AND d.did=l.did
                    JOIN savepoint_record sp ON sp.sid=d.sid AND sp.save_id=d.base_save_id
                )
                SELECT q.prompt,a.confirmed_text,a.duration_ms,
                       (SELECT x.eid FROM adoption x JOIN layers lx ON lx.did=x.did
                        WHERE x.sid=q.sid AND x.aid=a.aid ORDER BY lx.depth LIMIT 1),q.ordinal,
                       (SELECT finished FROM savepoint_record WHERE sid=q.sid AND save_id=?)
                FROM question q JOIN layers l ON l.did=q.did
                JOIN check_item i ON i.sid=q.sid AND i.item_id=q.item_id
                LEFT JOIN answer a ON a.sid=q.sid AND a.qid=q.qid AND a.did IN (SELECT did FROM layers)
                WHERE q.sid=? ORDER BY i.rowid,q.ordinal
                """,sid,save,sid,save,sid); var rows=stmt.executeQuery()){
            if ("FULL".equals(audience)) lines.append(metrics(db,sid,save));
            int count=0;while(rows.next()){
                if (rows.getInt(5) == 0) lines.append("## ").append(++count).append("、");
                else lines.append("### 追问 ").append(rows.getInt(5)).append(" · ");
                lines.append(rows.getString(1)).append("\n\n");
                if(rows.getString(2)==null) lines.append("未作答。\n\n");
                else { lines.append("**我的回答：** ").append(rows.getString(2)).append("\n\n"); lines.append("**用时：** ").append(rows.getLong(3)).append(" 毫秒。\n\n"); }
                if ("FULL".equals(audience) && rows.getString(4) != null) {
                    var help = query(db, """
                            SELECT json_extract(i.payload_json,'$.assistance') FROM evaluation e
                            JOIN interaction i ON i.sid=e.sid AND i.event_key='answer:' || e.aid
                            WHERE e.sid=? AND e.eid=?
                            """,r -> r.getString(1),sid,rows.getString(4));
                    lines.append("**作答方式：** ").append("ASSISTED".equals(help) ? "辅助作答"
                            : "UNRESOLVED".equals(help) ? "展示状态待核对" : "独立作答").append("\n\n");
                    if (!rows.getBoolean(6) && "FOLLOW_UP".equals(progression(db,sid,rows.getString(4)).decision())) {
                        lines.append("本题安排了追问，完成后可查看详细评价。\n\n");
                        continue;
                    }
                    try (var details = prepare(db, "SELECT judgement,reason FROM finding WHERE sid=? AND eid=? ORDER BY rowid",
                            sid, rows.getString(4)); var finding = details.executeQuery()) {
                        while (finding.next()) {
                            String label = switch (finding.getString(1)) {
                                case "COVERED" -> "要点已覆盖";
                                case "INCOMPLETE" -> "回答不完整";
                                case "INCORRECT" -> "存在关键错误";
                                default -> "无法可靠判断";
                            };
                            lines.append("**").append(label).append("**　").append(finding.getString(2)).append("\n\n");
                        }
                    }
                }
            }
        }
        if ("PROGRESS".equals(audience)) lines.append("此总结仅记录进度，不包含评价结论。\n");
        return lines.toString();
    }

    private static Map<String,Object> operationResult(String operation,String save,String base){if("SAVE".equals(operation))return Map.of("operation","SAVE","savepointId",save,"summaryTaskId",save);var value=new LinkedHashMap<String,Object>();value.put("operation","DISCARD");value.put("baseSavepointId",base);return value;}
    private static Map<String,Object> continueResult(String session,String base,String draft){return Map.of("sessionId",session,"baseSavepointId",base,"draftId",draft,"initialContentVersion",0,"initialCheckpointVersion",0);}
    private static Map<String,Object> restoreResult(Connection db,String session,String draft,String base,long cv,long cp)throws SQLException{var m=new LinkedHashMap<String,Object>();m.put("sessionId",session);m.put("draftId",draft);m.put("contentVersion",cv);m.put("checkpointVersion",cp);m.put("baseSavepointId",base);return m;}
    private static String baseFromReceipt(Connection db,String session,String draft)throws SQLException{return query(db,"SELECT base_save_id FROM draft WHERE sid=? AND did=?",r->r.getString(1),session,draft);}
    private static Map<String,Object> restoreReceiptValue(Connection db,String session,String draft,String base,long cv,long cp)throws SQLException{return restoreResult(db,session,draft,base,cv,cp);}
    private static String adoptedEvaluation(Connection db, String session, String draft, String answer) throws SQLException {
        return query(db, """
                WITH RECURSIVE layers(did,depth) AS (
                    SELECT ?,0 UNION ALL SELECT p.did,l.depth+1 FROM layers l
                    JOIN draft d ON d.sid=? AND d.did=l.did
                    JOIN savepoint_record p ON p.sid=d.sid AND p.save_id=d.base_save_id
                )
                SELECT a.eid FROM adoption a JOIN layers l ON l.did=a.did
                JOIN evaluation e ON e.sid=a.sid AND e.eid=a.eid AND e.aid=a.aid
                LEFT JOIN attempt t ON t.sid=e.sid AND t.aid=e.aid AND t.tid=e.tid
                WHERE a.sid=? AND a.aid=? AND (e.reviewed_eid IS NOT NULL OR t.state='COMPLETED') ORDER BY l.depth LIMIT 1
                """,r -> r.getString(1),draft,session,session,answer);
    }

    private record Progression(String decision, int ordinal, String mainPrompt) {}

    private static Progression progression(Connection db, String session, String eid) throws SQLException {
        var plan = query(db, """
                SELECT e.conclusion,q.ordinal,a.confirmed_text,m.prompt
                FROM evaluation e JOIN answer a USING(sid,aid) JOIN question q USING(sid,qid)
                JOIN question m ON m.sid=q.sid AND m.item_id=q.item_id AND m.ordinal=0
                WHERE e.sid=? AND e.eid=?
                """, r -> {
            int ordinal = r.getInt(2);
            String decision = switch (r.getString(1)) {
                case "COMPLETE" -> "PASSED";
                case "INCOMPLETE", "INCORRECT", "ASSISTED", "UNRESOLVED" -> ordinal < 2 && !FixtureCheck.declines(r.getString(3))
                        ? "FOLLOW_UP" : "NEEDS_REVIEW";
                case "UNCERTAIN" -> "UNCONFIRMED";
                default -> throw stale();
            };
            return new Progression(decision, ordinal, r.getString(4));
        },session,eid);
        if (plan == null) throw stale();
        return plan;
    }

    private static Map<String,Object> feedback(Connection db, String session, String eid, boolean pending) throws SQLException {
        var findings = new java.util.ArrayList<Map<String,Object>>();
        try (var stmt = prepare(db, """
                SELECT f.judgement,r.requirement,f.reason,
                       CASE WHEN json_valid(c.source_snapshot) THEN json_extract(c.source_snapshot,'$.quote') END,
                       CASE WHEN e.quote=substr(a.confirmed_text,e.start_offset+1,e.end_offset-e.start_offset)
                                 AND e.quote=f.answer_quote THEN e.quote END,
                       coalesce(json_extract(i.payload_json,'$.assistance'),'INDEPENDENT')
                FROM finding f JOIN rubric r USING(sid,item_id,point_id)
                LEFT JOIN citation c ON c.sid=f.sid AND c.eid=f.eid AND c.point_id=f.point_id AND c.seq=0
                LEFT JOIN answer_evidence e ON e.sid=f.sid AND e.eid=f.eid AND e.point_id=f.point_id
                LEFT JOIN answer a ON a.sid=e.sid AND a.aid=e.aid AND a.qid=e.qid
                LEFT JOIN interaction i ON i.sid=e.sid AND i.item_id=e.item_id AND i.seq=e.interaction_seq
                WHERE f.sid=? AND f.eid=? ORDER BY r.rowid
                """, session, eid); var rs = stmt.executeQuery()) {
            while (rs.next()) {
                var finding = new LinkedHashMap<String,Object>();
                finding.put("status", rs.getString(1));
                finding.put("assistance", rs.getString(6));
                if (pending) {
                    finding.put("detail", switch (rs.getString(1)) {
                        case "COVERED" -> "回答正确。请在追问中不看提示，独立说明一次。";
                        case "INCORRECT" -> "请重新判断地址空间的关系，再用自己的话说明。";
                        default -> "还需要说明地址空间之间的关系。";
                    });
                    findings.add(finding);
                    continue;
                }
                finding.put("title", rs.getString(2));
                finding.put("detail", rs.getString(3));
                if (rs.getString(4) != null) finding.put("sourceQuote", rs.getString(4));
                if (rs.getString(5) != null) finding.put("answerQuote", rs.getString(5));
                findings.add(finding);
            }
        }
        return Map.of("summary", "逐要点评价已完成", "findings", findings);
    }

    private static ObjectNode restorePosition(Connection db,String sid,String did,String base,ObjectNode current)throws SQLException{return current.deepCopy();}
    private static void copyBaseRows(Connection db,String sid,String source,String target,ObjectNode position)throws SQLException{}

    private static void cleanupDraftRows(Connection db,String sid,String did)throws SQLException{
        // Only this draft owns the versions being removed. Earlier savepoints remain immutable.
        execute(db,"UPDATE retry_receipt SET tid=NULL,digest=NULL WHERE sid=? AND did=?",sid,did);
        execute(db,"UPDATE answer_receipt SET aid=NULL,initial_tid=NULL,digest=NULL WHERE sid=? AND did=?",sid,did);
        for(var table:List.of("advancement","progress","adoption"))
            execute(db,"DELETE FROM "+table+" WHERE sid=? AND did=?",sid,did);
        for(var table:List.of("citation","finding"))
            execute(db,"DELETE FROM "+table+" WHERE sid=? AND eid IN (SELECT eid FROM evaluation WHERE sid=? AND did=?)",sid,sid,did);
        for(var table:List.of("evaluation","attempt","answer","interaction"))
            execute(db,"DELETE FROM "+table+" WHERE sid=? AND did=?",sid,did);
        execute(db,"DELETE FROM question_source WHERE sid=? AND qid IN (SELECT qid FROM question WHERE sid=? AND did=?)",sid,sid,did);
        execute(db,"DELETE FROM question WHERE sid=? AND did=?",sid,did);
        execute(db,"DELETE FROM rubric WHERE sid=? AND item_id IN (SELECT item_id FROM check_item WHERE sid=? AND did=?)",sid,sid,did);
        execute(db,"DELETE FROM check_item WHERE sid=? AND did=?",sid,did);
    }

    private void evaluate(String sid,String did,String aid,String tid,String previous) {
        try {
            write((db,now)->{ execute(db,"UPDATE outbox SET state='CLAIMED',attempt_count=1,claim_version=1,worker_id='fixture',claimed_at=?,lease_until=? WHERE sid=? AND dedup_key=? AND state='PENDING'",now,now+60_000,sid,tid); execute(db,"UPDATE outbox SET state='RUNNING' WHERE sid=? AND dedup_key=? AND state='CLAIMED'",sid,tid); execute(db,"UPDATE attempt SET state='RUNNING' WHERE sid=? AND did=? AND aid=? AND tid=? AND state='QUEUED'",sid,did,aid,tid); return null; });
            var pause=workspace.resolve("evaluation-publication-pause");
            boolean paused=fixture && java.nio.file.Files.exists(pause,java.nio.file.LinkOption.NOFOLLOW_LINKS);
            while(paused && java.nio.file.Files.exists(pause,java.nio.file.LinkOption.NOFOLLOW_LINKS)) Thread.sleep(50);
            try { publish(sid,did,aid,tid,previous); } finally { if(paused) java.nio.file.Files.writeString(workspace.resolve("evaluation-publication-attempted"),"attempted"); }
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        catch (Exception ignored) { failEvaluation(sid,did,aid,tid,"CANDIDATE_INVALID"); }
    }

    private String assess(Connection db,String sid,String did,String aid,String tid,String prior,String reason) throws SQLException {
            var answer=query(db,"SELECT qid,confirmed_text FROM answer WHERE sid=? AND aid=?",r->new String[]{r.getString(1),r.getString(2)},sid,aid);
            var task = query(db, "SELECT item_id,prompt FROM question WHERE sid=? AND qid=?",
                    r -> new String[]{r.getString(1), r.getString(2)}, sid, answer[0]);
            var question = task[0];
            var rubrics=new java.util.ArrayList<String[]>();
            try(var stmt=prepare(db,"WITH RECURSIVE layers(did,depth) AS (SELECT ?,0 UNION ALL SELECT p.did,l.depth+1 FROM layers l JOIN draft d ON d.sid=? AND d.did=l.did JOIN savepoint_record p ON p.sid=d.sid AND p.save_id=d.base_save_id) SELECT r.point_id,r.requirement FROM rubric r JOIN check_item c ON c.sid=r.sid AND c.item_id=r.item_id JOIN layers l ON l.did=c.did WHERE r.sid=? AND c.item_id=? ORDER BY l.depth DESC",did,sid,sid,question);var rs=stmt.executeQuery()){while(rs.next())rubrics.add(new String[]{rs.getString(1),rs.getString(2)});}
            if(rubrics.isEmpty()) { failInTransaction(db,sid,did,aid,tid,"MISSING_RUBRIC"); return null; }
            boolean failOnce=tid!=null && fixture && "1".equals(System.getenv("KNOWRIFT_DEV_EVALUATION_FAULTS")) && query(db,"SELECT previous_tid FROM attempt WHERE sid=? AND tid=?",r->r.getString(1),sid,tid)==null
                    && java.nio.file.Files.exists(workspace.resolve("evaluate-fail-once"),java.nio.file.LinkOption.NOFOLLOW_LINKS);
            if(failOnce){
                try{java.nio.file.Files.deleteIfExists(workspace.resolve("evaluate-fail-once"));}
                catch(IOException e){throw new IllegalStateException(e);}
                failInTransaction(db,sid,did,aid,tid,"CANDIDATE_INVALID"); return null;
            }
            var source=query(db,"WITH RECURSIVE layers(did,depth) AS (SELECT ?,0 UNION ALL SELECT p.did,l.depth+1 FROM layers l JOIN draft d ON d.sid=? AND d.did=l.did JOIN savepoint_record p ON p.sid=d.sid AND p.save_id=d.base_save_id) SELECT s.revision_id,s.fragment_id FROM question_source s JOIN layers l ON l.did=(SELECT did FROM question WHERE sid=s.sid AND qid=s.qid) WHERE s.sid=? AND s.qid=? ORDER BY l.depth LIMIT 1",r->new String[]{r.getString(1),r.getString(2)},did,sid,sid,answer[0]);
            if(source==null || source[0]==null || source[1]==null){failInTransaction(db,sid,did,aid,tid,"SOURCE_UNAVAILABLE");return null;}
            var seq=query(db,"WITH RECURSIVE layers(did,depth) AS (SELECT ?,0 UNION ALL SELECT p.did,l.depth+1 FROM layers l JOIN draft d ON d.sid=? AND d.did=l.did JOIN savepoint_record p ON p.sid=d.sid AND p.save_id=d.base_save_id) SELECT i.seq FROM interaction i JOIN layers l ON l.did=i.did WHERE i.sid=? AND i.item_id=? AND i.qid=? AND i.kind='ANSWER' AND json_extract(i.payload_json,'$.answerId')=? ORDER BY l.depth DESC,i.seq DESC LIMIT 1",r->r.getLong(1),did,sid,sid,question,answer[0],aid);
            if(seq==null){failInTransaction(db,sid,did,aid,tid,"ANSWER_SOURCE_UNAVAILABLE");return null;}
            String assistance = query(db, """
                    SELECT coalesce(json_extract(payload_json,'$.assistance'),'INDEPENDENT')
                    FROM interaction WHERE sid=? AND item_id=? AND seq=? AND kind='ANSWER'
                    """, r -> r.getString(1),sid,question,seq);
            int independent = "INDEPENDENT".equals(assistance) ? 1 : 0;
            String markdown;
            try (var stmt = prepare(db, """
                    SELECT t.byte_count,t.source_hash FROM session s
                    JOIN material_import_task t USING(project_id)
                    JOIN material_fragment f USING(project_id,revision_id)
                    JOIN material_revision r USING(project_id,revision_id)
                    WHERE s.sid=? AND t.revision_id=? AND f.fragment_id=? AND t.state='SUCCEEDED'
                      AND r.source_version=t.source_hash AND r.state='READY' AND r.fragment_count=1
                    """, sid, source[0], source[1]); var rs = stmt.executeQuery()) {
                if (!rs.next()) throw new IOException("Missing source revision");
                markdown = ImportFiles.decode(files.readManaged(source[0], rs.getInt(1), rs.getString(2)));
            } catch (IOException missing) {
                failInTransaction(db, sid, did, aid, tid, "SOURCE_UNAVAILABLE");
                return null;
            }
            var candidates=new java.util.ArrayList<Map<String,Object>>();
            for(var rubric:rubrics){
                try {
                    var verified = localCheck.evaluate(markdown, task[1], rubric[1], answer[1]);
                    var evidence = verified.answer();
                    String judgement = switch (verified.status()) {
                        case "SUPPORTED" -> "COVERED";
                        case "INCOMPLETE", "INCORRECT", "UNCERTAIN" -> verified.status();
                        default -> throw new IllegalArgumentException("Unknown judgement");
                    };
                    candidates.add(Map.of("point", rubric[0], "quote", evidence.quote(),
                            "judgement", judgement,
                            "detail", verified.detail(),
                            "sourceQuote", verified.source().quote(),
                            "start", evidence.start(), "end", evidence.end()));
                } catch (IllegalArgumentException invalid) {
                    failInTransaction(db, sid, did, aid, tid, "CANDIDATE_INVALID");
                    return null;
                }
            }
            var eid=id();
            if(tid!=null) execute(db,"UPDATE attempt SET state='COMPLETED',retryable=0,reason=NULL WHERE sid=? AND did=? AND aid=? AND tid=? AND state='RUNNING'",sid,did,aid,tid);
            var judgements = candidates.stream().map(c -> c.get("judgement")).toList();
            String conclusion = judgements.contains("INCORRECT") ? "INCORRECT"
                    : judgements.contains("UNCERTAIN") ? "UNCERTAIN"
                    : judgements.contains("INCOMPLETE") ? "INCOMPLETE"
                    : independent == 1 ? "COMPLETE" : assistance;
            execute(db,"INSERT INTO evaluation(sid,eid,aid,did,tid,reviewed_eid,review_reason,conclusion,gap_reason) VALUES(?,?,?,?,?,?,?,?,?)",
                    sid,eid,aid,did,tid,prior,reason,conclusion,"UNCERTAIN".equals(conclusion) ? "LOCAL_RULE_UNMATCHED" : null);
            for(var candidate:candidates){
                String point=(String)candidate.get("point"), quote=(String)candidate.get("quote"); int start=(int)candidate.get("start"), end=(int)candidate.get("end");
                execute(db,"INSERT INTO finding(sid,eid,point_id,item_id,judgement,answer_quote,independent,reason) VALUES(?,?,?,?,?,?,?,?)",
                        sid,eid,point,question,candidate.get("judgement"),quote,independent,candidate.get("detail"));
                int startCp=answer[1].codePointCount(0,start), endCp=answer[1].codePointCount(0,end);
                execute(db,"INSERT INTO answer_evidence(sid,eid,point_id,item_id,aid,qid,interaction_seq,start_offset,end_offset,quote,independent,verification_reason) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",sid,eid,point,question,aid,answer[0],seq,startCp,endCp,quote,independent,"合成夹具逐字符核对回答原文");
                execute(db,"INSERT INTO citation(sid,eid,point_id,seq,source_snapshot) VALUES(?,?,?,?,?)",
                        sid,eid,point,0,JSON.writeValueAsString(Map.of("revisionId",source[0],
                                "fragmentId",source[1],"quote",candidate.get("sourceQuote"))));
            }
            execute(db,"INSERT INTO adoption VALUES(?,?,?,?) ON CONFLICT(sid,did,aid) DO UPDATE SET eid=excluded.eid",sid,did,aid,eid);
            return eid;
    }

    @Override
    public Result review(String project,String sid,String did,long cv,String aid,String prior,String reason,String key) {
        if(!fixture || reason.isBlank() || reason.length()>300) throw reject(400,"INVALID_REQUEST","EDIT");
        return write((db,now)->{
            authorize(db,project,sid);
            var hash=digest(project,sid,did,cv,aid,prior,reason);
            var owner=project+"/"+sid+"/"+did;
            var replay=receipt(db,"check.review",owner,key,hash);
            if(replay!=null) return new Result(200,replay);
            var row=active(db,project,sid);
            if(!did.equals(row.draft) || cv!=row.cv || !prior.equals(adoptedEvaluation(db,sid,did,aid))) throw stale();
            var eid=assess(db,sid,did,aid,null,prior,reason);
            if(eid==null) throw reject(409,"REVIEW_FAILED","REFRESH_STATE");
            var item=query(db,"SELECT item_id FROM advancement WHERE sid=? AND aid=?",r->r.getString(1),sid,aid);
            if(item!=null) {
                var decision=progression(db,sid,eid).decision();
                execute(db,"""
                    WITH RECURSIVE layers(did,depth) AS (
                        SELECT ?,0 UNION ALL SELECT p.did,l.depth+1 FROM layers l JOIN draft d ON d.sid=? AND d.did=l.did
                        JOIN savepoint_record p ON p.sid=d.sid AND p.save_id=d.base_save_id
                    )
                    INSERT INTO progress(sid,did,item_id,mastery,followups,elapsed_ms)
                    SELECT p.sid,?,p.item_id,?,p.followups,p.elapsed_ms FROM progress p JOIN layers USING(did)
                    WHERE p.sid=? AND p.item_id=? AND ?=(SELECT a.aid FROM advancement a JOIN question q USING(sid,qid)
                        WHERE a.sid=p.sid AND a.item_id=p.item_id AND a.did IN (SELECT did FROM layers)
                        ORDER BY q.ordinal DESC LIMIT 1)
                    ORDER BY depth LIMIT 1
                    ON CONFLICT(sid,did,item_id) DO UPDATE SET mastery=excluded.mastery
                    """,did,sid,did,"FOLLOW_UP".equals(decision)?"IN_PROGRESS":decision,sid,item,aid);
            }
            if(aid.equals(row.position.path("answerId").asString(""))) row.position.put("adoptedEvaluationId",eid);
            execute(db,"UPDATE draft SET cv=cv+1,cp=cp+1,position_json=? WHERE sid=? AND did=? AND state='ACTIVE'",
                    JSON.writeValueAsString(row.position),sid,did);
            var data=Map.of("answerId",aid,"previousEvaluationId",prior,"adoptedEvaluationId",eid,"contentVersion",cv+1);
            saveReceipt(db,"check.review",owner,key,hash,data);
            return new Result(201,data);
        });
    }

    private void publish(String sid,String did,String aid,String tid,String previous) {
        write((db,now)->{
            var attempt=query(db,"SELECT state,deadline_tick FROM attempt WHERE sid=? AND did=? AND aid=? AND tid=? AND previous_tid IS ?",r->new Object[]{r.getString(1),r.getLong(2)},sid,did,aid,tid,previous);
            if(attempt==null || !"RUNNING".equals(attempt[0])) return null;
            if(((long)attempt[1])<=KernelClock.INSTANCE.GetTickCount64()){
                execute(db,"UPDATE attempt SET state='TIMED_OUT',reason='DEADLINE_EXCEEDED',retryable=1 WHERE sid=? AND did=? AND aid=? AND tid=? AND state='RUNNING'",sid,did,aid,tid);
                execute(db,"UPDATE outbox SET state='FAILED',last_error_code='DEADLINE_EXCEEDED',worker_id=NULL,claimed_at=NULL,lease_until=NULL,finished_at=? WHERE sid=? AND dedup_key=? AND state='RUNNING'",now,sid,tid);
                return null;
            }
            var eid=assess(db,sid,did,aid,tid,null,null);
            if(eid==null) return null;
            execute(db,"UPDATE outbox SET state='SUCCEEDED',worker_id=NULL,claimed_at=NULL,lease_until=NULL,finished_at=? WHERE sid=? AND dedup_key=? AND state='RUNNING'",now,sid,tid);
            execute(db,"UPDATE draft SET cv=cv+1,cp=cp+1,position_json=json_set(position_json,'$.adoptedEvaluationId',?) WHERE sid=? AND did=? AND state='ACTIVE' AND json_extract(position_json,'$.answerId')=?",eid,sid,did,aid);
            return null;
        });
    }

    private void failEvaluation(String sid,String did,String aid,String tid,String reason){ try{write((db,now)->{failInTransaction(db,sid,did,aid,tid,reason);return null;});}catch(Exception ignored){} }
    private static void failInTransaction(Connection db,String sid,String did,String aid,String tid,String reason)throws SQLException{
        execute(db,"UPDATE attempt SET state='FAILED',reason=?,retryable=1 WHERE sid=? AND did=? AND aid=? AND tid=? AND state IN ('RUNNING','QUEUED')",reason,sid,did,aid,tid);
        execute(db,"UPDATE outbox SET state='FAILED',last_error_code=?,worker_id=NULL,claimed_at=NULL,lease_until=NULL,finished_at=(SELECT created_at+1 FROM outbox WHERE sid=? AND dedup_key=?) WHERE sid=? AND dedup_key=? AND state IN ('PENDING','RUNNING','CLAIMED')",reason,sid,tid,sid,tid);
    }
    private static Map<String,Object> currentAttempt(Connection db,String sid,String aid)throws SQLException {
        return query(db,"SELECT tid,state,retryable,reason FROM attempt WHERE sid=? AND aid=? AND NOT EXISTS(SELECT 1 FROM attempt n WHERE n.sid=attempt.sid AND n.aid=attempt.aid AND n.previous_tid=attempt.tid) ORDER BY rowid DESC LIMIT 1",r->{var m=new LinkedHashMap<String,Object>();m.put("attemptId",r.getString(1));m.put("answerId",aid);m.put("state",r.getString(2));m.put("retryable",r.getBoolean(3));if(r.getString(4)!=null)m.put("reason",r.getString(4));return m;},sid,aid);
    }
    private static Map<String,Object> retryPayload(String sid,String aid,String prev,String tid,long cv){return Map.of("receiptStatus","ACCEPTED","answerId",aid,"previousAttemptId",prev,"attemptId",tid,"status","ACCEPTED","contentVersion",cv,"contentVersionAtAcceptance",cv);}
    private static Result retryAccepted(Connection db,String sid,String aid,String prev,String tid,long cv)throws SQLException{return new Result(200,retryPayload(sid,aid,prev,tid,cv));}

    private interface KernelClock extends com.sun.jna.win32.StdCallLibrary {
        KernelClock INSTANCE = com.sun.jna.Native.load("kernel32", KernelClock.class);
        long GetTickCount64();
    }

    @Override
    public Result submit(String key, Answer command) {
        var id = command.identity();
        // Records give this UTF-8 JSON digest fixed field names, types and order. Only TEXT is supported.
        var hash = digest(command, "TEXT", null, false, false);
        try {
            var outcome = database.write((db, now) -> {
                var replay = existing(db, id, key, hash);
                if (replay != null) return replay;
                var row = matching(db, id, "ANSWERING");
                var input = row.position.withObject("input");
                var shown = row.position.withObject("presentation");
                var version = query(db, "SELECT snapshot_version FROM question WHERE sid=? AND qid=?",
                        r -> r.getLong(1), id.session(), id.question());
                if (version == null || version != command.snapshotVersion()
                        || !"TEXT".equals(text(input, "kind")) || !"TEXT".equals(text(shown, "channel"))
                        || !command.segment().equals(text(input, "segmentId"))
                        || input.path("inputVersion").asLong() != command.inputVersion()
                        || !command.confirmedText().equals(text(input, "text"))
                        || query(db, """
                                SELECT 1 FROM presentation_receipt WHERE sid=? AND did=? AND presentation_id=?
                                AND visible_qid=? AND event='TEXT_VISIBLE'
                                """, r -> true, id.session(), id.draft(), id.presentation(), id.question()) == null) throw stale();
                long tick = KernelClock.INSTANCE.GetTickCount64();
                long previous = shown.path("elapsedMs").asLong();
                if (command.submittedAt() > tick || command.deadline() < command.submittedAt()
                        || command.deadline() - command.submittedAt() > 60_000
                        || command.duration() < previous || command.duration() > command.submittedAt()
                        || command.duration() - previous > 1350) throw reject(400, "INVALID_ARGUMENT", "EDIT");
                boolean expired = command.deadline() <= tick;
                var answer = id();
                var attempt = id();
                execute(db, """
                        INSERT INTO answer(sid,aid,qid,did,input_version,input_mode,keep_audio,keep_transcript,
                            confirmed_text,duration_ms,accepted_at) VALUES(?,?,?,?,?,'TEXT',0,0,?,?,?)
                        """, id.session(), answer, id.question(), row.draft, command.inputVersion(),
                        command.confirmedText(), command.duration(), now);
                execute(db, """
                        INSERT INTO attempt(sid,tid,aid,did,state,reason,retryable,start_tick,deadline_tick)
                        VALUES(?,?,?,?,?,?,?,?,?)
                        """, row.session, attempt, answer, row.draft, "QUEUED", null, 0, command.submittedAt(), command.deadline());
                // The frozen schema only permits attempts to start in QUEUED. Transition before committing.
                if (expired && execute(db, """
                        UPDATE attempt SET state='TIMED_OUT',reason='DEADLINE_EXCEEDED',retryable=1
                        WHERE sid=? AND did=? AND tid=? AND state='QUEUED'
                        """, row.session, row.draft, attempt) != 1) throw stale();
                execute(db, "INSERT INTO answer_receipt VALUES(?,?,?,?,?,?,?)",
                        row.session, key, row.draft, answer, attempt, hash, row.cv + 1);
                var item = query(db, "SELECT item_id FROM question WHERE sid=? AND qid=?", r -> r.getString(1), row.session, id.question());
                long interactionSeq = query(db, "SELECT coalesce(max(seq),0)+1 FROM interaction WHERE sid=? AND item_id=?",
                        r -> r.getLong(1), row.session, item);
                var hint = row.position.path("hint");
                String assistance = switch (hint.path("state").stringValue("")) {
                    case "SHOWN" -> "ASSISTED";
                    case "UNRESOLVED" -> "UNRESOLVED";
                    default -> "INDEPENDENT";
                };
                var event = JSON.createObjectNode().put("answerId",answer).put("assistance",assistance);
                if (hint.has("hintId")) event.put("hintId",text(hint,"hintId"));
                execute(db, "INSERT INTO interaction VALUES(?,?,?,?,?,?,'ANSWER',?,?)", row.session, item, interactionSeq,
                        id.question(), row.draft, "answer:" + answer, now, event.toString());
                if (!expired) execute(db, """
                        INSERT INTO outbox(sid,event_id,did,kind,dedup_key,body_ref,created_at,max_attempts)
                        VALUES(?,?,?,'EVALUATE',?,?,?,1)
                        """, row.session, id(), row.draft, attempt, attempt, now);
                checkpoint("before-checkpoint");
                shown.put("phase", "REVIEWING").putNull("channel").put("elapsedMs", command.duration());
                input.put("kind", "ACCEPTED").remove("text");
                row.position.put("answerId", answer).put("attemptId", attempt)
                        .put("status", expired ? "INCOMPLETE" : "ACCEPTED").put("contentVersion", row.cv + 1);
                var elapsed = Math.addExact(row.elapsed, command.duration() - previous);
                if (execute(db, """
                        UPDATE draft SET cv=cv+1, cp=cp+1, position_json=?, elapsed_ms=?
                        WHERE sid=? AND did=? AND state='ACTIVE' AND cv=? AND cp=? AND base_save_id IS ? AND elapsed_ms<=?
                        """, row.position.toString(), elapsed, row.session, row.draft, row.cv, row.cp, row.base, elapsed) != 1)
                    throw stale();
                checkpoint("before-commit");
                return new Result(201, accepted(row.session, row.draft, id.question(), answer, attempt, row.cv + 1));
            });
            if (outcome.status() == 201) {
                checkpoint("after-commit");
                var accepted = JSON.valueToTree(outcome.data());
                EVALUATIONS.submit(() -> evaluate(accepted.path("sessionId").asText(), accepted.path("draftId").asText(),
                        accepted.path("answerId").asText(), accepted.path("initialAttemptId").asText(), null));
            }
            return outcome;
        } catch (SQLException error) {
            if (error instanceof org.sqlite.SQLiteException sqlite
                    && (sqlite.getResultCode() == org.sqlite.SQLiteErrorCode.SQLITE_CONSTRAINT_UNIQUE
                    || sqlite.getResultCode() == org.sqlite.SQLiteErrorCode.SQLITE_CONSTRAINT_PRIMARYKEY)) {
                // database.write has rolled back and closed its connection. Resolve only in a new snapshot.
                var result = read(db -> existing(db, id, key, hash));
                if (result != null) return result;
                throw reject(503, "RECEIPT_UNRESOLVED", "WAIT");
            }
            throw new IllegalStateException(error);
        }
    }

    // One-shot fault injection for isolated desktop acceptance only, never driven by HTTP.
    private void checkpoint(String stage) {
        if (!fixture || !"1".equals(System.getenv("KNOWRIFT_DEV_ANSWER_FAULTS"))) return;
        var marker = java.nio.file.Path.of(System.getenv("KNOWRIFT_DEV_WORKSPACE"), "answer-stop-" + stage);
        try {
            if (java.nio.file.Files.isRegularFile(marker, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    && java.nio.file.Files.deleteIfExists(marker)) Runtime.getRuntime().halt(83);
        } catch (IOException error) {
            throw new IllegalStateException(error);
        }
    }

    private static Map<String, Object> accepted(String sid, String did, String qid, String aid, String tid, long cv) {
        return Map.of("receiptStatus", "ACCEPTED", "sessionId", sid, "draftId", did, "questionId", qid,
                "answerId", aid, "initialAttemptId", tid, "contentVersionAtAcceptance", cv);
    }

    private static Result existing(Connection db, Identity id, String key, String hash) throws SQLException {
        authorize(db, id.project(), id.session());
        var state = query(db, "SELECT state FROM draft WHERE sid=? AND did=?", r -> r.getString(1), id.session(), id.draft());
        if (state == null) throw stale();
        if ("DISCARDED".equals(state)) throw closed();
        var replay = query(db, """
                SELECT r.did,r.digest,r.aid,r.initial_tid,r.accepted_cv,a.qid
                FROM answer_receipt r LEFT JOIN answer a ON r.sid=a.sid AND r.aid=a.aid
                WHERE r.sid=? AND r.submit_key=?
                """, r -> {
            if (r.getString(2) == null) throw closed();
            if (!hash.equals(r.getString(2))) throw conflict();
            return new Result(200, accepted(id.session(), r.getString(1), r.getString(6),
                    r.getString(3), r.getString(4), r.getLong(5)));
        }, id.session(), key);
        if (replay != null) return replay;
        if (!"ACTIVE".equals(state)) throw closed();
        if (query(db, "SELECT 1 FROM answer WHERE sid=? AND qid=? AND did=?", r -> true, id.session(), id.question(),id.draft()) != null)
            throw reject(409, "ANSWER_EXISTS", "REFRESH_STATE");
        return null;
    }

    private static Rejected closed() { return reject(409, "DRAFT_CLOSED", "STOP"); }

    @Override
    public Object resolve(String project, String session, String key) {
        return read(db -> {
            authorize(db, project, session);
            var result = query(db, """
                    SELECT r.did,r.aid,r.initial_tid,r.accepted_cv,a.qid,d.cv,d.cp,t.tid,t.state,t.retryable,t.reason
                    FROM answer_receipt r JOIN draft d USING(sid,did)
                    LEFT JOIN answer a ON a.sid=r.sid AND a.aid=r.aid
                    LEFT JOIN attempt t ON t.sid=r.sid AND t.aid=r.aid
                    WHERE r.sid=? AND r.submit_key=? AND NOT EXISTS
                        (SELECT 1 FROM attempt n WHERE n.sid=t.sid AND n.aid=t.aid AND n.previous_tid=t.tid)
                    """, r -> {
                if (r.getString(2) == null) throw closed();
                var data = new LinkedHashMap<>(accepted(session, r.getString(1), r.getString(5), r.getString(2),
                        r.getString(3), r.getLong(4)));
                var attempt = new LinkedHashMap<String, Object>(Map.of("attemptId", r.getString(8), "state", r.getString(9),
                        "retryable", r.getBoolean(10)));
                if (r.getString(11) != null) attempt.put("reason", r.getString(11));
                data.put("contentVersion", r.getLong(6));
                data.put("checkpointVersion", r.getLong(7));
                data.put("currentAttempt", attempt);
                data.put("adoptedEvaluationId", null);
                data.put("progressionPending", false);
                return data;
            }, session, key);
            return result == null ? Map.of("receiptStatus", "NOT_FOUND") : result;
        });
    }

    private static void merge(Connection db, Row row, long elapsed) throws SQLException {
        int changed = execute(db, """
                UPDATE draft SET cp=cp+1, position_json=?, elapsed_ms=?
                WHERE sid=? AND did=? AND state='ACTIVE' AND cv=? AND cp=? AND base_save_id IS ? AND elapsed_ms<=?
                """, row.position.toString(), elapsed, row.session, row.draft, row.cv, row.cp, row.base, elapsed);
        if (changed != 1) throw stale();
    }

    private static Row matching(Connection db, Identity id, String phase) throws SQLException {
        var row = active(db, id.project(), id.session());
        var p = row.position.path("presentation");
        if (row.cv != id.version() || !row.draft.equals(id.draft()) || !phase.equals(text(p, "phase"))
                || !id.presentation().equals(text(p, "presentationId")) || !id.question().equals(text(p, "visibleQuestionId"))
                || !id.question().equals(text(row.position, "questionId"))) throw stale();
        return row;
    }

    private static void authorize(Connection db, String project, String sid) throws SQLException {
        var owner = query(db, "SELECT project_id FROM session WHERE sid=?", r -> r.getString(1), sid);
        if (owner == null || !owner.equals(project)) throw reject(404, "RESOURCE_NOT_FOUND", "STOP");
    }

    private static Row active(Connection db, String project, String sid) throws SQLException {
        authorize(db, project, sid);
        var row = query(db, "SELECT did,cv,cp,elapsed_ms,base_save_id,position_json FROM draft WHERE sid=? AND state='ACTIVE'",
                r -> new Row(sid, r.getString(1), r.getLong(2), r.getLong(3), r.getLong(4), r.getString(5),
                        (ObjectNode) JSON.readTree(r.getString(6))), sid);
        if (row == null) throw reject(404, "RESOURCE_NOT_FOUND", "STOP");
        return row;
    }

    private static Map<String, Object> snapshot(Row row) {
        var result = new LinkedHashMap<String, Object>(Map.of("sessionId", row.session, "draftId", row.draft,
                "contentVersion", row.cv, "checkpointVersion", row.cp, "mode", "DAILY", "questionSnapshotVersion", 1,
                "questionId", text(row.position, "questionId"), "status", row.position.path("status").stringValue("ACTIVE"), "progressionPending", false,
                "presentation", row.position.path("presentation")));
        result.put("baseSavepointId", row.base);
        result.put("answerId", row.position.path("answerId").stringValue(null));
        result.put("attemptId", row.position.path("attemptId").stringValue(null));
        return result;
    }

    private static Map<String, Object> presentationResult(String key, String presentation, String event, long cp) {
        return Map.of("idempotencyKey", key, "presentationId", presentation, "event", event, "checkpointVersion", cp);
    }

    static JsonNode receipt(Connection db, String operation, String owner, String key, String hash) throws SQLException {
        return query(db, "SELECT request_hash,response_json FROM material_command_receipt WHERE operation=? AND project_key=? AND operation_key=?",
                r -> {
                    if (!hash.equals(r.getString(1))) throw conflict();
                    return JSON.readTree(r.getString(2));
                }, operation, owner, key);
    }

    static void saveReceipt(Connection db, String operation, String owner, String key, String hash, Object response) throws SQLException {
        execute(db, "INSERT INTO material_command_receipt VALUES(?,?,?,?,?)",
                operation, owner, key, hash, JSON.writeValueAsString(response));
    }

    private interface Read<T> { T get(Connection db) throws SQLException; }
    private interface Column<T> { T get(ResultSet row) throws SQLException; }
    private <T> T read(Read<T> work) {
        try (var db = database.connect()) {
            db.setAutoCommit(false);
            return work.get(db);
        } catch (SQLException error) {
            throw new IllegalStateException(error);
        }
    }
    private <T> T write(WorkspaceDatabase.Work<T> work) {
        try {
            return database.write(work);
        } catch (SQLException error) {
            throw new IllegalStateException(error);
        }
    }
    private static java.sql.PreparedStatement prepare(Connection db, String sql, Object... args) throws SQLException {
        var stmt = db.prepareStatement(sql);
        try {
            for (int i = 0; i < args.length; i++) stmt.setObject(i + 1, args[i]);
            return stmt;
        } catch (SQLException error) {
            stmt.close();
            throw error;
        }
    }
    private static int execute(Connection db, String sql, Object... args) throws SQLException {
        try (var stmt = prepare(db, sql, args)) { return stmt.executeUpdate(); }
    }
    private static <T> T query(Connection db, String sql, Column<T> column, Object... args) throws SQLException {
        try (var stmt = prepare(db, sql, args); var result = stmt.executeQuery()) {
            return result.next() ? column.get(result) : null;
        }
    }
    private static String digest(Object... arguments) { return ImportFiles.sha(JSON.writeValueAsBytes(arguments)); }
    private static String id() { return UUID.randomUUID().toString(); }
    private static String text(JsonNode node, String field) { return node.path(field).stringValue(""); }
    private static Rejected reject(int status, String code, String action) { return new Rejected(status, code, action); }
    private static Rejected fixtureUnavailable() { return reject(409, "SOURCE_FIXTURE_UNAVAILABLE", "EDIT"); }
    private static Rejected stale() { return reject(409, "STALE_VERSION", "REFRESH_STATE"); }
    private static Rejected conflict() { return reject(409, "CONTENT_CONFLICT", "EDIT"); }
}

