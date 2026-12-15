package app.knowrift.transport;

import app.knowrift.materials.api.Projects;
import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/** Subprocess fixture for the Rust client. It is excluded from the application JAR. */
public final class CoreTransportFixture {
    static Map<String, Object> session(long content) {
        var snapshot = new HashMap<String, Object>(Map.of("sessionId", "S", "draftId", "D",
                "mode", "DAILY", "status", "ACTIVE", "contentVersion", content,
                "checkpointVersion", 0, "progressionPending", false));
        snapshot.put("baseSavepointId", null);
        snapshot.put("questionId", null);
        snapshot.put("questionSnapshotVersion", null);
        snapshot.put("answerId", null);
        var presentation = new HashMap<String, Object>(Map.of("presentationId", "P1", "phase", "WAITING",
                "elapsedMs", 0, "canContinue", false));
        presentation.put("visibleQuestionId", null);
        presentation.put("channel", null);
        snapshot.put("presentation", presentation);
        return snapshot;
    }

    public static void main(String[] args) throws Exception {
        var scope = new EventStreams.Scope("P", "S");
        var content = new AtomicInteger();
        try (var core = new CoreServer(after -> new Projects.Page(List.of(), null), "fixture", "fixture-token",
                selected -> selected.equals(scope) ? session(content.get()) : null,
                Clock.systemUTC(), 2, 4096)) {
            System.out.println(core.port());
            System.out.flush();
            while (true) {
                int action = System.in.read();
                if (action < 0) break;
                if (action == 'p') core.events().commitAndPublish(scope, content::incrementAndGet,
                        "FixtureUpdate", "T", content.get() + 1L);
                if (action == 'r') core.events().invalidate(scope);
            }
        }
    }
}
