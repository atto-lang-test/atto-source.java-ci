package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class PrivateActorCopyTopologyTest {
    @Test
    void preservesRepeatedEdgesOnlyWithinEachDelivery() {
        // Trusted host observers retain the snapshots for identity comparisons.
        var left = new AtomicReference<List<?>>();
        var right = new AtomicReference<List<?>>();
        try (var runtime = new ActorRuntime()) {
            var a = runtime.<List<?>>spawnPrivate(() -> (message, ctx) -> left.set(message));
            var b = runtime.<List<?>>spawnPrivate(() -> (message, ctx) -> right.set(message));
            var child = new ArrayList<>(List.of(7));
            var equal = new ArrayList<>(child);
            var source = List.of(child, child, equal);
            a.send(source);
            b.send(source);
            child.clear();
            assertTrue(runtime.awaitAllAcceptedMailProcessed(5000));
            assertNotNull(left.get());
            assertNotNull(right.get());
            for (var received : List.of(left.get(), right.get())) {
                assertEquals(List.of(7), received.get(0));
                assertSame(received.get(0), received.get(1));
                assertNotSame(received.get(0), received.get(2));
                assertNotSame(child, received.get(0));
                assertNotSame(equal, received.get(2));
            }
            assertNotSame(left.get(), right.get());
            assertNotSame(left.get().get(0), right.get().get(0));
            assertNotSame(left.get().get(2), right.get().get(2));
        }
    }
}
