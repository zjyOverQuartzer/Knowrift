package app.knowrift.bootstrap;

import app.knowrift.adapter.workspace.WorkspaceDatabase;
import app.knowrift.adapter.workspace.ModelSettings;
import app.knowrift.transport.CoreServer;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class CoreLauncher {
    private static final int MAX_FRAME = 8192;
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private CoreLauncher() {}

    static int run(InputStream input, OutputStream output) {
        var in = new BufferedInputStream(input);
        String instance = "";
        String stage = "INVALID_HANDSHAKE";
        boolean ready = false;
        try {
            var hello = JSON.readTree(readFrame(in));
            if (hello == null || !hello.isObject() || hello.size() != 7
                    || !"hello".equals(text(hello, "type"))
                    || !hello.path("major").isIntegralNumber() || hello.path("major").asLong() != 1
                    || !hello.path("minor").isIntegralNumber() || hello.path("minor").asLong() < 0
                    || !hello.path("capabilities").isArray()) throw new IOException("Invalid handshake");
            instance = text(hello, "coreInstanceId");
            var token = text(hello, "token");
            var workspace = Path.of(text(hello, "databasePath"));
            if (!instance.matches("[a-f0-9]{32}") || !token.matches("[a-f0-9]{64}")
                    || !workspace.isAbsolute() || !"knowrift.sqlite3".equals(workspace.getFileName().toString())) {
                throw new IOException("Invalid startup values");
            }
            var capabilities = java.util.stream.Stream.of("projects.read", "session.events", "model.settings", "check.host")
                    .filter(cap -> hello.path("capabilities").values().stream()
                        .anyMatch(item -> cap.equals(item.stringValue(null)))).toList();
            if (!capabilities.contains("projects.read")) throw new IOException("Required capability absent");
            stage = "DATABASE_UNAVAILABLE";
            var database = WorkspaceDatabase.open(workspace);
            var checks = database.checks(instance, token);
            var modelSettings = capabilities.contains("model.settings") ? new ModelSettings(database, checks) : null;
            stage = "LISTEN_FAILED";
            try (var materials = database.materials(instance, token);
                 var server = CoreServer.start(database.projects(), materials, checks, instance, token)) {
                send(output, Map.of("type", "ready", "coreInstanceId", instance, "major", 1, "minor", 0,
                        "capabilities", capabilities, "host", "127.0.0.1", "port", server.port()));
                ready = true;
                for (int next; (next = in.read()) != -1;) {
                    var frame = JSON.readTree(readFrame(in, next));
                    var request = text(frame, "request");
                    var type = text(frame, "type");
                    if (!instance.equals(text(frame, "coreInstanceId"))
                            || !request.matches("[a-f0-9]{32}") || !frame.path("payload").isObject()) {
                        throw new IOException("Invalid settings frame");
                    }
                    Map<String, Object> result;
                    try {
                        if ("check.host".equals(type) && capabilities.contains(type)) result = server.hostCheck(frame.path("payload"));
                        else if ("model.settings".equals(type) && modelSettings != null) result = modelSettings.handle(frame.path("payload"));
                        else throw new IOException("Unexpected message after startup");
                    } catch (java.sql.SQLException failure) {
                        result = Map.of("code", "MODEL_SETTINGS_UNAVAILABLE", "diagnostic",
                                Map.of("reason", "LOCAL_DATABASE_ERROR", "databaseCode", failure.getErrorCode()));
                    }
                    send(output, Map.of("type", type + ".result", "request", request,
                            "coreInstanceId", instance, "result", result));
                }
            }
            return 0;
        } catch (Exception ignored) {
            if (!ready) {
                try {
                    send(output, Map.of("type", "failed", "coreInstanceId", instance, "major", 1, "minor", 0,
                            "capabilities", List.of(), "code", stage));
                } catch (IOException brokenPipe) {
                    // The host may already have closed the pipe.
                }
            }
            return 1;
        }
    }

    private static String text(JsonNode node, String key) {
        return node.path(key).stringValue("");
    }

    private static String readFrame(InputStream input) throws IOException {
        return readFrame(input, input.read());
    }

    private static String readFrame(InputStream input, int first) throws IOException {
        var bytes = new ByteArrayOutputStream();
        for (int next = first;; next = input.read()) {
            if (next == '\n') break;
            if (next == -1 || next == '\r' || bytes.size() == MAX_FRAME) throw new IOException("Malformed handshake");
            bytes.write(next);
        }
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toByteArray())).toString();
    }

    private static void send(OutputStream output, Map<String, Object> frame) throws IOException {
        output.write(JSON.writeValueAsBytes(frame));
        output.write('\n');
        output.flush();
    }
}
