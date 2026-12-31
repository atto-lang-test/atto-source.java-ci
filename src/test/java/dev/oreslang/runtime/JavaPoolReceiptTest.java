package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

final class JavaPoolReceiptTest {
    @TempDir Path directory;
    @Test void explicitLayoutRequiresAllCanonicalLimitsAndKeepsUntrustedIndependent() {
        assertNull(JavaPoolReceipt.Layout.read(Map.of()));
        assertThrows(IllegalArgumentException.class, () -> JavaPoolReceipt.Layout.read(Map.of("ATTO_CONTROL_CARRIERS", "2")));
        for (String invalid : new String[]{"0", "01", "+2", " 2", "65", "abc"})
            assertThrows(IllegalArgumentException.class, () -> JavaPoolReceipt.Layout.read(Map.of(
                    "ATTO_CONTROL_CARRIERS", invalid, "ATTO_SHARED_CARRIERS", "3", "ATTO_ISOLATED_CARRIERS", "4")));
        var layout = JavaPoolReceipt.Layout.read(Map.of("ATTO_CONTROL_CARRIERS", "2", "ATTO_SHARED_CARRIERS", "3", "ATTO_ISOLATED_CARRIERS", "4"));
        assertEquals(2, layout.control());
        assertEquals(3, layout.actorConfig().sharedParallelism());
        assertEquals(4, layout.actorConfig().privateParallelism());
        assertEquals(2, layout.actorConfig().untrustedParallelism());
    }
    @Test void receiptRecordsPhysicalWorkersAndRetirementWithoutStartingColdTenant() throws Exception {
        Path file = directory.resolve("receipt.json");
        var layout = new JavaPoolReceipt.Layout(2,3,4,file);
        try (var receipt = new JavaPoolReceipt(layout)) {
            try (OresVM vm = OresVM.createCompiled(layout, receipt)) {
                var actors = vm.createActorRuntime(IsolatePolicy.developer(), layout.actorConfig(), ActorRuntime.TurnExecutor.direct());
                assertEquals(new ActorRuntime.ActorCarrierCounts(0,0,0), actors.startedActorCarriers());
                var sh = actors.<Integer>spawnShared(() -> (message, context) -> context.self().stop());
                var pr = actors.<Integer>spawn(() -> (message, context) -> context.self().stop());
                sh.send(1); pr.send(1);
                sh.done().get(5, TimeUnit.SECONDS); pr.done().get(5, TimeUnit.SECONDS);
                assertEquals(42, vm.rootScheduler().startSync(() -> 42).get(5, TimeUnit.SECONDS));
                var control = vm.executeControl(() -> {});
                control.get(5, TimeUnit.SECONDS);
            }
            receipt.write(true);
        }
        String text = Files.readString(file);
        assertTrue(text.contains("\"configured\":{\"root\":1,\"control\":2,\"shared\":3,\"isolated\":4,\"untrusted\":2}"), text);
        assertTrue(text.contains("\"started\":{\"root\":1,\"control\":2,\"shared\":1,\"isolated\":1,\"untrusted\":0}"), text);
        assertTrue(text.contains("\"drained\":true"), text);
        assertThrows(java.nio.file.FileAlreadyExistsException.class, () -> new JavaPoolReceipt(layout));
    }
}
