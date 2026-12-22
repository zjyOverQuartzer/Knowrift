package app.knowrift.transport;

import app.knowrift.materials.api.Materials;
import app.knowrift.session.api.Checks;
import app.knowrift.materials.api.Projects;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

public final class CoreServer implements AutoCloseable {
    private static final Pattern REQUEST_ID = Pattern.compile("[A-Za-z0-9_-]{1,80}");
    private final JsonMapper json = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private final Materials materials;
    private final Checks checks;
    private final HttpServer server;
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(16, 16, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(32), new ThreadPoolExecutor.AbortPolicy());
    private final Semaphore subscriptions = new Semaphore(8);
    private final Projects projects;
    private final String instance;
    private final byte[] bearer;
    private final SessionReader sessions;
    private final EventStreams streams;
    private final Map<String, String> cursors = new LinkedHashMap<>();
    private interface KernelTick extends com.sun.jna.win32.StdCallLibrary {
        KernelTick INSTANCE = com.sun.jna.Native.load("kernel32", KernelTick.class);
        long GetTickCount64();
    }

    @FunctionalInterface
    interface SessionReader {
        Object read(EventStreams.Scope scope);
    }

    public static CoreServer start(Projects projects, String instance, String token) throws IOException {
        // M0-02 has no production command that creates a session.
        return new CoreServer(projects, instance, token, scope -> null, Clock.systemUTC(), 1024, 4 * 1024 * 1024);
    }

    public static CoreServer start(Projects projects, Materials materials, String instance, String token) throws IOException {
        return start(projects, materials, null, instance, token);
    }

    public static CoreServer start(Projects projects, Materials materials, Checks checks, String instance, String token)
            throws IOException {
        return new CoreServer(projects, materials, checks, instance, token,
                scope -> checks == null ? null : checks.read(scope.projectId(), scope.sessionId()),
                Clock.systemUTC(), 1024, 4 * 1024 * 1024);
    }

    CoreServer(Projects projects, String instance, String token, SessionReader sessions,
               Clock clock, int countLimit, int byteLimit) throws IOException {
        this(projects, null, null, instance, token, sessions, clock, countLimit, byteLimit);
    }

