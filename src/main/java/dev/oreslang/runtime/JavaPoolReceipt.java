package dev.oreslang.runtime;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** Host-only, opt-in physical carrier observation for the compiled launcher. */
final class JavaPoolReceipt implements AutoCloseable {
    static final String CONTROL = "control", ROOT = "root", SHARED = "shared", PRIVATE = "isolated", UNTRUSTED = "untrusted";
    record Layout(int control, int shared, int isolated, Path receipt) {
        private static final List<String> ENV = List.of("ATTO_CONTROL_CARRIERS", "ATTO_SHARED_CARRIERS", "ATTO_ISOLATED_CARRIERS");
        static Layout read(Map<String, String> environment) {
            String path = environment.get("ATTO_SCHEDULER_RECEIPT");
            long specified = ENV.stream().filter(environment::containsKey).count();
            if (specified == 0 && path == null) return null;
            if (specified != ENV.size()) throw new IllegalArgumentException("all three ATTO carrier limits are required");
            int control = count(environment.get(ENV.get(0))), shared = count(environment.get(ENV.get(1))), isolated = count(environment.get(ENV.get(2)));
            if (control + shared + isolated > 64) throw new IllegalArgumentException("ATTO carrier budget exceeds 64");
            if (path != null && (!Path.of(path).isAbsolute() || path.isBlank()))
                throw new IllegalArgumentException("ATTO_SCHEDULER_RECEIPT must be an absolute path");
            return new Layout(control, shared, isolated, path == null ? null : Path.of(path));
        }
        private static int count(String value) {
            if (value == null || !value.matches("[1-9][0-9]?") || Integer.parseInt(value) > 64)
                throw new IllegalArgumentException("ATTO carrier limits must be canonical decimal counts 1..64");
            return Integer.parseInt(value);
        }
        ActorRuntime.DispatcherConfig actorConfig() {
            return new ActorRuntime.DispatcherConfig(isolated, shared, 64, 16_384, 2);
        }
    }

    private static final ThreadLocal<Worker> CURRENT = new ThreadLocal<>();
    private final Map<String, Pool> pools = new LinkedHashMap<>();
    private final OutputStream output;
    private final long callerId = Thread.currentThread().threadId();
    private boolean written;

    JavaPoolReceipt(Layout layout) throws IOException {
        pools.put(ROOT, new Pool(1));
        pools.put(CONTROL, new Pool(layout.control()));
        pools.put(SHARED, new Pool(layout.shared()));
        pools.put(PRIVATE, new Pool(layout.isolated()));
        pools.put(UNTRUSTED, new Pool(2));
        output = Files.newOutputStream(layout.receipt(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    }
    Pool pool(String name) { return pools.get(name); }

    static final class Pool {
        private final int configured;
        private final ConcurrentHashMap<Long, Worker> workers = new ConcurrentHashMap<>();
        private final AtomicInteger running = new AtomicInteger(), peak = new AtomicInteger();
        Pool(int configured) { this.configured = configured; }
        void register() {
            Thread thread = Thread.currentThread();
            if (thread.isVirtual()) throw new IllegalStateException("virtual thread cannot register as a carrier");
            Worker worker = new Worker(this, thread.threadId());
            if (workers.putIfAbsent(worker.id, worker) != null || CURRENT.get() != null)
                throw new IllegalStateException("duplicate physical carrier registration");
            CURRENT.set(worker);
        }
        void enter() {
            Worker worker = CURRENT.get();
            if (worker == null || worker.pool != this) throw new IllegalStateException("foreign physical carrier");
            worker.work++;
            int count = running.incrementAndGet();
            peak.accumulateAndGet(count, Math::max);
        }
        void leave() { running.decrementAndGet(); }
        void retire() {
            Worker worker = CURRENT.get();
            if (worker == null || worker.pool != this) throw new IllegalStateException("foreign carrier retirement");
            worker.retired = true;
            CURRENT.remove();
        }
    }
    private static final class Worker {
        final Pool pool;
        final long id;
        long work, ioPolls, dataSegments, continuationSegments;
        boolean retired;
        Worker(Pool pool, long id) { this.pool = pool; this.id = id; }
    }
    static void poll() { Worker worker = CURRENT.get(); if (worker != null) worker.ioPolls++; }
    static void actorSegment(boolean wake) {
        Worker worker = CURRENT.get();
        if (worker != null) { if (wake) worker.continuationSegments++; else worker.dataSegments++; }
    }
    void write(boolean joined) throws IOException {
        if (written) throw new IllegalStateException("scheduler receipt already written");
        written = true;
        boolean drained = joined;
        Map<String, Object> configured = new LinkedHashMap<>(), started = new LinkedHashMap<>(), entries = new LinkedHashMap<>();
        for (var entry : pools.entrySet()) {
            Pool pool = entry.getValue();
            List<Worker> workers = pool.workers.values().stream().sorted(java.util.Comparator.comparingLong(w -> w.id)).toList();
            configured.put(entry.getKey(), pool.configured);
            started.put(entry.getKey(), workers.size());
            drained &= pool.running.get() == 0 && workers.stream().allMatch(w -> w.retired);
            List<Object> carriers = new ArrayList<>();
            for (Worker w : workers) carriers.add(Map.of("id", w.id, "work_items", w.work, "io_polls", w.ioPolls,
                    "data_segments", w.dataSegments, "continuation_segments", w.continuationSegments, "retired", w.retired));
            entries.put(entry.getKey(), Map.of("carrier_ids", workers.stream().map(w -> w.id).toList(), "carriers", carriers,
                    "work_items", workers.stream().mapToLong(w -> w.work).sum(), "io_polls", workers.stream().mapToLong(w -> w.ioPolls).sum(),
                    "data_segments", workers.stream().mapToLong(w -> w.dataSegments).sum(), "continuation_segments", workers.stream().mapToLong(w -> w.continuationSegments).sum(),
                    "running", pool.running.get(), "peak_running", pool.peak.get()));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("topology", "split-root-control-shared-coarse-isolated");
        result.put("carrier_id_kind", "jvm_platform_thread_id");
        result.put("configured", configured);
        result.put("started", started);
        result.put("pools", entries);
        result.put("caller_thread_id", callerId);
        result.put("auxiliary", Map.of("watchdog_started", ActorTurnWatchdog.monitorStarted(), "physical_stop", "bounded_virtual_threads", "actor_scheduler_close", "virtual_threads", "native_reapers", "shutdown_only_when_native"));
        result.put("drained", drained);
        output.write((json(result) + "\n").getBytes(StandardCharsets.UTF_8));
    }
    private static String json(Object value) {
        if (value instanceof String text) return "\"" + text + "\""; // only fixed host labels
        if (value instanceof Map<?, ?> map) return "{" + map.entrySet().stream().map(e -> json(e.getKey()) + ":" + json(e.getValue())).collect(java.util.stream.Collectors.joining(",")) + "}";
        if (value instanceof List<?> list) return "[" + list.stream().map(JavaPoolReceipt::json).collect(java.util.stream.Collectors.joining(",")) + "]";
        return value.toString();
    }
    @Override public void close() throws IOException { output.close(); }
}
