package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class ContinuationPayloadOwnershipTest {
    private static final String EXTRACT = "val envelope = take! receipt.pending;";
    private static final String SOURCE = """
            define class Receipt as
              pub val int code;
              pub val Option<Future<int>> pending;
            end
            susp fnc forward(take! Future<int> f) -> Receipt {
              return new Receipt(0, Some(take! f));
            }
            pub susp fnc main() -> int {
              val Future<int> pending = task<int> { return 42; };
              val receipt = await forward(take! pending);
              val envelope = take! receipt.pending;
              val future = (take! envelope).unwrap();
              return await future;
            }
            """;

    @Test void exactLocalTransferCanDeliverOneRealTaskResult(@TempDir Path root) throws Exception {
        Path file = Files.writeString(root.resolve("main.atto"), SOURCE);
        LinkedProgramRunner.validate(file, Map.of());
        var err = new ByteArrayOutputStream();
        assertEquals(42, LinkedProgramRunner.runWithExitStatus(file, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), new ByteArrayOutputStream(), err).exitStatus(), err.toString());
    }

    private static void reject(String source, String diagnostic) {
        var failure = assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(source));
        assertTrue(failure.getMessage().contains(diagnostic), failure::getMessage);
    }

    @Test void ordinaryCompilationInvalidatesTheOwnerIncludingOnExceptionalEdges() {
        for (String use : new String[]{
                EXTRACT + " val second = take! receipt.pending;",
                EXTRACT + " val stale = receipt.code;",
                "if receipt.code eq 0 do val other = take! receipt.pending; fi " + EXTRACT,
                "try { val other = take! receipt.pending; throw! new Error(\"stop\"); } "
                        + "catch (failure) { return receipt.code; } " + EXTRACT,
                "loop { val other = take! receipt.pending; if receipt.code eq 0 do break; fi } " + EXTRACT
        }) reject(SOURCE.replace(EXTRACT, use), "E_MOVED");
        reject(SOURCE.replace("return new Receipt", "val first = new Receipt(2, Some(take! f)); return new Receipt"),
                "E_MOVED");
        reject(SOURCE.replace(EXTRACT, "val alias = borrow! receipt; " + EXTRACT + " val n = alias.code;"),
                "E_BORROW");
        reject(SOURCE.replace("int code;", "int code; pub val Option<Future<int>> extra;")
                .replace("Receipt(0, Some", "Receipt(0, None, Some"), "E_MUTABILITY");
    }

    @Test void futuresCannotHideNonSendPayloadsOrGrantTaskTransfer() {
        for (String type : new String[]{"Result<Future<int>, Rc<int>>", "Future<Rc<int>>",
                "Result<Mutex<int>, Future<int>>", "Future<Option<Rc<int>>>", "Channel<Future<int>>"}) {
            reject("susp fnc bad(take! " + type + " value) -> int { return 0; } "
                    + "pub fnc main() -> int { return 42; }", "task-safe data");
        }
        reject(SOURCE.replace("susp fnc forward", "async fnc forward"), "task-safe data");
    }
}
