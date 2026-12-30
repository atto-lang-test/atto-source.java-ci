package dev.oreslang.runtime;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

final class SourceStdinGuestTest {
    @TempDir Path temp;

    private int run(String body, byte[] data) throws Exception {
        var entry = Files.writeString(temp.resolve("main.atto"), "pub susp fnc main(): int { " + body + " }");
        return LinkedProgramRunner.runWithInput(entry, IsolatePolicy.developer(), RuntimePermissions.denyAll(),
                PermissionCheckMode.RUNTIME, ExecutionProfile.serverJit(), Set.of(), Map.of(),
                new ByteArrayInputStream(data), new ByteArrayOutputStream(), new ByteArrayOutputStream()).exitStatus();
    }

    @Test void typedGuestReadSeparatesBlankLineUnicodeFinalFragmentAndEof() throws Exception {
        assertEquals(42, run("""
                val first = readch stdio.in;
                if first.is_err() do return 1; fi
                val empty = (take! first).unwrap();
                if empty.is_none() || empty.unwrap() neq "" do return 2; fi
                val second = try readch stdio.in;
                if second.is_none() do return 3; fi
                val row = (take! second).unwrap();
                if row.is_err() || (take! row).unwrap().unwrap() neq "café" do return 4; fi
                val final_record = readch stdio.in;
                if final_record.is_err() do return 5; fi
                if !(take! final_record).unwrap().is_none() do return 6; fi
                return 42;
                """, "\r\ncafé".getBytes(StandardCharsets.UTF_8)));
    }

    @Test void malformedUtf8AndOverlongRecordsAreErrors() throws Exception {
        String body = "val line = readch stdio.in; if line.is_err() do return 42; fi return 0;";
        assertEquals(42, run(body, new byte[]{(byte) 0x80, '\n'}));
        assertEquals(42, run(body, "a".repeat(65537).getBytes(StandardCharsets.UTF_8)));
    }

    @Test void streamLeaseAndLosingArmCannotStealBytes() {
        Object owner = new Object();
        SourceStdin input = new SourceStdin();
        input.bind(new ByteArrayInputStream("one\ntwo\n".getBytes(StandardCharsets.UTF_8)));
        input.beginStream(owner);
        assertThrows(IllegalStateException.class, () -> input.beginRead(new Object()));
        var cancelled = input.beginRead(owner);
        assertEquals("one", cancelled.poll().text());
        assertThrows(IllegalStateException.class, () -> input.beginRead(owner));
        assertThrows(IllegalStateException.class, () -> input.endStream(owner));
        cancelled.close();
        assertThrows(IllegalStateException.class, cancelled::commit);
        var read = input.beginRead(owner);
        assertEquals("one", read.poll().text());
        assertEquals("one", read.commit().text());
        input.endStream(owner);
        var other = input.beginRead(new Object());
        assertEquals("two", other.poll().text());
        other.commit();
    }

    @Test void retrySignalsRunOnTheExistingCarrierAndAreBounded() throws Exception {
        var pool = new LocalityCarrierPool(1, 8, Thread.ofPlatform().factory());
        try {
            pool.prestartAll();
            var started = new java.util.concurrent.CountDownLatch(1);
            var release = new java.util.concurrent.CountDownLatch(1);
            pool.execute(() -> {
                started.countDown();
                try { release.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            });
            assertTrue(started.await(5, TimeUnit.SECONDS));
            var ready = pool.nextInputTick();
            assertSame(ready, pool.nextInputTick());
            assertFalse(ready.cancel(false));
            release.countDown();
            assertNull(ready.get(5, TimeUnit.SECONDS));
            assertEquals(1, pool.liveCarriers());
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
