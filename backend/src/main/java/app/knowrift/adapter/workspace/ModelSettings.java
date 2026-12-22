
package app.knowrift.adapter.workspace;

import app.knowrift.adapter.agent.springai.LocalConnectionProbe;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.JsonNode;

/** Fixed model settings operations. Exposed only on the inherited desktop pipe. */
public final class ModelSettings {
    private static final String SERVICE = "dialogue";
    private static final String PURPOSE = "MODEL_CONNECTION_TEST";
    private static final long TEST_WINDOW_MS = 5000;
    private static final String SCOPE = digest("synthetic-probe/v1:model,max_tokens,stream,messages;no-project");
    private final WorkspaceDatabase db;
    private LivePractice practice;
    private PreparationTasks preparationTasks;

    public ModelSettings(WorkspaceDatabase db, app.knowrift.session.api.Checks checks) throws SQLException {
        this(db);
        practice = new LivePractice(db, (WorkspaceChecks) checks);
        preparationTasks = new PreparationTasks(db,practice,version -> {
            try (var conn=db.connect()) { return practiceConfigCurrent(active(conn),version); }
        });
    }
    private boolean enabled;
    private Pending pending;
    private java.net.Socket inFlight;

    private record Config(long version, String provider, String endpoint, String model, String ref, long keyVersion) {}
    private record Pending(String id, Config config, long expires, long deadline) {}

    public ModelSettings(WorkspaceDatabase db) throws SQLException {
        this.db = db;
        db.write((connection, now) -> {
            execute(connection, """
                UPDATE external_dispatch SET state='UNKNOWN'
                  WHERE service_id=? AND purpose=? AND state='DISPATCHING'
                """, SERVICE, PURPOSE);
            return null;
        });
    }

    public synchronized Map<String, Object> handle(JsonNode frame) throws SQLException {
        return switch (str(frame, "op")) {
            case "practice" -> {
                if (practice == null) yield error("INVALID_SETTINGS_REQUEST");
                var action=str(frame,"action");
                if ("preparation-list".equals(action)) yield preparationTasks.list();
                if ("preparation-pause".equals(action)) yield preparationTasks.pause(frame);
                if ("prepare-step".equals(action)) yield error("INVALID_SETTINGS_REQUEST");
                if (LivePractice.local(action)) yield practice.run(frame);
                try (var conn = db.connect()) {
                    if (!practiceConfigCurrent(active(conn),number(frame,"configVersion"))) yield error("STALE_CONFIG");
                    if ("preparation-start".equals(action)) yield preparationTasks.start(frame);
                    if (preparationTasks.active(str(frame,"projectId"),str(frame,"scopeRef")) && "question".equals(action))
                        yield error("PREPARATION_ALREADY_RUNNING");
                    yield practice.run(frame);
                }
            }
            case "read" -> view();
            case "list" -> profiles();
            case "profile" -> validProfile(str(frame,"profileId")) ? view(str(frame,"profileId")) : error("INVALID_MODEL_CONFIG");
            case "activate" -> activate(frame);
            case "receipt" -> receipt(frame);
            case "save" -> save(frame);
            case "enable" -> setEnabled(frame);
            case "reserve" -> reserve(frame);
            case "send" -> send(frame);
            case "abandon" -> abandon(frame);
            default -> error("INVALID_SETTINGS_REQUEST");
        };
    }

    private static boolean practiceConfigCurrent(Config c,long version) {
        return "DeepSeek".equalsIgnoreCase(c.provider()) && "https://api.deepseek.com".equals(c.endpoint())
                && "deepseek-flash".equals(c.model()) && !ref(c).isEmpty() && version==c.version();
    }

