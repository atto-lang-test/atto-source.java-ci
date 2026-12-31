package dev.oreslang.compiler;

import dev.oreslang.runtime.LinkedProgramRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

final class StaticAotScalarProvenanceTest {
    @TempDir Path root;

    private Path source(String name, String text) throws Exception {
        return Files.writeString(root.resolve(name), text);
    }

    @Test
    void exactGuardResultAndBuiltinClockProveIntSourceWidth() throws Exception {
        Path entry = source("good.atto", """
                define actor Counter as
                  state { let int count = 0; }
                  susp receive(ActorMail<String> mail): void using state.write {
                    val int increment = 1;
                    val count = self.handle_state(critical-write |s| -> {
                      set s.count <- s.count + increment;
                      return s.count;
                    });
                    val int started = process.monotonic_ns();
                    val int ended = process.monotonic_ns();
                    val int elapsed = ended - started;
                    if count eq 1 do self.end(); fi
                    return;
                  }
                end
                """);
        assertDoesNotThrow(() -> LinkedProgramRunner.validateStaticSourceGraph(entry, Map.of()));
    }

    @Test
    void narrowerNumericCaptureCannotAttestOrdinaryIntGuardResult() throws Exception {
        Path entry = source("narrow.atto", """
                define actor Counter as
                  state { let int count = 0; }
                  susp receive(ActorMail<String> mail): void using state.write {
                    val i32 increment = 1;
                    val count = self.handle_state(critical-write |s| -> {
                      set s.count <- s.count + increment;
                      return s.count;
                    });
                    if count eq 1 do self.end(); fi
                    return;
                  }
                end
                """);
        assertThrows(RuntimeException.class, () -> LinkedProgramRunner.validateStaticSourceGraph(entry, Map.of()));
    }

    @Test
    void shadowedProcessCallCannotAttestBuiltinIntClock() throws Exception {
        Path entry = source("shadowed.atto", """
                define class Clock as
                  pub monotonic_ns(): i32 { return 1; }
                end
                pub fnc main(): void {
                  val process = new Clock();
                  val int started = process.monotonic_ns();
                  return;
                }
                """);
        assertThrows(RuntimeException.class, () -> LinkedProgramRunner.validateStaticSourceGraph(entry, Map.of()));
    }
}
