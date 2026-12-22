package app.knowrift.adapter.workspace;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import static app.knowrift.adapter.workspace.WorkspaceMaterials.*;

/** The desktop pipe only schedules and reads tasks. Model requests run on a separate worker. */
final class PreparationTasks {
    private static final String OP="practice.preparationTask";
    private static final JsonMapper JSON=new JsonMapper();
    private final WorkspaceDatabase db;
    private final LivePractice practice;
    private final ConfigCheck config;
    private final Map<Key,Control> active=new ConcurrentHashMap<>();
    private volatile ObjectNode unsavedFailure;
    private final java.util.concurrent.ExecutorService worker=Executors.newSingleThreadExecutor(r -> {
        var thread=new Thread(r,"knowrift-preparation");
        thread.setDaemon(true);
        return thread;
    });

    @FunctionalInterface interface ConfigCheck { boolean current(long version) throws SQLException; }
    private record Key(String project,String scope) {}
    private static final class Control {
        volatile boolean pause;
        volatile ObjectNode status;
        boolean claimed;
        Control(ObjectNode status) { this.status=status; }
    }

    PreparationTasks(WorkspaceDatabase db,LivePractice practice,ConfigCheck config) {
        this.db=db;
        this.practice=practice;
        this.config=config;
    }

    boolean active(String project,String scope) { return active.containsKey(new Key(project,scope)); }

    synchronized Map<String,Object> start(JsonNode frame) throws SQLException {
        var key=key(frame);
        if (!frame.path("confirmed").asBoolean(false) || text(frame,"credential").isBlank())
            return Map.of("code","INVALID_SETTINGS_REQUEST");
        var existing=active.get(key);
        if (existing!=null) return Map.of("task",view(existing));
        try (var c=db.connect()) {
            if (!PracticeInsights.current(c,key.project(),key.scope())) return Map.of("code","PREPARATION_SCOPE_CHANGED");
        }
        var status=JSON.createObjectNode().put("projectId",key.project()).put("scopeRef",key.scope())
                .put("state","queued").put("updatedAt",System.currentTimeMillis());
        var control=new Control(status);
        save(key,status);
        if (unsavedFailure!=null && key.equals(key(unsavedFailure))) unsavedFailure=null;
        active.put(key,control);
        var request=(ObjectNode)frame.deepCopy();
        worker.execute(()->run(key,control,request));
        return Map.of("task",view(control));
    }

    Map<String,Object> pause(JsonNode frame) throws SQLException {
        var key=key(frame);
        var control=active.get(key);
        if (control==null) return Map.of();
        synchronized (control) {
            if (!control.claimed) {
                publish(key,control,"paused",null,null);
                control.pause=true;
                active.remove(key,control);
            } else control.pause=true;
            return Map.of("task",view(control));
        }
    }

    Map<String,Object> list() throws SQLException {
        var items=new ArrayList<JsonNode>();
        active.values().forEach(control -> items.add(view(control)));
        var failure=unsavedFailure;
        if (failure!=null && !active.containsKey(key(failure))) items.add(failure);
        try (var c=db.connect();var sql=query(c,"""
                SELECT project_key,operation_key,response_json FROM material_command_receipt
                WHERE operation=? ORDER BY json_extract(response_json,'$.updatedAt') DESC LIMIT 30
                """,OP);var rows=sql.executeQuery()) {
            while (rows.next()) {
                var key=new Key(rows.getString(1),rows.getString(2));
                if (items.stream().anyMatch(task->key.equals(key(task)))) continue;
                var task=JSON.readTree(rows.getString(3)).asObject();
                if ("queued".equals(text(task,"state")) || "running".equals(text(task,"state"))) task.put("state","paused");
                items.add(task);
            }
        }
        items.sort(java.util.Comparator.comparingLong((JsonNode t)->t.path("updatedAt").asLong()).reversed());
        return Map.of("items",items.stream().limit(40).toList());
    }