    private CoreServer(Projects projects, Materials materials, Checks checks, String instance, String token, SessionReader sessions,
                       Clock clock, int countLimit, int byteLimit) throws IOException {
        this.projects = projects;
        this.materials = materials;
        this.checks = checks;
        this.instance = instance;
        this.bearer = ("Bearer " + token).getBytes(StandardCharsets.US_ASCII);
        this.sessions = sessions;
        this.streams = new EventStreams(instance, clock, countLimit, byteLimit);
        server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 32);
        server.setExecutor(executor);
        server.createContext("/", this::handle);
        server.start();
    }

    public int port() { return server.getAddress().getPort(); }

    EventStreams events() { return streams; }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            var header = single(exchange, "X-Request-Id");
            var validId = REQUEST_ID.matcher(header).matches();
            var request = validId ? header : UUID.randomUUID().toString();
            try {
                var auth = single(exchange, "Authorization");
                if (!instance.equals(single(exchange, "X-Core-Instance-Id"))
                        || !MessageDigest.isEqual(bearer, auth.getBytes(StandardCharsets.UTF_8))) {
                    throw new Problem(401, "INSTANCE_EXPIRED", "RECONNECT");
                }
                var path = exchange.getRequestURI().getRawPath();
                if (!path.startsWith("/v1/")) throw missing();
                if ("POST".equals(exchange.getRequestMethod()) && materials != null) {
                    var body = body(exchange);
                    var bodyRequest = body.path("requestId").stringValue("");
                    if (!REQUEST_ID.matcher(bodyRequest).matches()) throw invalid();
                    request = bodyRequest;
                    if (exchange.getRequestURI().getRawQuery() != null) throw invalid();
                    if (checks != null && path.startsWith("/v1/answers/") && path.endsWith("/retry")) {
                        var result = retryEvaluation(path, body);
                        reply(exchange, request, result.data(), null, result.status());
                        return;
                    }
                    if (checks != null && (path.equals("/v1/sessions") || path.startsWith("/v1/sessions/"))) {
                        var result = writeChecks(path, body);
                        reply(exchange, request, result.data(), null, result.status());
                        return;
                    }
                    var result = writeMaterials(path, body);
                    reply(exchange, request, result.data(), null, result.status());
                    return;
                }
                if (!validId && !(checks != null && path.startsWith("/v1/answers/") && path.contains("/retry-receipts/"))) throw invalid();
                if (!"GET".equals(exchange.getRequestMethod())) throw missing();
                var query = query(exchange.getRequestURI().getRawQuery());
                if (path.equals("/v1/projects")) {
                    only(query, "cursor");
                    reply(exchange, request, projects(query.get("cursor")), null);
                } else if (checks != null && path.startsWith("/v1/projects/") && path.endsWith("/history")) {
                    var parts=path.split("/",-1); if(parts.length!=5||!"history".equals(parts[4]))throw missing(); only(query,"cursor"); reply(exchange,request,checks.history(identifier(decode(parts[3])),query.get("cursor")),null);
                } else if (materials != null
                        && (path.startsWith("/v1/projects/") || path.startsWith("/v1/tasks/"))) {
                    reply(exchange, request, readMaterials(path, query), null);
                } else if (checks != null && path.startsWith("/v1/answers/") && path.contains("/retry-receipts/")) {
                    reply(exchange, request, retryReceipt(path, query), null);
                } else if (path.startsWith("/v1/sessions/")) {
                    reply(exchange, request, readChecks(path, query), null);
                } else if (path.equals("/v1/events")) {
                    only(query, "projectId", "sessionId", "streamId", "after");
                    var scope = new EventStreams.Scope(required(query, "projectId"), required(query, "sessionId"));
                    var after = required(query, "after");
                    if (!after.matches("[0-9]{1,19}")) throw invalid();
                    stream(exchange, scope, required(query, "streamId"), Long.parseLong(after));
                } else {
                    throw new Problem(404, "RESOURCE_NOT_FOUND", "STOP");
                }
            } catch (Checks.Rejected rejected) {
                reply(exchange, request, null, new Problem(rejected.status(), rejected.code(), rejected.action()));
            } catch (Materials.Rejected rejected) {
                reply(exchange, request, null, new Problem(rejected.status(), rejected.code(), rejected.action()));
            } catch (Problem error) {
                reply(exchange, request, null, error);
            } catch (IllegalArgumentException error) {
                reply(exchange, request, null, invalid());
            } catch (IllegalStateException | Projects.Unavailable error) {
                reply(exchange, request, null, new Problem(503, "CORE_NOT_READY", "WAIT"));
            }
        }
    }

    private Checks.Result retryEvaluation(String path, JsonNode body) {
        var parts=path.split("/",-1);
        if(parts.length!=5 || !"v1".equals(parts[1]) || !"answers".equals(parts[2]) || !"retry".equals(parts[4])) throw missing();
        var answer=identifier(decode(parts[3]));
        fields(body,"requestId","idempotencyKey","projectId","sessionId","draftId","expectedContentVersion","previousAttemptId","submittedAtTickMs","deadlineTickMs");
        long submitted=numeric(body,"submittedAtTickMs"), deadline=numeric(body,"deadlineTickMs"), now=KernelTick.INSTANCE.GetTickCount64();
        if(submitted>now || deadline<=submitted || deadline-submitted>60_000) throw invalid();
        var result=checks.retry(field(body,"projectId"),field(body,"sessionId"),field(body,"draftId"),numeric(body,"expectedContentVersion"),answer,
                field(body,"previousAttemptId"),field(body,"idempotencyKey"),submitted,deadline);
        var data=(Map<?,?>)result.data();
        var filtered=new LinkedHashMap<String,Object>();
        for(var field:List.of("answerId","previousAttemptId","attemptId","status","contentVersion")) if(data.containsKey(field)) filtered.put(field,data.get(field));
        return new Checks.Result(result.status(),filtered);
    }

    private Object retryReceipt(String path, Map<String,String> query) {
        var parts=path.split("/",-1);
        if(parts.length!=6 || !"v1".equals(parts[1]) || !"answers".equals(parts[2]) || !"retry-receipts".equals(parts[4])) throw missing();
        only(query,"projectId","sessionId");
        var answer=identifier(decode(parts[3])); var key=identifier(decode(parts[5]));
        var value=(Map<?,?>)checks.retryReceipt(required(query,"projectId"),required(query,"sessionId"),answer,key);
        if(value.containsKey("receiptStatus")) return Map.of("receiptStatus",value.get("receiptStatus"));
        return value;
    }

    private JsonNode body(HttpExchange exchange) throws IOException {
        var contentType = single(exchange, "Content-Type");
        if (!contentType.split(";", 2)[0].strip().equalsIgnoreCase("application/json")) throw invalid();
        var bytes = exchange.getRequestBody().readNBytes(65_537);
        if (bytes.length > 65_536) throw new Problem(413, "PAYLOAD_TOO_LARGE", "EDIT");
        try {
            var value = json.readTree(StandardCharsets.UTF_8.newDecoder()
                    .decode(java.nio.ByteBuffer.wrap(bytes)).toString());
            if (value == null || !value.isObject()) throw invalid();
            return value;
        } catch (tools.jackson.core.JacksonException | java.nio.charset.CharacterCodingException invalidBody) {
            throw invalid();
        }
    }

    private static void fields(JsonNode node, String... keys) {
        if (!node.isObject() || node.size() != keys.length) throw invalid();
        for (var key : keys) if (!node.has(key)) throw invalid();
    }

    private Checks.Result writeChecks(String path, JsonNode node) {
        var key = field(node, "idempotencyKey");
        var project = field(node, "projectId");
        synchronized (streams) {
            if (path.equals("/v1/sessions")) {
                if (node.has("retestFinding"))
                    fields(node, "requestId", "idempotencyKey", "projectId", "mode", "scopeRef", "allowSearch", "allowExtension", "retestFinding");
                else fields(node, "requestId", "idempotencyKey", "projectId", "mode", "scopeRef", "allowSearch", "allowExtension");
                if (!"DAILY".equals(field(node, "mode")) || !node.path("allowSearch").isBoolean()
                        || !node.path("allowExtension").isBoolean() || node.path("allowSearch").asBoolean()
                        || node.path("allowExtension").asBoolean()) throw invalid();
                return checks.start(project, field(node, "scopeRef"), key, node.has("retestFinding") ? field(node,"retestFinding") : null);
            }
            var parts = path.split("/", -1);
            if(parts.length==5 && "continuations".equals(parts[4])){
                fields(node,"requestId","idempotencyKey","projectId","baseSavepointId");
                return checks.continueSession(project,identifier(decode(parts[3])),field(node,"baseSavepointId"),key);
            }
            if(parts.length==5 && "close".equals(parts[4])){
                fields(node,"requestId","idempotencyKey","projectId","draftId","expectedContentVersion","baseSavepointId","operation");
                return checks.close(project,identifier(decode(parts[3])),field(node,"draftId"),numeric(node,"expectedContentVersion"),node.path("baseSavepointId").isNull()?null:identifier(node.path("baseSavepointId").stringValue()),field(node,"operation"),key,0);
            }
            if(parts.length==5 && "restore".equals(parts[4])){
                fields(node,"requestId","idempotencyKey","projectId","draftId","expectedContentVersion","baseSavepointId","expectedCheckpointVersion");
                return checks.restore(project,identifier(decode(parts[3])),field(node,"draftId"),numeric(node,"expectedContentVersion"),node.path("baseSavepointId").isNull()?null:identifier(node.path("baseSavepointId").stringValue()),numeric(node,"expectedCheckpointVersion"),key);
            }
            if(parts.length==5 && "continuations".equals(parts[4])){
                fields(node,"requestId","idempotencyKey","projectId","baseSavepointId");
                return checks.continueSession(project,identifier(decode(parts[3])),field(node,"baseSavepointId"),key);
            }
            if (parts.length != 5) throw missing();
            var sid = identifier(decode(parts[3]));
            if ("summary-actions".equals(parts[4])) {
                var action = field(node, "action");
                if ("EDIT".equals(action)) {
                    fields(node, "requestId", "idempotencyKey", "projectId", "savepointId", "expectedSummaryVersion", "action", "markdown");
                } else if ("RETRY".equals(action)) {
                    fields(node, "requestId", "idempotencyKey", "projectId", "savepointId", "expectedSummaryVersion", "action");
                } else throw invalid();
                var markdown = "EDIT".equals(action) ? node.path("markdown").stringValue("") : null;
                if ("EDIT".equals(action) && (markdown == null || markdown.isBlank() || markdown.length() > 48_000)) throw invalid();
                return checks.updateSummary(project, sid, field(node, "savepointId"), numeric(node, "expectedSummaryVersion"), action, markdown, key);
            }
            if ("answers".equals(parts[4])) return receiveAnswer(node, project, sid, key);
            var identity = identity(node, project, sid);
            Checks.Result result;
            if ("presentations".equals(parts[4])) {
                fields(node, "requestId", "idempotencyKey", "projectId", "sessionId", "draftId", "expectedContentVersion",
                        "presentationId", "visibleQuestionId", "event", "occurredAtTickMs");
                if (!sid.equals(field(node, "sessionId")) || !"TEXT_VISIBLE".equals(field(node, "event"))) throw invalid();
                result = checks.present(identity, key, numeric(node, "occurredAtTickMs"));
            } else if ("hints".equals(parts[4])) {
                fields(node, "requestId", "idempotencyKey", "projectId", "draftId", "expectedContentVersion",
                        "presentationId", "visibleQuestionId");
                result = checks.hint(identity, key, null, "REQUEST", 0);
            } else if ("hint-deliveries".equals(parts[4])) {
                fields(node, "requestId", "idempotencyKey", "projectId", "draftId", "expectedContentVersion",
                        "presentationId", "visibleQuestionId", "hintId", "state", "channel", "occurredAtTickMs");
                var state = field(node, "state");
                if (!"TEXT".equals(field(node, "channel")) ||
                        !("UNRESOLVED".equals(state) || "SHOWN".equals(state))) throw invalid();
                result = checks.hint(identity, key, field(node, "hintId"), state, numeric(node, "occurredAtTickMs"));
            } else if ("inputs".equals(parts[4])) {
                fields(node, "requestId", "idempotencyKey", "projectId", "draftId", "expectedContentVersion", "presentationId",
                        "visibleQuestionId", "action", "segmentId", "expectedInputVersion", "text");
                if (!"EDIT_TEXT".equals(field(node, "action")) || !node.path("text").isString()
                        || node.path("text").stringValue("").length() > 4000) throw invalid();
                result = checks.edit(identity, key, field(node, "segmentId"), numeric(node, "expectedInputVersion"),
                        node.path("text").stringValue(""));
            } else throw missing();
            if (result.status() == 201) {
                long cp = json.valueToTree(result.data()).path("checkpointVersion").asLong();
                streams.commitAndPublish(new EventStreams.Scope(project, sid), () -> result,
                        "SessionCheckpoint", "checkpoint", cp);
            }
            return result;
        }
    }

    private Checks.Result receiveAnswer(JsonNode body, String project, String sid, String key) {
        var allowed = java.util.Set.of("requestId", "idempotencyKey", "projectId", "draftId", "expectedContentVersion",
                "questionId", "questionSnapshotVersion", "presentationId", "segmentId", "inputVersion", "inputMode",
                "recordingId", "keepAudio", "keepTranscript", "confirmedText", "answerDurationMs", "submittedAtTickMs", "deadlineTickMs");
        var text = body.path("confirmedText").stringValue("");
        if (!allowed.containsAll(body.propertyNames()) || !"TEXT".equals(field(body, "inputMode"))
                || text.isBlank() || text.length() > 4000
                || (body.has("recordingId") && !body.path("recordingId").isNull())) throw invalid();
        for (var flag : List.of("keepAudio", "keepTranscript")) {
            if (body.has(flag) && (!body.path(flag).isBoolean() || body.path(flag).asBoolean())) throw invalid();
        }
        var identity = new Checks.Identity(project, sid, field(body, "draftId"), numeric(body, "expectedContentVersion"),
                field(body, "presentationId"), field(body, "questionId"));
        var answer = new Checks.Answer(identity, numeric(body, "questionSnapshotVersion"), field(body, "segmentId"),
                numeric(body, "inputVersion"), text, numeric(body, "answerDurationMs"), numeric(body, "submittedAtTickMs"),
                numeric(body, "deadlineTickMs"));
        var result = checks.submit(key, answer);
        if (result.status() == 201) {
            var data = json.valueToTree(result.data());
            streams.commitAndPublish(new EventStreams.Scope(project, sid), () -> result, "AnswerAccepted",
                    data.path("initialAttemptId").stringValue(""), data.path("contentVersionAtAcceptance").asLong());
        }
        return result;
    }

    private Object readChecks(String path, Map<String, String> query) {
        var parts = path.split("/", -1);
        if (parts.length < 4 || parts.length > 6) throw missing();
        var sid = identifier(decode(parts[3]));
        var project = required(query, "projectId");
        if(parts.length==6 && "savepoints".equals(parts[4])){only(query,"projectId");return checks.savepoint(project,sid,identifier(decode(parts[5])));}
        if(parts.length==5 && "operation-receipts".equals(parts[4])){only(query,"projectId","operation","draftId","idempotencyKey","sourceCheckpointVersion");var source=query.containsKey("sourceCheckpointVersion")?Long.valueOf(number(query.get("sourceCheckpointVersion"))):null;return checks.operationReceipt(project,sid,required(query,"draftId"),required(query,"operation"),query.get("idempotencyKey"),source);}
        if (parts.length == 4) {
            only(query, "projectId");
            var scope = new EventStreams.Scope(project, sid);
            return streams.snapshot(scope, () -> session(scope));
        }
        if (parts.length == 6) {
            if (checks == null || !"answer-receipts".equals(parts[4])) throw missing();
            only(query, "projectId");
            return checks.resolve(project, sid, identifier(decode(parts[5])));
        }
        if (checks == null || !"visible".equals(parts[4])) throw missing();
        only(query, "projectId", "draftId", "presentationId", "contentVersion", "checkpointVersion");
        return checks.visible(project, sid, required(query, "draftId"), required(query, "presentationId"),
                number(required(query, "contentVersion")), number(required(query, "checkpointVersion")));
    }

    public Map<String, Object> hostCheck(JsonNode node) {
        try {
            var project = field(node, "projectId");
            var sid = field(node, "sessionId");
            if ("checklist".equals(field(node, "action"))) {
                fields(node, "action", "projectId", "sessionId");
                return Map.of("items", checks.checklist(project, sid));
            }
            var action = field(node, "action");
            if ("retry".equals(action)) {
                fields(node,"action","projectId","sessionId","draftId","expectedContentVersion","answerId","previousAttemptId","idempotencyKey");
                long tick=KernelTick.INSTANCE.GetTickCount64();
                var result=checks.retry(project,sid,field(node,"draftId"),numeric(node,"expectedContentVersion"),field(node,"answerId"),field(node,"previousAttemptId"),field(node,"idempotencyKey"),tick,tick+60_000);
                return (Map<String,Object>)result.data();
            }
            if ("retry-receipt".equals(action)) {
                fields(node,"action","projectId","sessionId","answerId","idempotencyKey");
                return (Map<String,Object>) checks.retryReceipt(project,sid,field(node,"answerId"),field(node,"idempotencyKey"));
            }
            if ("review".equals(action)) {
                fields(node,"action","projectId","sessionId","draftId","expectedContentVersion","answerId","prior","reason","idempotencyKey");
                var result=checks.review(project,sid,field(node,"draftId"),numeric(node,"expectedContentVersion"),
                        field(node,"answerId"),field(node,"prior"),field(node,"reason"),field(node,"idempotencyKey"));
                return (Map<String,Object>) json.convertValue(result.data(),Map.class);
            }
            if ("progress".equals(action)) {
                fields(node,"action","projectId","sessionId","draftId","expectedContentVersion","questionId","answerId","idempotencyKey");
                return (Map<String,Object>) checks.progress(project,sid,field(node,"draftId"),numeric(node,"expectedContentVersion"),field(node,"questionId"),field(node,"answerId"),field(node,"idempotencyKey")).data();
            }
            fields(node, "action", "projectId", "sessionId", "draftId", "expectedContentVersion",
                    "presentationId", "visibleQuestionId", "segmentId", "deltaMs");
            if (!"clock".equals(field(node, "action"))) throw invalid();
            synchronized (streams) {
                return Map.of("elapsedMs", checks.clock(identity(node, project, sid),
                        field(node, "segmentId"), numeric(node, "deltaMs")));
            }
        } catch (Checks.Rejected error) {
            return Map.of("code", error.code());
        } catch (Problem | IllegalArgumentException error) {
            return Map.of("code", "INVALID_ARGUMENT");
        } catch (IllegalStateException error) {
            return Map.of("code", "CORE_NOT_READY");
        }
    }

    private static long numeric(JsonNode node, String key) {
        var value = node.path(key);
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.asLong() < 0) throw invalid();
        return value.asLong();
    }

    private static Checks.Identity identity(JsonNode node, String project, String sid) {
        return new Checks.Identity(project, sid, field(node, "draftId"), numeric(node, "expectedContentVersion"),
                field(node, "presentationId"), field(node, "visibleQuestionId"));
    }

    private Materials.Result writeMaterials(String path, JsonNode body) {
        if (path.equals("/v1/projects")) {
            fields(body, "requestId", "idempotencyKey", "name");
            var name = body.path("name").stringValue("");
            if (name.isBlank() || name.length() > 120 || name.chars().anyMatch(Character::isISOControl)) throw invalid();
            return materials.createProject(field(body, "idempotencyKey"), name);
        }
        if (path.equals("/v1/imports")) {
            fields(body, "requestId", "idempotencyKey", "projectId", "files", "preference");
            var files = body.path("files");
            if (!files.isArray() || files.isEmpty()) throw invalid();
            var choices = new ArrayList<Materials.FileChoice>();
            for (var entry : files) {
                fields(entry, "fileRef", "scope");
                var ref = entry.path("fileRef").stringValue("");
                if (ref.isBlank() || ref.length() > 128) throw invalid();
                choices.add(new Materials.FileChoice(ref, field(entry, "scope")));
            }
            return materials.importSources(field(body, "idempotencyKey"), new Materials.ImportRequest(
                    field(body, "projectId"), List.copyOf(choices), field(body, "preference")));
        }
        var segments = path.split("/", -1);
        if (segments.length == 7 && segments[2].equals("projects") && segments[4].equals("materials") && segments[6].equals("cancel")) {
            fields(body, "requestId");
            return materials.cancelImport(identifier(decode(segments[3])), identifier(decode(segments[5])));
        }
        if (segments.length == 5 && segments[2].equals("projects") && segments[4].equals("scope")) {
            var edit=body.path("graphEdit");
            if(edit.isMissingNode()) fields(body, "requestId", "idempotencyKey", "projectId", "expectedScopeVersion", "materialRevisionIds");
            else fields(body, "requestId", "idempotencyKey", "projectId", "expectedScopeVersion", "materialRevisionIds","graphEdit");
            var project = identifier(decode(segments[3]));
            if (!project.equals(field(body, "projectId"))) throw invalid();
            var expected = body.path("expectedScopeVersion");
            if (!expected.isIntegralNumber() || !expected.canConvertToLong() || expected.longValue() < 0) throw invalid();
            var versions = body.path("materialRevisionIds");
            if (!versions.isArray() || versions.isEmpty()) throw invalid();
            var ids = new ArrayList<String>();
            var seen = new HashSet<String>();
            for (var version : versions) {
                var id = identifier(version.stringValue(null));
                if (!seen.add(id)) throw invalid();
                ids.add(id);
            }
            if(!edit.isMissingNode()) {
                fields(edit,"action","src","dst","reason","importance");
                if(!edit.path("importance").isInt()) throw invalid();
                return materials.reviseGraph(project,field(body,"idempotencyKey"),expected.longValue(),List.copyOf(ids),
                        new Materials.GraphEdit(field(edit,"action"),field(edit,"src"),field(edit,"dst"),
                                field(edit,"reason"),edit.path("importance").asInt()));
            }
            return materials.selectScope(project, field(body, "idempotencyKey"), expected.longValue(), List.copyOf(ids));
        }
        throw missing();
    }

    private Object readMaterials(String path, Map<String, String> query) {
        var segments = path.split("/", -1);
        if (segments.length == 4 && segments[2].equals("tasks")) {
            only(query, "projectId");
            return materials.readTask(query.containsKey("projectId") ? required(query, "projectId") : null,
                    identifier(decode(segments[3])));
        }
        if (segments.length >= 5 && segments[2].equals("projects")) {
            var project = identifier(decode(segments[3]));
            if (segments.length == 5 && segments[4].equals("search")) {
                only(query, "scopeVersion", "q", "limit", "mode");
                var version = number(required(query, "scopeVersion"));
                int limit = query.containsKey("limit") ? Math.toIntExact(number(query.get("limit"))) : 8;
                var mode = Materials.SearchMode.valueOf(query.getOrDefault("mode", "KEYWORD_ONLY"));
                return materials.search(project, version, required(query, "q"), limit, mode);
            }
            if (segments.length == 5 && segments[4].equals("scope")) {
                only(query, "scopeVersion");
                return materials.readScope(project, query.containsKey("scopeVersion")
                        ? number(required(query, "scopeVersion")) : null);
            }
            if (segments[4].equals("materials")) {
                if (segments.length == 5) {
                    only(query);
                    return materials.listMaterials(project);
                }
                if (segments.length == 7) {
                    var revision = identifier(decode(segments[5]));
                    return switch (segments[6]) {
                        case "detail" -> {
                            only(query);
                            yield materials.fileDetail(project,revision);
                        }
                        case "parsed" -> {
                            only(query,"page");
                            var page=query.get("page");
                            if (page!=null && !page.matches("[0-9]{1,8}-[0-9]{1,8}")) throw invalid();
                            yield materials.readParsed(project,revision,page);
                        }
                        case "markdown-images" -> {
                            only(query,"image");
                            var image=query.get("image");
                            if (image!=null && !image.matches("[1-9][0-9]{0,7}-[1-9][0-9]?")) throw invalid();
                            yield materials.readMarkdownImages(project,revision,image);
                        }
                        case "markdown-source" -> {
                            only(query,"offset");
                            int offset=query.containsKey("offset")?Math.toIntExact(number(query.get("offset"))):0;
                            yield materials.readMarkdownSource(project,revision,offset);
                        }
                        default -> throw missing();
                    };
                }
                if (segments.length == 6) {
                    only(query, "scopeVersion", "fragmentId", "page");
                    var page = query.get("page");
                    if (page != null && !page.matches("[0-9]{1,8}-[0-9]{1,8}")) throw invalid();
                    var version = required(query, "scopeVersion");
                    if (!version.matches("[0-9]{1,19}")) throw invalid();
                    return materials.readOriginal(project, identifier(decode(segments[5])), Long.parseLong(version),
                            query.containsKey("fragmentId") ? required(query, "fragmentId") : null, page);
                }
            }
        }
        throw missing();
    }

    private static long number(String value) {
        if (!value.matches("[0-9]{1,19}")) throw invalid();
        return Long.parseLong(value);
    }

    private static String field(JsonNode body, String key) {
        return identifier(body.path(key).stringValue(null));
    }

    private static Problem missing() { return new Problem(404, "RESOURCE_NOT_FOUND", "STOP"); }

    private synchronized Projects.Page projects(String cursor) {
        var after = cursor == null ? null : cursors.get(cursor);
        if (cursor != null && after == null) throw new Problem(409, "CURSOR_EXPIRED", "REFRESH_STATE");
        var page = projects.read(after);
        if (page.nextCursor() == null) return page;
        var handle = UUID.randomUUID().toString();
        if (cursors.size() == 128) cursors.remove(cursors.keySet().iterator().next());
        cursors.put(handle, page.nextCursor());
        return new Projects.Page(page.items(), handle);
    }

    private Object session(EventStreams.Scope scope) {
        var view = sessions.read(scope);
        if (view == null) throw new Problem(404, "RESOURCE_NOT_FOUND", "STOP");
        return view;
    }

    private void stream(HttpExchange exchange, EventStreams.Scope scope, String id, long after) throws IOException {
        if (!subscriptions.tryAcquire()) throw new Problem(503, "CORE_NOT_READY", "WAIT");
        try (var sub = streams.subscribe(scope, id, after, () -> session(scope))) {
            if (sub == null) throw new Problem(409, "CURSOR_EXPIRED", "REFRESH_STATE");
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.sendResponseHeaders(200, 0);
            try (var output = exchange.getResponseBody()) {
                for (var event : sub.backlog) {
                    if (sub.closed()) return;
                    output.write(event.frame());
                    output.flush();
                }
                while (!sub.closed()) {
                    var event = sub.next();
                    if (sub.closed()) return;
                    output.write(event == null ? ": keepalive\n\n".getBytes(StandardCharsets.US_ASCII) : event.frame());
                    output.flush();
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        } finally {
            subscriptions.release();
        }
    }

    private void reply(HttpExchange exchange, String request, Object data, Problem error) throws IOException {
        reply(exchange, request, data, error, error == null ? 200 : error.status);
    }

    private void reply(HttpExchange exchange, String request, Object data, Problem error, int status) throws IOException {
        var body = new HashMap<String, Object>();
        body.put("requestId", request);
        body.put("success", error == null);
        body.put("data", data);
        body.put("error", error == null ? null : Map.of("code", error.code, "message", error.code,
                "retryable", error.status == 503, "nextAction", error.action));
        var bytes = json.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static String single(HttpExchange exchange, String name) {
        var values = exchange.getRequestHeaders().get(name);
        return values != null && values.size() == 1 ? values.get(0) : "";
    }

    private static Map<String, String> query(String raw) {
        var values = new HashMap<String, String>();
        if (raw == null) return values;
        if (raw.length() > 2048) throw invalid();
        for (var field : raw.split("&", -1)) {
            var pair = field.split("=", 2);
            if (pair.length != 2 || values.putIfAbsent(decode(pair[0]), decode(pair[1])) != null) throw invalid();
        }
        return values;
    }

    private static String decode(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    private static void only(Map<String, String> query, String... names) {
        if (!java.util.Set.of(names).containsAll(query.keySet())) throw invalid();
    }

    private static String required(Map<String, String> query, String name) {
        return identifier(query.get(name));
    }

    private static String identifier(String value) {
        if (value == null || value.isBlank() || value.length() > 128
                || value.chars().anyMatch(c -> Character.isISOControl(c) || c == '/' || c == '\ufffd')) throw invalid();
        return value;
    }

    private static Problem invalid() { return new Problem(400, "INVALID_ARGUMENT", "EDIT"); }

    @Override
    public void close() {
        streams.close();
        server.stop(0);
        executor.shutdownNow();
        java.util.Arrays.fill(bearer, (byte) 0);
    }

    private static final class Problem extends RuntimeException {
        final int status;
        final String code;
        final String action;

        private Problem(int status, String code, String action) {
            super(code);
            this.status = status;
            this.code = code;
            this.action = action;
        }
    }
}
