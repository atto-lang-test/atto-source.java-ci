package dev.oreslang;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.runtime.PermissionCheckMode;
import dev.oreslang.runtime.RuntimePermissions;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

/** Actual guest execution through the checked line provider and source-task terminal. */
@Timeout(30)
final class FunctionalLocalStreamGuestTest {
    @TempDir Path directory;
    private static final String SUPPORT = """
            define pub module support as
              pub define class Event as
                pub val String line;
                pub val String level;
              end
              pub fnc decode(String line) -> Event {
                if line eq "bad" do throw! new Error("decode failed"); fi
                if line eq "skip" do return new Event(line, "skip"); fi
                return new Event(line, "keep");
              }
              pub susp fnc lookup(take! Event event) -> Event {
                if event.level eq "skip" do throw! new Error("filter ran too late"); fi
                await process.sleep_async(1);
                return take! event;
              }
              pub fnc encode(take! Event row) -> String { return row.line; }
            end
            """;
    private static final String PLAN = """
            import module support from "./support.atto";
            import namespace stream from std.stream;
            susp fnc run(String level) -> int {
              val input = stdio.in.stream();
              val output = input
                |> stream.map(|line| -> support.decode(line))
                |> stream.filter(|event| -> event.level eq level)
                |> stream.map_async(susp |event| -> { return await support.lookup(take! event); })
                |> stream.map(|row| -> support.encode(take! row));
              await stream.write_lines(output, stdio.out);
              return 0;
            }
            """;

    private record Run(int exit, String stdout, String stderr) { }

    private Run execute(String main, String input) throws Exception {
        Files.writeString(directory.resolve("support.atto"), SUPPORT);
        Path program = directory.resolve("main.atto");
        Files.writeString(program, PLAN + main);
        var policy = IsolatePolicy.developer();
        var output = new ByteArrayOutputStream();
        var error = new ByteArrayOutputStream();
        var result = LinkedProgramRunner.runWithInput(program, policy,
                RuntimePermissions.fromCapabilities(policy.capabilities()), PermissionCheckMode.COMPILE,
                ExecutionProfile.serverJit(), Set.of(), Map.of(),
                new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), output, error);
        return new Run(result.exitStatus(), output.toString(StandardCharsets.UTF_8),
                error.toString(StandardCharsets.UTF_8));
    }

    @Test void onePullPerOutputFilterBeforeAwaitAndEmptyLineIsData() throws Exception {
        Run result = execute("""
                pub susp fnc main() -> int {
                  val status = await run("keep");
                  val eof = readch stdio.in;
                  if eof.is_err() do return 1; fi
                  if (take! eof).unwrap().is_some() do return 2; fi
                  return status + 42;
                }
                """, "alpha\nskip\n\nomega");
        assertEquals(42, result.exit(), result.stderr());
        assertEquals("alpha\n\nomega\n", result.stdout());
    }

    @Test void ordinaryCallbackFaultReleasesTerminalLeaseAndKeepsNextUnreadLine() throws Exception {
        Run result = execute("""
                pub susp fnc main() -> int {
                  val failed = trap! await run("keep");
                  if failed.is_ok() do return 1; fi
                  val next = readch stdio.in;
                  if next.is_err() do return 2; fi
                  val line = (take! next).unwrap();
                  if line.is_none() do return 3; fi
                  if (take! line).unwrap() neq "next" do return 4; fi
                  return 42;
                }
                """, "bad\nnext\n");
        assertEquals(42, result.exit(), result.stderr());
        assertEquals("", result.stdout());
    }
}
