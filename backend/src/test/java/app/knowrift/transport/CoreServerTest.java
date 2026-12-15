package app.knowrift.transport;

import static org.junit.jupiter.api.Assertions.*;
import app.knowrift.materials.api.Projects;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.json.JsonMapper;

@Timeout(15)
class CoreServerTest {
    private static final EventStreams.Scope SCOPE = new EventStreams.Scope("P", "S");
    private final HttpClient http = HttpClient.newHttpClient();
    private final JsonMapper json = new JsonMapper();

    private HttpRequest request(CoreServer core, String path, String instance, String token) {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + core.port() + path))
                .timeout(Duration.ofSeconds(5)).header("X-Request-Id", "req-1");
        if (instance != null) builder.header("X-Core-Instance-Id", instance);
        if (token != null) builder.header("Authorization", "Bearer " + token);
        return builder.build();
    }

    private HttpRequest request(CoreServer core, String path) {
        return request(core, path, "current", "test-token");
    }

    private HttpResponse<String> get(CoreServer core, String path) throws Exception {
        return http.send(request(core, path), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void authenticatesProjectsAndSseAndRejectsOldCredentials() throws Exception {
        try (var core = CoreServer.start(after -> new Projects.Page(List.of(), null), "current", "test-token")) {
            for (String path : List.of("/v1/projects", "/v1/events", "/v1/unknown")) {
                for (var req : List.of(request(core,path,null,null), request(core,path,"old","test-token"),
                        request(core,path,"current","previous"))) {
                    var result = http.send(req, HttpResponse.BodyHandlers.ofString());
                    assertEquals(401, result.statusCode());
                    assertEquals("INSTANCE_EXPIRED", json.readTree(result.body()).path("error").path("code").asString());
                    assertFalse(result.body().contains("test-token"));
                }
            }
            assertEquals(200, get(core, "/v1/projects").statusCode());
            assertEquals(400, get(core, "/v1/projects?cursor=x&cursor=y").statusCode());
            assertEquals(404, get(core, "/v1/sessions/S?projectId=P").statusCode());
        }
    }

    @Test
    void snapshotsReplayAndLiveShareCursorWithoutPublishingFailedCommit() throws Exception {
        var revision = new AtomicLong();
        try (var core = new CoreServer(after -> new Projects.Page(List.of(), null), "current", "test-token",
                scope -> scope.equals(SCOPE) ? CoreTransportFixture.session(revision.get()) : null,
                Clock.systemUTC(), 2, 4096)) {
            var snapshot = json.readTree(get(core, "/v1/sessions/S?projectId=P").body()).path("data");
            assertEquals(0, snapshot.path("cursor").asLong());
            var id = snapshot.path("streamId").asString();
            var base = "/v1/events?projectId=P&sessionId=S&streamId=" + id + "&after=";
            core.events().commitAndPublish(SCOPE, revision::incrementAndGet, "Updated", "T", 1);
            assertThrows(IllegalStateException.class, () -> core.events().commitAndPublish(
                    SCOPE, () -> { throw new IllegalStateException("rollback"); }, "Updated", "T", 2));
            assertEquals(404, get(core, base.replace("projectId=P","projectId=Q") + "0").statusCode());
            var response = http.send(request(core, base + "0"), HttpResponse.BodyHandlers.ofInputStream());
            assertEquals(200, response.statusCode());
            try (var reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                assertFrame(reader, 1);
                core.events().commitAndPublish(SCOPE, revision::incrementAndGet, "Updated", "T", 2);
                assertFrame(reader, 2);
            }
            var replay = http.send(request(core, base + "1"), HttpResponse.BodyHandlers.ofInputStream());
            try (var reader = new BufferedReader(new InputStreamReader(replay.body(), StandardCharsets.UTF_8))) {
                assertFrame(reader, 2);
            }
            core.events().commitAndPublish(SCOPE, revision::incrementAndGet, "Updated", "T", 3);
            assertEquals(409, get(core, base + "0").statusCode());
            assertEquals(409, get(core, base + "4").statusCode());
            var fresh = json.readTree(get(core, "/v1/sessions/S?projectId=P").body()).path("data");
            assertEquals(3, fresh.path("cursor").asLong());
            assertEquals(3, fresh.path("session").path("contentVersion").asLong());
            core.events().invalidate(SCOPE);
            assertEquals(409, get(core, base + "3").statusCode());
            var reset = json.readTree(get(core, "/v1/sessions/S?projectId=P").body()).path("data");
            assertNotEquals(id, reset.path("streamId").asString());
            assertEquals(0, reset.path("cursor").asLong());
            assertThrows(IllegalStateException.class, () -> core.events().commitAndPublish(
                    SCOPE, revision::incrementAndGet, "x".repeat(5000), "T", 4));
            assertEquals(4, revision.get());
            var afterFailure = json.readTree(get(core, "/v1/sessions/S?projectId=P").body()).path("data");
            assertNotEquals(reset.path("streamId").asString(), afterFailure.path("streamId").asString());
            assertEquals(0, afterFailure.path("cursor").asLong());
            assertEquals(4, afterFailure.path("session").path("contentVersion").asLong());
        }
    }

    private void assertFrame(BufferedReader reader, long id) throws Exception {
        String line;
        do { line = reader.readLine(); } while (line != null && (line.isEmpty() || line.startsWith(":")));
        assertEquals("id: " + id, line);
        assertEquals(id, json.readTree(reader.readLine().substring(6)).path("eventId").asLong());
        assertEquals("", reader.readLine());
    }
}
