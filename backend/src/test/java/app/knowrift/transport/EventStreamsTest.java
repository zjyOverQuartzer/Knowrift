package app.knowrift.transport;

import static org.junit.jupiter.api.Assertions.*;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(10)
class EventStreamsTest {
    private static final EventStreams.Scope SCOPE = new EventStreams.Scope("P", "S");

    @Test void closesSubscriptionsOnInvalidateAndReleasesListenerCapacity() throws Exception {
        var streams = new EventStreams("core", Clock.systemUTC(), 16, 64 * 1024);
        var snapshot = streams.snapshot(SCOPE, () -> java.util.Map.of("sessionId", "S"));
        String streamId = String.valueOf(snapshot.get("streamId"));
        var subscriptions = new ArrayList<EventStreams.Subscription>();
        for (int i = 0; i < 8; i++) {
            var subscription = streams.subscribe(SCOPE, streamId, 0, () -> {});
            assertNotNull(subscription);
            assertFalse(subscription.closed());
            subscriptions.add(subscription);
        }
        assertThrows(IllegalStateException.class, () -> streams.subscribe(SCOPE, streamId, 0, () -> {}));

        // Closing one listener returns its slot immediately.
        subscriptions.get(0).close();
        assertTrue(subscriptions.get(0).closed());
        var replacement = streams.subscribe(SCOPE, streamId, 0, () -> {});
        assertNotNull(replacement);
        subscriptions.add(replacement);
        assertThrows(IllegalStateException.class, () -> streams.subscribe(SCOPE, streamId, 0, () -> {}));

        streams.commitAndPublish(SCOPE, () -> 1, "Updated", "T", 1);
        var first = subscriptions.get(1).next();
        assertNotNull(first);
        assertEquals(1, first.id());
        // Closing the subscription clears queued events so a blocked reader wakes with no event.
        subscriptions.get(1).close();
        assertNull(subscriptions.get(1).next());

        streams.invalidate(SCOPE);
        for (var subscription : subscriptions) assertTrue(subscription.closed(), "listener must be closed after invalidate");
        assertNull(streams.subscribe(SCOPE, streamId, 0, () -> {}), "invalidated stream id cannot be reused");
        var fresh = streams.snapshot(SCOPE, () -> java.util.Map.of("sessionId", "S"));
        assertNotEquals(streamId, fresh.get("streamId"));
        assertEquals(0L, fresh.get("cursor"));
    }

    @Test void closeInvalidatesEveryScopeAndRejectsOldStreamIds() {
        var streams = new EventStreams("core", Clock.systemUTC(), 16, 64 * 1024);
        var other = new EventStreams.Scope("Q", "S");
        var first = streams.snapshot(SCOPE, () -> java.util.Map.of());
        var second = streams.snapshot(other, () -> java.util.Map.of());
        var a = streams.subscribe(SCOPE, String.valueOf(first.get("streamId")), 0, () -> {});
        var b = streams.subscribe(other, String.valueOf(second.get("streamId")), 0, () -> {});
        streams.close();
        assertTrue(a.closed());
        assertTrue(b.closed());
        assertNull(streams.subscribe(SCOPE, String.valueOf(first.get("streamId")), 0, () -> {}));
        assertNull(streams.subscribe(other, String.valueOf(second.get("streamId")), 0, () -> {}));
        var reopened = streams.snapshot(SCOPE, () -> java.util.Map.of());
        assertNotEquals(first.get("streamId"), reopened.get("streamId"));
        // All eight listeners are available again after a full close.
        List<EventStreams.Subscription> renewed = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            var subscription = streams.subscribe(SCOPE, String.valueOf(reopened.get("streamId")), 0, () -> {});
            assertNotNull(subscription);
            renewed.add(subscription);
        }
        assertThrows(IllegalStateException.class,
                () -> streams.subscribe(SCOPE, String.valueOf(reopened.get("streamId")), 0, () -> {}));
        streams.close();
        for (var subscription : renewed) assertTrue(subscription.closed());
    }
}