    private Map<String, Object> save(JsonNode input) throws SQLException {
        var provider = str(input, "provider");
        var suppliedEndpoint = str(input, "endpoint");
        var model = str(input, "model");
        var action = str(input, "keyAction");
        var replacement = str(input, "credentialRef");
        var uri = endpoint(suppliedEndpoint);
        if (uri == null || !provider.matches("[\\p{L}0-9 ._()-]{1,80}")
                || !model.matches("[A-Za-z0-9_./:@-]{1,128}")
                || !action.matches("keep|replace|remove")
                || ("replace".equals(action) && !validId(replacement))) {
            return error("INVALID_MODEL_CONFIG");
        }
        var endpoint = normalized(uri);
        var requested = str(input, "profileId");
        var name = str(input, "name").strip();
        boolean legacy = !input.has("profileId");
        if (!legacy && (name.isEmpty() || name.length()>80 || name.codePoints().anyMatch(Character::isISOControl)
                || (!requested.isEmpty() && !validProfile(requested)))) return error("INVALID_MODEL_CONFIG");
        boolean[] changedActive = {false};
        boolean[] revoked = {false};
        String[] savedId = {null};
        String failure = db.write((connection, now) -> {
            var current = active(connection);
            var activeId = snapshotProfile(connection,current.version());
            if (legacy && number(input,"configVersion") != current.version()) return "STALE_CONFIG";
            var id = legacy ? activeId : requested.isEmpty() ? null : requested;
            var previous = id == null ? null : profile(connection,id);
            if (id != null && (previous == null || (!legacy && number(input,"profileRevision") != previous.revision())))
                return "STALE_CONFIG";
            if (!legacy && id == null && number(input,"profileRevision") != 0) return "STALE_CONFIG";
            if (previous == null && !legacy && "remove".equals(action)) return "INVALID_CREDENTIAL";
            var old = previous == null ? new Config(0,"","","",null,0) : previous.config();
            boolean keep = "keep".equals(action);
            boolean recipientChanged = !old.provider().equals(provider) || !old.endpoint().equals(endpoint);
            if (old.ref() != null && recipientChanged && keep) return "CREDENTIAL_ACTION_REQUIRED";
            if ("replace".equals(action)) {
                try (var sql = connection.prepareStatement("""
                        SELECT 1 FROM service_config_version WHERE credential_ref=?
                        UNION ALL SELECT 1 FROM model_profile WHERE credential_ref=? LIMIT 1
                        """)) {
                    sql.setString(1,replacement);
                    sql.setString(2,replacement);
                    try (var rows = sql.executeQuery()) {
                        if (rows.next()) return "CREDENTIAL_ACTION_REQUIRED";
                    }
                }
            }
            var ref = keep ? old.ref() : "replace".equals(action) ? replacement : null;
            long keyVersion = keep ? old.keyVersion() : old.keyVersion()+1;
            if (id == null) id = java.util.UUID.randomUUID().toString().replace("-","");
            var config = new Config(0,provider,endpoint,model,ref,keyVersion);
            var label = legacy ? previous == null ? provider : previous.name() : name;
            execute(connection, """
                INSERT INTO model_profile(profile_id,name,revision,provider,endpoint,model,credential_ref,credential_version)
                VALUES(?,?,?,?,?,?,?,?)
                ON CONFLICT(profile_id) DO UPDATE SET name=excluded.name,revision=excluded.revision,
                  provider=excluded.provider,endpoint=excluded.endpoint,model=excluded.model,
                  credential_ref=excluded.credential_ref,credential_version=excluded.credential_version
                """,id,label,previous == null ? 1 : previous.revision()+1,provider,endpoint,model,ref,keyVersion);
            savedId[0]=id;
            if (legacy || id.equals(activeId)) {
                publish(connection,current,id,config);
                changedActive[0]=true;
                if (!legacy || recipientChanged || "remove".equals(action)) {
                    revoke(connection,current);
                    revoked[0]=true;
                }
            }
            return null;
        });
        if (failure != null) return error(failure);
        if (changedActive[0]) resetProbe(!legacy);
        if (legacy && revoked[0]) cancelSocket();
        return legacy ? view() : view(savedId[0]);
    }

    private record Profile(String id, String name, long revision, Config config) {}

