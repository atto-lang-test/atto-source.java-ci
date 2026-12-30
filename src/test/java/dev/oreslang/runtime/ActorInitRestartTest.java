package dev.oreslang.runtime;

import dev.oreslang.OresLanguage;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(30)
final class ActorInitRestartTest {
    @Test void supervisorReplaysOriginalSnapshot() throws Exception {
        try (Context context = Context.newBuilder(OresLanguage.ID).build()) {
            try (var in = getClass().getResourceAsStream("/actor-init/restart.atto")) {
                String source = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                context.eval(Source.newBuilder(OresLanguage.ID, source, "restart.atto").buildLiteral());
            }
            context.enter();
            OresContext language;
            try { language = OresContext.get(null); }
            finally { context.leave(); }
            var executor = (ActorRuntime.ActorCodeExecutor) language.linkedCodeUnit("restart.atto");
            var children = new SupervisorStrategy.Children();
            var policy = IsolatePolicy.developer();
            var data = new HashMap<>(Map.of("seed", 40L));
            var spec = SupervisorStrategy.ChildSpec.source("worker", ActorRuntime.ActorKind.SHARED,
                    policy, SupervisorStrategy.Restart.PERMANENT, executor, "Counter", data);
            data.put("seed", 99L);
            var root = language.actors().spawnShared(policy, SupervisorStrategy.<Object>supervisor(
                    SupervisorStrategy.Mode.ONE_FOR_ONE, 3, Duration.ofMinutes(1), List.of(spec), children));
            root.ready().get(5, TimeUnit.SECONDS);
            var worker = children.current("worker", Object.class).orElseThrow();
            worker.send(4L);
            assertEquals(44L, worker.outputs().next().get(5, TimeUnit.SECONDS).value().value());
            worker.send(0L);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline) {
                var next = children.current("worker", Object.class).orElse(null);
                if (next != null && next != worker) {
                    next.ready().get(5, TimeUnit.SECONDS);
                    next.send(2L);
                    assertEquals(42L, next.outputs().next().get(5, TimeUnit.SECONDS).value().value());
                    root.stop();
                    assertTrue(root.awaitTermination(5, TimeUnit.SECONDS));
                    return;
                }
                Thread.sleep(2);
            }
            fail("no replacement after child failure");
        }
    }
}
