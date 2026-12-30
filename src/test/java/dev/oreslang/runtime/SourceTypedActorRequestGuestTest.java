package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

final class SourceTypedActorRequestGuestTest {
    @TempDir Path temporary;

    private static final String SOURCE = """
            define class Ping implements UnaryRequest<int> as
              pub val int n;
            end
            define class Probe implements UnaryRequest<bool> as
              pub val bool enabled;
            end
            define serial actor Reader receives Ping | Probe sends int | bool as
              state { let int count = 0; }
              init() using state.write {}
              receive(ActorMail<Ping | Probe> mail): void using state.read {
                val prior = self.handle_state(critical-read |s| -> s.count);
                do match mail.value over
                  on is Ping as val request -> { mail.respond_with(request.n).unwrap(); }
                  on is Probe as val request -> { mail.respond_with(request.enabled).unwrap(); }
                end
              }
            end
            pub susp fnc main() -> int {
              val reader = await spawn Reader();
              val first_pending = reader.request(new Ping(42));
              val second_pending = reader.request(new Probe(true));
              val second = await second_pending;
              val first = await first_pending;
              reader.stop();
              await reader.get_done();
              if !second.unwrap() do return 1; fi
              return first.unwrap();
            }
            """;

    private Path write(String source) throws Exception {
        return Files.writeString(temporary.resolve("main.atto"), source);
    }

    private int run(String source) throws Exception {
        return LinkedProgramRunner.runWithInput(write(source), IsolatePolicy.developer(), RuntimePermissions.denyAll(),
                PermissionCheckMode.RUNTIME, ExecutionProfile.serverJit(), Set.of(), Map.of(),
                new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream(), new ByteArrayOutputStream()).exitStatus();
    }

    @Test @Timeout(15)
    void matchedNominalRequestsReturnIndependentExactTypedReplies() throws Exception {
        assertEquals(42, run(SOURCE));
    }

    @Test @Timeout(15)
    void missingResponseSettlesReplyErrorAndNextRequestStillSucceeds() throws Exception {
        String source = SOURCE.replace("mail.respond_with(request.enabled).unwrap();", "return;")
                .replace("if !second.unwrap() do return 1; fi", "if !second.is_err() do return 1; fi");
        assertEquals(42, run(source));
    }

    @Test @Timeout(15)
    void failedTurnDiscardsAlreadyStagedReply() throws Exception {
        String source = SOURCE.replace("mail.respond_with(request.n).unwrap();",
                        "mail.respond_with(request.n).unwrap(); throw! new Error(\"fail after staging\");")
                .replace("val second_pending = reader.request(new Probe(true));", "")
                .replace("val second = await second_pending;", "")
                .replace("reader.stop();", "").replace("await reader.get_done();", "")
                .replace("if !second.unwrap() do return 1; fi", "if first.is_err() do return 42; fi")
                .replace("return first.unwrap();", "return 1;");
        assertEquals(42, run(source));
    }

    @Test @Timeout(15)
    void stoppedTargetSettlesSendError() throws Exception {
        String source = SOURCE.replace("val first_pending = reader.request(new Ping(42));",
                        "reader.stop(); await reader.get_done(); val first_pending = reader.request(new Ping(42));")
                .replace("reader.stop();\n              await reader.get_done();", "")
                .replace("if !second.unwrap() do return 1; fi", "if !second.is_err() do return 1; fi")
                .replace("return first.unwrap();", "if !first.is_err() do return 2; fi return 42;");
        assertEquals(42, run(source));
    }

    @Test void checkerRejectsBorrowEscapeWrongCorrelationAndDuplicateStage() throws Exception {
        for (String invalid : new String[]{
                SOURCE.replace("mail.respond_with(request.n).unwrap();", "val escaped = take! request; mail.respond_with(escaped.n).unwrap();"),
                SOURCE.replace("mail.respond_with(request.n).unwrap();", "mail.respond_with(true).unwrap();"),
                SOURCE.replace("mail.respond_with(request.n).unwrap();", "mail.respond_with(request.n).unwrap(); mail.respond_with(42).unwrap();"),
                SOURCE.replace("mail.respond_with(request.n).unwrap();", "val staged = mail.respond_with(request.n); staged.unwrap();"),
                SOURCE.replace("reader.request(new Ping(42))", "reader.request(42)"),
                SOURCE.replace("reader.request(new Ping(42))", "reader.send_async(new Ping(42))"),
                SOURCE.replace("pub val int n;", "pub let int n;")
        }) {
            assertThrows(IllegalArgumentException.class, () -> LinkedProgramRunner.validate(write(invalid), Map.of()), invalid);
        }
    }
}