    private static boolean validProfile(String id) { return "legacy".equals(id) || validId(id); }
    private static Profile rowProfile(java.sql.ResultSet row) throws SQLException {
        return new Profile(row.getString(1),row.getString(2),row.getLong(3),
            new Config(0,row.getString(4),row.getString(5),row.getString(6),row.getString(7),row.getLong(8)));
    }
    private static Profile profile(Connection c, String id) throws SQLException {
        try (var q=c.prepareStatement("SELECT * FROM model_profile WHERE profile_id=?")) {
            q.setString(1,id);
            try (var row=q.executeQuery()) { return row.next() ? rowProfile(row) : null; }
        }
    }
    private static String snapshotProfile(Connection c, long version) throws SQLException {
        try (var q=c.prepareStatement("SELECT profile_id FROM model_profile_snapshot WHERE service_id=? AND config_version=?")) {
            q.setString(1,SERVICE);
            q.setLong(2,version);
            try (var row=q.executeQuery()) { return row.next() ? row.getString(1) : null; }
        }
    }
    private static boolean practiceSupported(Config c) {
        return "DeepSeek".equalsIgnoreCase(c.provider()) && "https://api.deepseek.com".equals(c.endpoint()) && "deepseek-flash".equals(c.model());
    }
    private static Map<String,Object> profileFields(Profile p, boolean current) {
        var c=p.config();
        return Map.of("profileId",p.id(),"name",p.name(),"profileRevision",p.revision(),"active",current,
            "practiceSupported",practiceSupported(c),"provider",c.provider(),"endpoint",c.endpoint(),"model",c.model(),"credentialRef",ref(c));
    }
    private static java.util.List<String> retainedCredentials(Connection c) throws SQLException {
        try (var q=c.prepareStatement("""
                SELECT credential_ref FROM model_profile WHERE credential_ref IS NOT NULL
                UNION SELECT credential_ref FROM service_config_version WHERE active=1 AND service_id=? AND credential_ref IS NOT NULL
                """)) {
            q.setString(1,SERVICE);
            var refs=new java.util.ArrayList<String>();
            try (var rows=q.executeQuery()) { while (rows.next()) refs.add(rows.getString(1)); }
            return refs;
        }
    }
    private Map<String,Object> profiles() throws SQLException {
        try (var c=db.connect()) {
            var active=active(c);
            var id=snapshotProfile(c,active.version());
            var rows=new java.util.ArrayList<Map<String,Object>>();
            try (var q=c.prepareStatement("SELECT * FROM model_profile ORDER BY rowid");var r=q.executeQuery()) {
                while(r.next()) { var p=rowProfile(r); rows.add(profileFields(p,p.id().equals(id))); }
            }
            return Map.of("profiles",rows,"activeVersion",active.version(),"retainedCredentials",retainedCredentials(c));
        }
    }
    private void publish(Connection c, Config current, String id, Config next) throws SQLException {
        long version=current.version()+1;
        execute(c,"UPDATE service_config_version SET active=0 WHERE service_id=? AND active=1",SERVICE);
        execute(c,"""
            INSERT INTO service_config_version
            (service_id,version,provider,endpoint,model_name,credential_ref,credential_version,active)
            VALUES(?,?,?,?,?,?,?,1)
            """,SERVICE,version,next.provider(),next.endpoint(),next.model(),next.ref(),next.keyVersion());
        execute(c,"INSERT INTO model_profile_snapshot VALUES(?,?,?)",SERVICE,version,id);
        if (pending != null) finish(c,pending.id(),"NOT_SENT");
    }
    private void resetProbe(boolean disable) {
        pending=null;
        if (disable) { enabled=false; cancelSocket(); }
    }
    private Map<String,Object> activate(JsonNode input) throws SQLException {
        var id=str(input,"profileId");
        if (!validProfile(id)) return error("INVALID_MODEL_CONFIG");
        boolean[] selected={false};
        String failure=db.write((c,now) -> {
            var current=active(c);
            var target=profile(c,id);
            if (current.version()!=number(input,"configVersion") || target==null
                    || target.revision()!=number(input,"profileRevision")) return "STALE_CONFIG";
            if (!practiceSupported(target.config()) || target.config().ref()==null) return "PRACTICE_PROFILE_UNAVAILABLE";
            if (id.equals(snapshotProfile(c,current.version()))) return null;
            publish(c,current,id,target.config());
            revoke(c,current);
            selected[0]=true;
            return null;
        });
        if (failure!=null) return error(failure);
        if (selected[0]) resetProbe(true);
        return profiles();
    }

    private Map<String, Object> setEnabled(JsonNode input) throws SQLException {
        if (!input.path("enabled").isBoolean()) return error("INVALID_SETTINGS_REQUEST");
        boolean enable = input.path("enabled").asBoolean();
        boolean matched = db.write((connection, now) -> {
            var config = active(connection);
            if (number(input, "configVersion") != config.version()) return false;
            if (!enable) {
                revoke(connection, config);
                if (pending != null) finish(connection, pending.id(), "NOT_SENT");
            }
            return true;
        });
        if (!matched) return error("STALE_CONFIG");
        if (!enable) {
            pending = null;
            cancelSocket();
        }
        enabled = enable;
        return view();
    }

