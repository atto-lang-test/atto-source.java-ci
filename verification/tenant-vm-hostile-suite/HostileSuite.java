import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** The shared hostile tenant suite, run from a JVM on the shared tenant-VM core. */
public final class HostileSuite {
    private static final int REQUIRED_API_VERSION = 1;
    private static final int ROUNDS = 5;

    private record Case(String name, long op, String a, String b, int deadlineMs, List<String> status, List<String> reason, String reply) {}
    private record Reply(String status, long value) {}
    private record Opened(MemorySegment handle, String status) {}

    private final Core core;
    private final AtomicInteger failures = new AtomicInteger();
    private MemorySegment host, guest, neighbour;
    private long neighbourState = 0x5ec4e7, peer;
    private volatile boolean stop;
    private long nullChecks, collections;
    private String alwaysNull;

    private HostileSuite(Core core) { this.core = core; }

    private boolean fail(String message) {
        System.err.println("  FAIL " + message);
        failures.incrementAndGet();
        return false;
    }

    private long number(String text) {
        if (text.equals("@peer")) return peer;
        return text.startsWith("0x") ? Long.parseUnsignedLong(text.substring(2), 16) : Long.parseLong(text);
    }

    private Reply turn(MemorySegment actor, long op, long a, long b) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment input = arena.allocateFrom(ValueLayout.JAVA_LONG, op, a, b);
            MemorySegment output = arena.allocate(ValueLayout.JAVA_LONG);
            MemorySegment length = arena.allocate(ValueLayout.JAVA_INT);
            String status = core.call(host, actor, input, output, length);
            if (status.equals("Ok") && length.get(ValueLayout.JAVA_INT, 0) != 8) return new Reply("short reply", 0);
            return new Reply(status, output.get(ValueLayout.JAVA_LONG, 0));
        }
    }

    private void neighbourUnharmed(String after) {
        Reply got = turn(neighbour, 0, 1, 0);
        ++neighbourState;
        if (!got.status.equals("Ok") || got.value != neighbourState)
            fail(after + ": the neighbour got " + got + ", want state " + neighbourState);
    }

    private boolean runCase(Case c, String tenant) {
        Opened vm = core.open(host, tenant, guest, c.deadlineMs);
        if (vm.handle == null) return fail(c.name + ": open: " + vm.status);
        Opened actor = core.spawn(host, vm.handle, 0);
        if (actor.handle == null) return fail(c.name + ": spawn: " + actor.status);
        boolean ok = true;
        Reply got = turn(actor.handle, c.op, number(c.a), number(c.b));
        if (!c.status.contains(got.status)) ok = fail(c.name + ": status " + got.status + ", want " + c.status);
        boolean replyOk = switch (c.reply) {
            case "*", "-" -> true;
            case "nonzero" -> got.value != 0;
            default -> got.value == number(c.reply);
        };
        if (!replyOk) ok = fail(c.name + ": reply " + got.value + ", want " + c.reply);
        if (c.reason.equals(List.of("-"))) {
            String status = turn(actor.handle, 0, 0, 0).status;
            if (!status.equals("Ok")) ok = fail(c.name + ": the tenant should live on, got " + status);
            core.kill(host, vm.handle);
            core.waitClosed(host, vm.handle);
        } else {
            if (got.status.equals("Ok")) core.kill(host, vm.handle); // already a failure; do not wait forever
            String reason = core.waitClosed(host, vm.handle);
            if (!c.reason.contains(reason)) ok = fail(c.name + ": ended by " + reason + ", want " + c.reason);
        }
        core.free("actor", actor.handle);
        core.free("vm", vm.handle);
        return ok;
    }

    private static List<Case> readCases(String path) throws Exception {
        List<Case> cases = new ArrayList<>();
        for (String line : Files.readAllLines(Path.of(path))) {
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] c = line.split("\t", -1);
            if (c.length != 8) throw new IllegalArgumentException("bad case: " + line);
            cases.add(new Case(c[0], Long.parseLong(c[1]), c[2], c[3], Integer.parseInt(c[4]),
                    List.of(c[5].split("\\|")), List.of(c[6].split("\\|")), c[7]));
        }
        if (cases.isEmpty()) throw new IllegalArgumentException("no cases");
        return cases;
    }

    // What a busy JVM does beside the guests: collect garbage, and use SIGSEGV for null checks and safepoints.
    private void collectGarbage() {
        List<byte[]> keep = new ArrayList<>();
        while (!stop) {
            keep.add(new byte[4096]);
            if (keep.size() <= 2000) continue;
            keep.clear();
            System.gc();
            ++collections;
        }
    }
    private void takeNullChecks() {
        while (!stop) {
            try {
                nullChecks += alwaysNull.length();
                fail("a null dereference did not throw");
                return;
            } catch (NullPointerException expected) {
                ++nullChecks;
            }
        }
    }

    private int run(String guestPath, String digest, String casesPath) throws Exception {
        if (core.load(guestPath, "0".repeat(64)) != null) fail("a wrong digest was accepted");
        guest = core.load(guestPath, digest);
        host = core.hostNew(8, 1000);
        if (guest == null || host == null) throw new IllegalStateException("no guest or no host");
        MemorySegment vm = core.open(host, "neighbour", guest, 2000).handle;
        neighbour = core.spawn(host, vm, 0).handle;
        if (!turn(neighbour, 0, neighbourState, 0).equals(new Reply("Ok", neighbourState))) fail("neighbour's first turn");
        peer = turn(neighbour, 9, 0, 0).value;
        if (peer == 0) fail("neighbour's spawn");

        List<Case> cases = readCases(casesPath);
        List<Thread> noise = List.of(new Thread(this::collectGarbage), new Thread(this::takeNullChecks));
        noise.forEach(Thread::start);
        for (Case c : cases) {
            boolean ok = runCase(c, "attacker");
            System.out.printf("  %-28s %s%n", c.name, ok ? "ok" : "FAILED");
            neighbourUnharmed(c.name);
        }

        AtomicInteger running = new AtomicInteger(cases.size());
        List<Thread> attackers = cases.stream().map(c -> new Thread(() -> {
            try {
                for (int round = 0; round < ROUNDS; ++round) runCase(c, c.name + "." + round);
            } catch (Throwable thrown) {
                fail(c.name + ": " + thrown);
            } finally {
                running.decrementAndGet();
            }
        })).toList();
        attackers.forEach(Thread::start);
        int turns = 0;
        for (; running.get() != 0; ++turns) neighbourUnharmed("all at once");
        for (Thread t : attackers) t.join();
        System.out.printf("  %d attackers at once, %d rounds: the neighbour did %d correct turns meanwhile%n", cases.size(), ROUNDS, turns);

        try (Arena arena = Arena.ofConfined()) {
            String status = core.call(host, neighbour, arena.allocate(1 << 20), MemorySegment.NULL, arena.allocate(ValueLayout.JAVA_INT));
            if (!status.equals("PayloadTooLarge")) fail("large payload: " + status);
        }
        Opened badKind = core.spawn(host, vm, 1);
        if (badKind.handle != null || !badKind.status.equals("BadKind")) fail("bad kind: " + badKind.status);
        Opened twice = core.open(host, "neighbour", guest, 2000);
        if (twice.handle != null || !twice.status.equals("DuplicateTenant")) fail("duplicate tenant: " + twice.status);

        MemorySegment spinning = core.open(host, "spinning", guest, 60_000).handle;
        MemorySegment spinner = core.spawn(host, spinning, 0).handle;
        Thread caller = new Thread(() -> {
            String status = turn(spinner, 6, 0, 0).status;
            if (!status.equals("TenantFailed")) fail("the killed turn returned " + status);
        });
        caller.start();
        Thread.sleep(50);
        core.kill(host, spinning);
        String reason = core.waitClosed(host, spinning);
        if (!reason.equals("HostKill")) fail("kill: " + reason);
        caller.join();
        neighbourUnharmed("kill");

        stop = true;
        for (Thread t : noise) t.join();
        if (nullChecks == 0 || collections == 0) fail("the JVM was idle, so this run shows nothing about sharing signals");
        core.free("actor", spinner);
        core.free("vm", spinning);
        core.free("actor", neighbour);
        core.free("vm", vm);
        core.free("host", host);
        core.free("guest", guest);
        System.out.printf("  %s %s: %d forced collections and %d null dereferences meanwhile%n",
                System.getProperty("java.vm.name"), System.getProperty("java.version"), collections, nullChecks);
        System.out.println(failures.get() == 0 ? "HOSTILE_SUITE_PASS: " + cases.size() + " cases" : "HOSTILE_SUITE_FAIL: " + failures);
        return failures.get() == 0 ? 0 : 1;
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 4) {
            System.err.println("usage: LIBTENANTVM GUEST_LIBRARY SHA256 CASES_TSV");
            System.exit(2);
        }
        Core core = new Core(Path.of(args[0]).toAbsolutePath());
        if (core.apiVersion() < REQUIRED_API_VERSION) throw new IllegalStateException("libtenantvm is too old");
        System.exit(new HostileSuite(core).run(args[1], args[2], args[3]));
    }

    /** {@code TenantVmCApi.h}, version 1. */
    private static final class Core {
        private static final ValueLayout.OfInt INT = ValueLayout.JAVA_INT;
        private static final MemoryLayout POINTER = ValueLayout.ADDRESS;
        private final SymbolLookup library;
        private final MethodHandle version, hostNew, load, open, spawn, call, kill, waitClosed, statusName, reasonName;

        Core(Path path) {
            library = SymbolLookup.libraryLookup(path, Arena.global());
            version = bind("api_version", INT);
            hostNew = bind("host_new", POINTER, INT, INT);
            load = bind("guest_load", POINTER, POINTER, POINTER);
            open = bind("open_guest", POINTER, POINTER, POINTER, POINTER, INT, POINTER);
            spawn = bind("spawn", POINTER, POINTER, POINTER, INT, POINTER);
            call = bind("call", INT, POINTER, POINTER, POINTER, INT, POINTER, INT, POINTER);
            kill = bind("kill", INT, POINTER, POINTER);
            waitClosed = bind("wait_closed", INT, POINTER, POINTER);
            statusName = bind("status_name", POINTER, INT);
            reasonName = bind("reason_name", POINTER, INT);
        }
        private MethodHandle bind(String name, MemoryLayout result, MemoryLayout... arguments) {
            return Linker.nativeLinker().downcallHandle(library.find("ores_vm_c_" + name).orElseThrow(), FunctionDescriptor.of(result, arguments));
        }
        private static Object invoke(MethodHandle handle, Object... arguments) {
            try {
                return handle.invokeWithArguments(Arrays.asList(arguments));
            } catch (Throwable thrown) {
                throw new IllegalStateException(thrown);
            }
        }
        private static MemorySegment some(Object handle) {
            MemorySegment segment = (MemorySegment) handle;
            return segment.address() == 0 ? null : segment;
        }
        private static String name(MethodHandle names, Object code) {
            return ((MemorySegment) invoke(names, code)).reinterpret(64).getString(0);
        }
        int apiVersion() { return (int) invoke(version); }
        MemorySegment hostNew(int carriers, int maxVms) { return some(invoke(hostNew, carriers, maxVms)); }
        MemorySegment load(String path, String sha256) {
            try (Arena arena = Arena.ofConfined()) {
                return some(invoke(load, arena.allocateFrom(path), arena.allocateFrom(sha256)));
            }
        }
        Opened open(MemorySegment host, String tenant, MemorySegment guest, int deadlineMs) {
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment status = arena.allocate(INT);
                MemorySegment vm = some(invoke(open, host, arena.allocateFrom(tenant), guest, deadlineMs, status));
                return new Opened(vm, name(statusName, status.get(INT, 0)));
            }
        }
        Opened spawn(MemorySegment host, MemorySegment vm, int kind) {
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment status = arena.allocate(INT);
                MemorySegment actor = some(invoke(spawn, host, vm, kind, status));
                return new Opened(actor, name(statusName, status.get(INT, 0)));
            }
        }
        String call(MemorySegment host, MemorySegment actor, MemorySegment input, MemorySegment output, MemorySegment length) {
            return name(statusName, invoke(call, host, actor, input, (int) input.byteSize(), output, (int) output.byteSize(), length));
        }
        void kill(MemorySegment host, MemorySegment vm) { invoke(kill, host, vm); }
        String waitClosed(MemorySegment host, MemorySegment vm) { return name(reasonName, invoke(waitClosed, host, vm)); }
        void free(String what, MemorySegment handle) {
            invoke(Linker.nativeLinker().downcallHandle(library.find("ores_vm_c_" + what + "_free").orElseThrow(), FunctionDescriptor.ofVoid(POINTER)), handle);
        }
    }
}
