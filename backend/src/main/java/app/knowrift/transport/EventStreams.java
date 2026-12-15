package app.knowrift.transport;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import tools.jackson.databind.json.JsonMapper;

final class EventStreams {
    private static final int MAX_SCOPES = 64;
    private static final int MAX_LISTENERS = 8;
    private static final int MAX_FRAME_BYTES = 64 * 1024;
    private static final long IDLE_MILLIS = 300_000;
    private final JsonMapper json = new JsonMapper();
    private final Map<Scope, Stream> streams = new HashMap<>();
    private final String instance;
    private final Clock clock;
    private final int countLimit;
    private final int byteLimit;

    EventStreams(String instance, Clock clock, int countLimit, int byteLimit) {
        this.instance = instance;
        this.clock = clock;
        this.countLimit = countLimit;
        this.byteLimit = byteLimit;
    }

    record Scope(String projectId, String sessionId) {}
    record Event(long id, byte[] frame) {}

    private static final class Stream {
        final String id = UUID.randomUUID().toString();
        final ArrayDeque<Event> pending = new ArrayDeque<>();
        final List<Subscription> listeners = new ArrayList<>();
        long cursor;
        long lastAccess;
        int bytes;
    }

    final class Subscription implements AutoCloseable {
        final List<Event> backlog;
        final ArrayBlockingQueue<Event> live = new ArrayBlockingQueue<>(64);
        private final Stream stream;
        private volatile boolean closed;

        private Subscription(Stream stream, long after) {
            this.stream = stream;
            backlog = stream.pending.stream().filter(event -> event.id > after).toList();
        }

        Event next() throws InterruptedException {
            return live.poll(1, TimeUnit.SECONDS);
        }

        boolean closed() { return closed; }

        @Override
        public void close() {
            synchronized (EventStreams.this) {
                closed = true;
                stream.listeners.remove(this);
                live.clear();
            }
        }
    }

    private Stream getOrCreate(Scope scope) {
        var now = clock.millis();
        streams.values().removeIf(stream -> stream.listeners.isEmpty() && now - stream.lastAccess >= IDLE_MILLIS);
        var stream = streams.get(scope);
        if (stream == null) {
            if (streams.size() == MAX_SCOPES) throw new IllegalStateException("Too many active event scopes");
            stream = new Stream();
            streams.put(scope, stream);
        }
        stream.lastAccess = now;
        return stream;
    }

    synchronized Map<String, Object> snapshot(Scope scope, Supplier<Object> session) {
        var data = session.get();
        var stream = getOrCreate(scope);
        return Map.of("coreInstanceId", instance, "streamId", stream.id, "cursor", stream.cursor,
                "session", data, "tasks", List.of());
    }

    synchronized Subscription subscribe(Scope scope, String streamId, long after, Runnable authorize) {
        authorize.run();
        var stream = streams.get(scope);
        if (stream == null || !stream.id.equals(streamId)) return null;
        var min = stream.pending.isEmpty() ? stream.cursor : stream.pending.getFirst().id - 1;
        if (after < min || after > stream.cursor) return null;
        if (stream.listeners.size() == MAX_LISTENERS) throw new IllegalStateException("Too many subscriptions");
        stream.lastAccess = clock.millis();
        var result = new Subscription(stream, after);
        stream.listeners.add(result);
        return result;
    }

    synchronized <T> T commitAndPublish(Scope scope, Supplier<T> commit, String type, String taskId, long revision) {
        var value = commit.get();
        try {
            var stream = getOrCreate(scope);
            var id = Math.incrementExact(stream.cursor);
            var body = json.writeValueAsString(Map.of("type", type, "taskId", taskId, "revision", revision,
                    "coreInstanceId", instance, "streamId", stream.id, "eventId", id,
                    "projectId", scope.projectId, "sessionId", scope.sessionId));
            var event = new Event(id, ("id: " + id + "\ndata: " + body + "\n\n")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            if (event.frame.length > Math.min(byteLimit, MAX_FRAME_BYTES)) {
                throw new IllegalStateException("Event exceeds frame capacity");
            }
            stream.pending.add(event);
            stream.cursor = id;
            stream.bytes += event.frame.length;
            while (stream.bytes > byteLimit || stream.pending.size() > countLimit) {
                stream.bytes -= stream.pending.removeFirst().frame.length;
            }
            for (var listener : List.copyOf(stream.listeners)) {
                if (!listener.live.offer(event)) listener.close();
            }
        } catch (RuntimeException error) {
            invalidate(scope);
            throw new IllegalStateException("Committed event stream invalidated", error);
        }
        return value;
    }

    synchronized void invalidate(Scope scope) {
        var stream = streams.remove(scope);
        if (stream != null) List.copyOf(stream.listeners).forEach(Subscription::close);
    }

    synchronized void close() {
        List.copyOf(streams.keySet()).forEach(this::invalidate);
    }
}