    private Map<String, Object> reserve(JsonNode input) throws SQLException {
        var id = str(input, "requestId");
        if (!validId(id)) return error("INVALID_SETTINGS_REQUEST");
        var reserved = new Pending[1];
        var result = db.<Map<String, Object>>write((connection, now) -> {
            var config = active(connection);
            if (number(input, "configVersion") != config.version()) return error("STALE_CONFIG");
            try (var sql = connection.prepareStatement(
                    "SELECT config_version,state FROM external_dispatch WHERE intent_key=?")) {
                sql.setString(1, id);
                try (var rows = sql.executeQuery()) {
                    if (rows.next()) return rows.getLong(1) == config.version()
                        ? Map.of("state", rows.getString(2)) : error("STALE_CONFIG");
                }
            }
            if (!enabled || config.version() == 0) return error("OUTBOUND_DISABLED");
            if (!input.path("zeroCostConfirmed").isBoolean() || !input.path("zeroCostConfirmed").asBoolean()
                    || number(input, "zeroCostBudget") != 0
                    || !config.endpoint().equals(str(input, "confirmedEndpoint"))
                    || !input.path("confirmedCredential").isBoolean()
                    || input.path("confirmedCredential").asBoolean() != (config.ref() != null)
                    || !LocalConnectionProbe.supported(URI.create(config.endpoint()))) {
                return error("COST_ADMISSION_REQUIRED");
            }
            if (pending != null && now < pending.expires()) return error("PROBE_ALREADY_PENDING");
            if (pending != null) finish(connection, pending.id(), "NOT_SENT");
            try (var sql = connection.prepareStatement("""
                    SELECT 1 FROM external_dispatch WHERE service_id=? AND state='DISPATCHING'
                    """)) {
                sql.setString(1, SERVICE);
                try (var rows = sql.executeQuery()) {
                    if (rows.next()) return error("PROBE_ALREADY_PENDING");
                }
            }
            long expires = now + TEST_WINDOW_MS;
            execute(connection, """
                INSERT INTO external_grant(grant_id,version,purpose,provider,endpoint,scope_digest,kind,valid_until)
                    VALUES(?,1,?,?,?,?,'ONCE',?)
                """, id, PURPOSE, config.provider(), config.endpoint(), SCOPE, expires);
            execute(connection, """
                INSERT INTO external_dispatch(dispatch_id,intent_key,grant_id,grant_version,service_id,config_version,
                    purpose,scope_digest,input_digest,reserved_at,state) VALUES(?,?,?,1,?,?,?,?,?,?,'DISPATCHING')
                """, id, id, id, SERVICE, config.version(), PURPOSE, SCOPE,
                digest("synthetic-probe/v2\nconfirmed-zero-cost\n" + config.endpoint() + "\n" + config.model()
                        + "\n" + config.keyVersion() + "\n" + LocalConnectionProbe.PROMPT), now);
            reserved[0] = new Pending(id, config, expires,
                    System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TEST_WINDOW_MS));
            return Map.of("state", "RESERVED", "configVersion", config.version(),
                    "credentialVersion", config.keyVersion(), "credentialRef", ref(config));
        });
        if (reserved[0] != null) pending = reserved[0];
        return result;
    }

    private Map<String, Object> send(JsonNode input) throws SQLException {
        var item = pending;
        if (!matches(input, item)) return error("DISPATCH_NOT_CURRENT");
        var credential = input.path("credential").stringValue(null);
        boolean valid = item.config().ref() == null
                ? credential == null : credential != null && credential.matches("[!-~]{1,1024}");
        boolean allowed = db.write((connection, now) -> {
            if (enabled && valid && System.nanoTime() < item.deadline()
                    && current(connection, item, now) && active(connection).equals(item.config())) {
                return true;
            }
            finish(connection, item.id(), "NOT_SENT");
            return false;
        });
        pending = null;
        if (!allowed) return error("DISPATCH_NOT_CURRENT");
        var socket = new java.net.Socket(java.net.Proxy.NO_PROXY);
        inFlight = socket;
        var worker = new Thread(() -> {
            String outcome;
            try {
                outcome = LocalConnectionProbe.send(socket, URI.create(item.config().endpoint()),
                        item.config().model(), credential, item.deadline()) ? "ACCEPTED" : "REJECTED";
            } catch (IOException | RuntimeException ignored) {
                outcome = "UNKNOWN";
            }
            complete(item, socket, outcome);
        }, "knowrift-model-probe");
        worker.setDaemon(true);
        worker.start();
        return Map.of("state", "DISPATCHING");
    }

    private void cancelSocket() {
        if (inFlight != null) {
            try { inFlight.close(); } catch (IOException ignored) { /* best effort */ }
        }
    }

    private synchronized void complete(Pending item, java.net.Socket socket, String outcome) {
        if (inFlight == socket) inFlight = null;
        try {
            db.write((connection, now) -> {
                boolean accepted = enabled && current(connection, item, now)
                        && System.nanoTime() < item.deadline();
                finish(connection, item.id(), "ACCEPTED".equals(outcome) && !accepted ? "REJECTED" : outcome);
                return null;
            });
        } catch (SQLException ignored) {
            // An unresolved row blocks further sends and is recovered as UNKNOWN on restart.
        }
    }

    private Map<String, Object> abandon(JsonNode input) throws SQLException {
        if (!matches(input, pending)) return error("DISPATCH_NOT_CURRENT");
        db.write((connection, now) -> {
            finish(connection, pending.id(), "NOT_SENT");
            return null;
        });
        pending = null;
        return view();
    }

    private Map<String, Object> view() throws SQLException { return view(null); }

    private Map<String, Object> view(String profileId) throws SQLException {
        if (pending != null && (db.now() >= pending.expires() || System.nanoTime() >= pending.deadline())) {
            db.write((connection, now) -> {
                finish(connection, pending.id(), "NOT_SENT");
                return null;
            });
            pending = null;
        }
        try (var connection = db.connect()) {
            var activeConfig = active(connection);
            var activeId = snapshotProfile(connection,activeConfig.version());
            var id = profileId == null ? activeId : profileId;
            var profile = id == null ? null : profile(connection,id);
            if (profileId != null && profile == null) return error("STALE_CONFIG");
            boolean isActive = profileId == null || profileId.equals(activeId);
            var config = isActive ? activeConfig : profile.config();
            Map<String, Object> result = new HashMap<>(Map.of("configVersion", config.version(),
                    "credentialVersion", config.keyVersion(), "credentialRef", ref(config),
                    "provider", config.provider(), "endpoint", config.endpoint(), "model", config.model(),
                    "enabled", isActive && enabled));
            if (profile != null) result.putAll(profileFields(profile,isActive));
            result.put("retainedCredentials",retainedCredentials(connection));
            try (var sql = connection.prepareStatement("""
                    SELECT state,reserved_at FROM external_dispatch WHERE service_id=? AND purpose=?
                       AND config_version=? ORDER BY rowid DESC LIMIT 1
                    """)) {
                sql.setString(1, SERVICE);
                sql.setString(2, PURPOSE);
                sql.setLong(3, config.version());
                try (var rows = sql.executeQuery()) {
                    if (rows.next()) {
                        result.put("testState", rows.getString(1));
                        result.put("testedAt", rows.getLong(2));
                    }
                }
            }
            try (var sql = connection.prepareStatement("""
                    SELECT d.dispatch_id,d.state,d.config_version,d.reserved_at,c.endpoint
                    FROM external_dispatch d JOIN service_config_version c
                      ON c.service_id=d.service_id AND c.version=d.config_version
                    LEFT JOIN model_profile_snapshot s ON s.service_id=d.service_id AND s.config_version=d.config_version
                    WHERE d.service_id=? AND d.purpose=? AND d.config_version<>? AND s.profile_id IS ?
                    ORDER BY CASE WHEN d.state IN ('DISPATCHING','UNKNOWN') THEN 0 ELSE 1 END,
                             d.rowid DESC LIMIT 5
                    """)) {
                sql.setString(1, SERVICE);
                sql.setString(2, PURPOSE);
                sql.setLong(3, config.version());
                sql.setString(4,id);
                var rows = new java.util.ArrayList<Map<String, Object>>();
                try (var cursor = sql.executeQuery()) {
                    while (cursor.next()) rows.add(publicReceipt(cursor));
                }
                result.put("previousReceipts", rows);
            }
            return result;
        }
    }

    private Map<String, Object> receipt(JsonNode input) throws SQLException {
        var id = str(input, "requestId");
        if (!validId(id)) return error("INVALID_SETTINGS_REQUEST");
        try (var connection = db.connect(); var sql = connection.prepareStatement("""
                 SELECT d.dispatch_id,d.state,d.config_version,d.reserved_at,c.endpoint
                 FROM external_dispatch d JOIN service_config_version c
                   ON c.service_id=d.service_id AND c.version=d.config_version
                 WHERE d.service_id=? AND d.purpose=? AND d.intent_key=? AND d.config_version=?
                 """)) {
            sql.setString(1, SERVICE);
            sql.setString(2, PURPOSE);
            sql.setString(3, id);
            sql.setLong(4, number(input, "configVersion"));
            try (var row = sql.executeQuery()) {
                return row.next() ? publicReceipt(row) : error("PROBE_RECEIPT_NOT_FOUND");
            }
        }
    }

    private static Map<String, Object> publicReceipt(java.sql.ResultSet row) throws SQLException {
        return Map.of("requestId", row.getString(1), "state", row.getString(2),
                "configVersion", row.getLong(3), "testedAt", row.getLong(4), "endpoint", row.getString(5));
    }

    private static boolean matches(JsonNode input, Pending item) {
        return item != null && item.id().equals(str(input, "requestId"))
                && item.config().version() == number(input, "configVersion")
                && item.config().keyVersion() == number(input, "credentialVersion");
    }

    private static boolean current(Connection connection, Pending item, long now) throws SQLException {
        try (var sql = connection.prepareStatement("""
                SELECT 1 FROM external_dispatch d JOIN external_grant g USING(grant_id)
                 WHERE d.dispatch_id=? AND d.state='DISPATCHING' AND d.grant_version=g.version
                       AND g.revoked=0 AND g.valid_until>?
                """)) {
            sql.setString(1, item.id());
            sql.setLong(2, now);
            try (var rows = sql.executeQuery()) { return rows.next(); }
        }
    }

    private static Config active(Connection connection) throws SQLException {
        try (var sql = connection.prepareStatement("""
                SELECT version,provider,endpoint,model_name,credential_ref,credential_version
                   FROM service_config_version WHERE service_id=? AND active=1
                """)) {
            sql.setString(1, SERVICE);
            try (var rows = sql.executeQuery()) {
                return rows.next() ? new Config(rows.getLong(1), rows.getString(2), rows.getString(3),
                        rows.getString(4), rows.getString(5), rows.getLong(6))
                    : new Config(0, "", "", "", null, 0);
            }
        }
    }

    private static void revoke(Connection connection, Config config) throws SQLException {
        execute(connection, """
            UPDATE external_grant SET revoked=1 WHERE revoked=0 AND purpose=? AND provider=? AND endpoint=?
            """, PURPOSE, config.provider(), config.endpoint());
    }

    private static void finish(Connection connection, String id, String state) throws SQLException {
        execute(connection, "UPDATE external_dispatch SET state=? WHERE dispatch_id=? AND state='DISPATCHING'",
                state, id);
    }

    private static void execute(Connection connection, String query, Object... parameters) throws SQLException {
        try (var sql = connection.prepareStatement(query)) {
            for (int i = 0; i < parameters.length; i++) sql.setObject(i + 1, parameters[i]);
            sql.executeUpdate();
        }
    }

    private static String normalized(URI uri) {
        int port = uri.getPort();
        boolean omitPort = port == -1 || ("https".equals(uri.getScheme()) && port == 443);
        return uri.getScheme() + "://" + uri.getHost().toLowerCase(java.util.Locale.ROOT)
                + (omitPort ? "" : ":" + port)
                + uri.normalize().getRawPath().replaceFirst("/+$", "");
    }

    private static URI endpoint(String string) {
        if (string.length() > 512 || !string.matches("[A-Za-z0-9:/._~-]+")) return null;
        try {
            var uri = URI.create(string);
            return uri.getHost() != null && uri.getUserInfo() == null && uri.getQuery() == null
                    && uri.getFragment() == null && uri.getPort() != 0 && uri.getPort() <= 65535
                    && ("https".equals(uri.getScheme()) || LocalConnectionProbe.supported(uri)) ? uri : null;
        } catch (IllegalArgumentException error) {
            return null;
        }
    }

    private static boolean validId(String id) { return id.matches("[a-f0-9]{32}"); }

    private static String ref(Config config) { return config.ref() == null ? "" : config.ref(); }

    private static String str(JsonNode input, String name) { return input.path(name).stringValue(""); }

    private static long number(JsonNode input, String name) {
        var value = input.path(name);
        return value.isIntegralNumber() && value.canConvertToLong() ? value.asLong() : -1;
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    private static Map<String, Object> error(String code) { return Map.of("code", code); }
}