    private void run(Key key,Control control,ObjectNode request) {
        try {
            synchronized (control) {
                if (control.pause) return;
                control.claimed=true;
            }
            var step=request.deepCopy().put("action","preview").put("index",-1);
            Map<String,Object> state=practice.run(step);
            while (true) {
                if (state.get("code") instanceof String code) { publish(key,control,"failed",null,diagnostic(code,state)); return; }
                JsonNode progress=JSON.valueToTree(state.get("preparation"));
                if (progress.path("complete").asBoolean() || Boolean.TRUE.equals(state.get("noQuestions"))) {
                    publish(key,control,"complete",progress,null);
                    return;
                }
                if (!progress.isObject()) {
                    publish(key,control,"failed",null,diagnostic("PREPARATION_UNAVAILABLE",Map.of()));
                    return;
                }
                publish(key,control,control.pause ? "paused" : "running",progress,null);
                if (control.pause) {
                    if (!"paused".equals(text(control.status,"state"))) publish(key,control,"paused",progress,null);
                    return;
                }
                if (!config.current(request.path("configVersion").asLong())) {
                    publish(key,control,"failed",null,diagnostic("STALE_CONFIG",Map.of()));
                    return;
                }
                try (var c=db.connect()) {
                    if (!PracticeInsights.current(c,key.project(),key.scope())) {
                        publish(key,control,"failed",null,diagnostic("PREPARATION_SCOPE_CHANGED",Map.of()));
                        return;
                    }
                }
                if (control.pause) { publish(key,control,"paused",progress,null); return; }
                step.put("action","prepare-step").put("index",((Number)state.get("index")).intValue())
                        .put("digest",String.valueOf(state.get("digest")))
                        .put("requestId",UUID.randomUUID().toString().replace("-",""));
                state=practice.run(step);
                JsonNode next=JSON.valueToTree(state.get("preparation"));
                if (!state.containsKey("code") && next.isObject() && !next.path("complete").asBoolean()
                        && count(next)<=count(progress)) {
                    publish(key,control,"failed",null,diagnostic("PREPARATION_NOT_ADVANCED",Map.of()));
                    return;
                }
            }
        } catch (SQLException | RuntimeException failure) {
            var details=new LinkedHashMap<String,Object>(PracticeDiagnostic.location(failure));
            if (failure instanceof SQLException sql) details.put("databaseCode",sql.getErrorCode());
            var error=diagnostic(failure instanceof SQLException ? "LOCAL_DATABASE_ERROR" : "UNEXPECTED_ERROR",
                    Map.of("diagnostic",details));
            try { publish(key,control,"failed",null,error); }
            catch (SQLException cannotSave) {
                // Keep a readable failure in memory until restart if task status could not be written.
                unsavedFailure=control.status.deepCopy().put("state","failed").set("error",JSON.valueToTree(error));
            }
        } finally {
            request.remove("credential");
            active.remove(key,control);
        }
    }

    private static int count(JsonNode progress) {
        return progress.path("contextsDone").asInt()+progress.path("passagesDone").asInt();
    }

    private static Map<String,Object> diagnostic(String code,Map<String,Object> result) {
        var details=JSON.valueToTree(result.get("diagnostic"));
        var error=details.isObject() ? details.asObject() : JSON.createObjectNode();
        if (!error.has("reason")) error.put("reason",code);
        return Map.of("code",code,"diagnostic",error);
    }

    private void publish(Key key,Control control,String state,JsonNode progress,Map<String,Object> error) throws SQLException {
        var status=control.status.deepCopy().put("state",state).put("updatedAt",System.currentTimeMillis());
        if (progress!=null && progress.isObject()) status.set("progress",progress);
        if (error!=null) status.set("error",JSON.valueToTree(error));
        save(key,status);
        control.status=status;
    }

    private void save(Key key,ObjectNode status) throws SQLException {
        String payload=status.toString();
        db.write((c,now)->{
            update(c,"""
                    INSERT INTO material_command_receipt(operation,project_key,operation_key,request_hash,response_json)
                    VALUES(?,?,?,?,?) ON CONFLICT(operation,project_key,operation_key)
                    DO UPDATE SET request_hash=excluded.request_hash,response_json=excluded.response_json
                    """,OP,key.project(),key.scope(),ImportFiles.sha(payload.getBytes(StandardCharsets.UTF_8)),payload);
            return null;
        });
    }

    private static ObjectNode view(Control control) {
        var result=control.status.deepCopy();
        if (control.pause && ("queued".equals(text(result,"state")) || "running".equals(text(result,"state"))))
            result.put("state","pausing");
        return result;
    }
    private static Key key(JsonNode frame) { return new Key(text(frame,"projectId"),text(frame,"scopeRef")); }
    private static String text(JsonNode frame,String key) { return frame.path(key).stringValue(""); }
}
