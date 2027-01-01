package dev.oreslang.runtime;

import dev.oreslang.compiler.ActorImageCli;
import dev.oreslang.compiler.HttpReceiveAotCompiler;
import dev.oreslang.runtime.deploy.AttoDeployEndpointV1;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.io.IOException;
import java.net.Socket;
import java.net.StandardProtocolFamily;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.UnixDomainSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * HTTP workers under load, and an operator who changes their code through the
 * control socket: with the real atto-deploy if ATTO_DEPLOY names it, else with
 * the same requests.
 */
@Timeout(180)
@DisabledOnOs(OS.WINDOWS)
final class AttoPoolDeployV1Test {
    private static final int WORKERS = 4;
    private static final String COUNT = "let int count = 0;";

    /** Answers with how many requests this worker has had, and says which version it is. */
    private static String counter(String state, String next, String version, int status) {
        return """
                define actor Counter as
                  state { %s }
                  susp receive(ActorMail<String> mail): void using state.read, state.write {
                    val request = http.claim(mail.value);
                    val int count = self.handle_state(critical-write |s| -> {
                      set s.count <- %s;
                      return s.count;
                    });
                    val body = await request.body_text();
                    request.set_header("X-Version", "%s");
                    await request.respond(%d, "text/plain", to_string(count));
                    return;
                  }
                end
                """.formatted(state, next, version, status);
    }

    private static final Map<String, String> SOURCES = Map.of(
            "v1", counter(COUNT, "s.count + 1", "v1", 200),
            "v2", counter(COUNT, "s.count + 1", "v2", 200),
            "one-way", counter(COUNT + " let int step = 1;", "s.count + s.step", "one-way", 200),
            "unwell", counter(COUNT, "s.count + 1", "unwell", 503),
            // Overflows in each worker that has counted something.
            "crash", counter(COUNT, "s.count + 9223372036854775807", "crash", 200),
            "serial", counter(COUNT, "s.count + 1", "serial", 200).replace("define actor", "define serial actor"),
            "other", counter(COUNT, "s.count + 1", "other", 200).replace("actor Counter", "actor Other"));

    private record Answer(int status, String version, String body) { }

    private final SharedCodeImageStore store = new SharedCodeImageStore();
    private final ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer());
    private final NativeHttp http = new NativeHttp(runtime);
    private final HttpClient client = HttpClient.newHttpClient();
    private final List<NativeHttp.Server> servers = new ArrayList<>();
    /** Every answer, and those since the last look at the versions. */
    private final Queue<Answer> all = new ConcurrentLinkedQueue<>(), answers = new ConcurrentLinkedQueue<>();
    private final List<Thread> senders = new ArrayList<>(), acceptors = new ArrayList<>();
    private Path root;
    private URLClassLoader loader;
    private NativeHttp.Handler pool;
    private AttoPoolDeployTargetV1 target;
    private AttoDeployEndpointV1 endpoint;
    private Thread control;
    private volatile boolean stop, quiet;
    private volatile Throwable failure;
    private Path socket;

    @BeforeEach void start() throws Exception {
        // Short, because a socket path may have about 100 bytes, and private to this user.
        root = Files.createTempDirectory(Path.of("/tmp"), "atto-pool-", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        socket = root.resolve("ctl");
        Path entry = root.resolve("main.atto"), classes = root.resolve("classes");
        Files.writeString(entry, SOURCES.get("v1"));
        var generated = HttpReceiveAotCompiler.compile(entry, "Counter", Map.of(), classes);
        loader = new URLClassLoader(new URL[]{classes.toUri().toURL()}, getClass().getClassLoader());
        var v1 = (ActorRuntime.ActorCodeExecutor) loader.loadClass(generated.binaryName())
                .getMethod("install", SharedCodeImageStore.class, NativeHttp.class).invoke(null, store, http);
        pool = http.handler(v1, "Counter", ActorRuntime.ActorKind.SHARED).pooled(WORKERS);
        target = new AttoPoolDeployTargetV1(http, pool, store, Duration.ofMillis(300));
        assertThrows(IllegalStateException.class, () -> pool.upgrade(v1, Duration.ofSeconds(1)), "only the target changes the code");
        listen();
        endpoint = AttoDeployEndpointV1.open(socket);
        assertTrue(endpoint.add("workers", "Counter", target));
        control = new Thread(() -> {
            try {
                while (!stop) endpoint.poll(100);
            } catch (Throwable broken) {
                failure = broken;
            }
        }, "control");
        control.start();
    }

    @AfterEach void end() throws Exception {
        quiet = true;
        for (Thread sender : senders) sender.join();
        stop = true;
        control.join();
        endpoint.close();
        http.close();
        for (Thread acceptor : acceptors) acceptor.join();
        client.close();
        runtime.close();
        store.close();
        loader.close();
        try (var files = Files.walk(root)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
        }
        assertNull(failure);
    }

    private NativeHttp.Server listen() {
        NativeHttp.Server server = http.listen("127.0.0.1", 0, 64, 1024, 10_000);
        servers.add(server);
        Thread acceptor = new Thread(() -> {
            try {
                while (true) pool.dispatch((NativeHttp.Exchange) server.accept().get());
            } catch (Throwable broken) {
                if (!stop) failure = broken;
            }
        }, "acceptor-" + servers.size());
        acceptors.add(acceptor);
        acceptor.start();
        return server;
    }

    private Answer get(NativeHttp.Server server) throws Exception {
        var response = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/"))
                .timeout(Duration.ofSeconds(20)).build(), HttpResponse.BodyHandlers.ofString());
        return new Answer(response.statusCode(), response.headers().firstValue("X-Version").orElse("none"), response.body());
    }

    /** Requests to every listener until the test ends. */
    private void load() {
        for (int i = 0; i < 6; i++) {
            NativeHttp.Server server = servers.get(i % servers.size());
            Thread sender = new Thread(() -> {
                try {
                    while (!quiet) {
                        Answer answer = get(server);
                        all.add(answer);
                        answers.add(answer);
                    }
                } catch (Throwable broken) {
                    failure = broken;
                }
            }, "sender-" + i);
            senders.add(sender);
            sender.start();
        }
    }

    private void until(String what, BooleanSupplier ready) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!ready.getAsBoolean()) {
            assertNull(failure);
            assertTrue(System.nanoTime() < deadline, () -> what + ": " + ask("inspect") + target.problem());
            Thread.sleep(5);
        }
    }

    /** Which versions answer now, after enough requests to have asked every worker. */
    private Set<String> versions() throws Exception {
        answers.clear();
        until("answers", () -> answers.size() >= 200);
        // Those from before the clear() are out of the way after the first few.
        return answers.stream().skip(50).map(Answer::version).collect(Collectors.toCollection(TreeSet::new));
    }

    // ---- The operator ----

    private String ask(String... fields) {
        try (SocketChannel connection = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            connection.connect(UnixDomainSocketAddress.of(socket));
            ByteBuffer request = ByteBuffer.wrap(("atto-deploy-control/1\t" + String.join("\t", fields) + "\n").getBytes(StandardCharsets.UTF_8));
            while (request.hasRemaining()) connection.write(request);
            String reply = new String(Channels.newInputStream(connection).readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(reply.endsWith("end\n"), reply);
            return reply;
        } catch (IOException gone) {
            throw new AssertionError(gone);
        }
    }

    private String field(String key) {
        return ask("inspect").lines().filter(line -> line.startsWith(key + "\t")).reduce((first, last) -> last)
                .map(line -> line.substring(key.length() + 1)).orElse("");
    }

    /** One command of atto-deploy. It must exit with {@code code}. */
    private String operate(int code, String verb, String... options) throws Exception {
        int actual;
        String text;
        String command = System.getenv("ATTO_DEPLOY");
        if (command != null && !command.isEmpty()) {
            List<String> line = new ArrayList<>(List.of(command, verb, "--socket", socket.toString(), "--cohort", "workers"));
            line.addAll(List.of(options));
            Process run = new ProcessBuilder(line).redirectErrorStream(true).start();
            text = new String(run.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            actual = run.waitFor();
        } else {
            Map<String, String> option = IntStream.range(0, options.length / 2).boxed().collect(Collectors.toMap(i -> options[2 * i], i -> options[2 * i + 1]));
            boolean cancels = verb.equals("rollback") && Set.of("running", "rolling-back").contains(field("canary"));
            List<String> rest = switch (verb) {
                case "stage" -> List.of(option.get("--sha256"), option.get("--image"));
                case "traffic" -> List.of(option.get("--percent") + "00");
                case "rollback" -> List.of("0");
                case "canary" -> List.of(Arrays.stream(option.get("--steps").split(",")).map(step -> step + "00").collect(Collectors.joining(",")),
                        option.get("--samples") + "," + option.get("--step-timeout") + "000,0");
                default -> List.of();
            };
            text = cancels ? cancel() : raw(switch (verb) {
                case "rollback" -> "traffic";
                case "canary" -> "canary-start";
                default -> verb;
            }, rest);
            actual = text.startsWith("atto-deploy-control/1\t0\t") ? 0 : 1;
            if (verb.equals("canary") && actual == 0) {
                while (Set.of("running", "rolling-back").contains(text = field("canary"))) Thread.sleep(20);
                actual = text.equals("promoted") ? 0 : 1;
            }
        }
        assertEquals(code, actual, verb + " " + String.join(" ", options) + "\n" + text);
        return text;
    }

    private String cancel() {
        String[] id = issue();
        return ask("canary-cancel", "workers", id[0], id[1]);
    }

    private String[] issue() {
        String operation = ask("issue", "workers").lines().filter(line -> line.startsWith("operation\t")).findFirst().orElseThrow();
        return operation.substring("operation\t".length()).split(":");
    }

    /** One numbered request at the current epoch. */
    private String raw(String verb, List<String> rest) {
        String[] id = issue();
        List<String> request = new ArrayList<>(List.of(verb, "workers", id[0], id[1], field("epoch")));
        request.addAll(rest);
        return ask(request.toArray(String[]::new));
    }

    /** The version as an image file, and its SHA-256. */
    private String[] image(String name) throws Exception {
        Path entry = root.resolve(name + ".atto"), image = root.resolve(name + ".image");
        Files.deleteIfExists(image);
        Files.writeString(entry, SOURCES.get(name));
        return new String[]{image.toString(), ActorImageCli.build(entry, name.equals("other") ? "Other" : "Counter", Map.of(), image)};
    }

    private String stage(int code, String name) throws Exception {
        String[] image = image(name);
        return operate(code, "stage", "--image", image[0], "--sha256", image[1]);
    }

    private void unloaded() throws Exception { until("the image is unloaded", () -> field("images").equals("0")); }

    // ---- Tests ----

    @Test void anOperatorChangesTheCodeOfWorkersUnderLoad() throws Exception {
        listen();
        for (int i = 0; i < 2 * WORKERS; i++) all.add(get(servers.get(i % 2)));
        assertEquals(2 * WORKERS, pool.created());
        load();
        assertEquals(Set.of("v1"), versions());

        String[] v2 = image("v2");
        assertTrue(operate(1, "stage", "--image", v2[0], "--sha256", image("unwell")[1]).contains("INVALID_ARTIFACT"), "another file than promised");
        assertTrue(stage(1, "serial").contains("INCOMPATIBLE"));
        assertTrue(stage(1, "other").contains("INCOMPATIBLE"));

        stage(0, "v2");
        assertEquals(Set.of("v1"), versions());
        operate(0, "traffic", "--percent", "25");
        until("a quarter of the workers", () -> members().equals("8 2 0 0"));
        assertEquals(Set.of("v1", "v2"), versions());
        operate(0, "rollback");
        operate(0, "abort");
        unloaded();
        assertEquals(Set.of("v1"), versions());

        stage(0, "v2");
        operate(0, "canary", "--steps", "25,50,100", "--samples", "50", "--step-timeout", "60");
        assertEquals(Set.of("v2"), versions());
        assertEquals("promoted", field("canary"));
        assertEquals(v2[1], field("stable"));
        assertEquals("1", field("images"));
        assertTrue(stage(1, "v2").contains("INCOMPATIBLE"), "it runs already");

        quiet = true;
        for (Thread sender : senders) sender.join();
        assertNull(failure);
        assertEquals(2 * WORKERS, pool.created(), "no worker was replaced");
        // Each worker has counted 1, 2, 3 and so on. So no count is more frequent than the one before it.
        TreeMap<Integer, Integer> counts = new TreeMap<>();
        for (Answer answer : all) {
            assertEquals(200, answer.status());
            counts.merge(Integer.parseInt(answer.body()), 1, Integer::sum);
        }
        assertEquals(2 * WORKERS, counts.firstEntry().getValue());
        assertEquals(counts.size(), counts.lastKey(), "a count is missing");
        int before = 2 * WORKERS;
        for (int now : counts.values()) {
            assertTrue(now <= before, "a worker lost its state: " + counts);
            before = now;
        }
        System.out.println("PASS atto-deploy of HTTP workers, " + all.size() + " requests, "
                + (System.getenv("ATTO_DEPLOY") == null ? "protocol only" : "real command"));
    }

    /** All workers, those meant for the candidate, and how many of either version do not run it yet. */
    private String members() {
        return List.of("members", "on_candidate", "stable_unhealthy", "candidate_unhealthy").stream()
                .map(this::field).collect(Collectors.joining(" "));
    }

    @Test void aVersionThatAnswersWithErrorsIsRolledBack() throws Exception { rolledBack("unwell", 503, 0); }

    @Test void aVersionThatCrashesIsRolledBack() throws Exception { rolledBack("crash", 500, 1); }

    private void rolledBack(String bad, int status, int crashes) throws Exception {
        for (int i = 0; i < WORKERS; i++) get(servers.getFirst());
        load();
        stage(0, bad);
        // One worker of four, so at most the requests that it has at that moment see it.
        operate(1, "canary", "--steps", "25,100", "--samples", "1000000", "--step-timeout", "60");
        assertEquals("rolled-back", field("canary"));
        unloaded();
        assertTrue(answers.stream().anyMatch(answer -> answer.status() == status), "the bad version was tried");
        assertEquals(Set.of("v1"), versions());
        assertTrue(answers.stream().skip(50).allMatch(answer -> answer.status() == 200));
        // A second worker can be on its way to the version at the moment the first one crashes.
        long replaced = pool.created() - WORKERS;
        assertTrue(replaced >= crashes && replaced <= 2 * crashes, "replaced " + replaced);
        stage(0, "v2");
        operate(0, "canary", "--steps", "50,100", "--samples", "20", "--step-timeout", "60");
        assertEquals(Set.of("v2"), versions());
    }

    @Test void aVersionWithoutAWayBackTakesAllTrafficOrNone() throws Exception {
        load();
        stage(0, "one-way");
        assertTrue(operate(1, "canary", "--steps", "100", "--samples", "1", "--step-timeout", "60").contains("ROLLBACK_UNAVAILABLE"));
        assertTrue(operate(1, "traffic", "--percent", "50").contains("ROLLBACK_UNAVAILABLE"));
        assertEquals(Set.of("v1"), versions());
        operate(0, "traffic", "--percent", "100");
        until("all workers", () -> members().equals("4 4 0 0"));
        assertTrue(operate(1, "rollback").contains("ROLLBACK_UNAVAILABLE"));
        operate(0, "promote");
        assertEquals(Set.of("one-way"), versions());
        // Workers of a new listener start on it.
        assertEquals(new Answer(200, "one-way", "1"), get(listen()));
    }

    @Test void aHeldCanaryWaitsForTheOperatorAndCanBeCancelled() throws Exception {
        load();
        stage(0, "v2");
        assertTrue(raw("canary-start", List.of("2500,10000", "10,60000,0,held")).contains("\tOK\n"));
        until("the first step is done", () -> field("canary_waiting").equals("1"));
        assertEquals("1/2", field("canary_step"));
        assertEquals(Set.of("v1", "v2"), versions());
        assertTrue(raw("canary-continue", List.of()).contains("\tOK\n"));
        until("the second step is done", () -> field("canary_step").equals("2/2") && field("canary_waiting").equals("1"));
        assertEquals(Set.of("v2"), versions());
        operate(0, "rollback");
        until("it is rolled back", () -> field("canary").equals("rolled-back"));
        unloaded();
        assertEquals(Set.of("v1"), versions());
    }

    /** A request in progress holds up its own worker, and only until it is done. */
    @Test void aBusyWorkerIsTriedAgain() throws Exception {
        NativeHttp.Server server = servers.getFirst();
        for (int i = 0; i < WORKERS; i++) get(server);
        try (Socket slow = new Socket("127.0.0.1", server.port())) {
            slow.setSoTimeout(20_000);
            slow.getOutputStream().write("POST / HTTP/1.1\r\nHost: test\r\nContent-Length: 4\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            slow.getOutputStream().flush();
            until("a worker has the request", () -> http.unclaimedTransfers() == 0);
            Thread.sleep(200);
            load();
            stage(0, "v2");
            operate(0, "traffic", "--percent", "100");
            until("the others", () -> members().equals("4 4 0 1") && target.problem() != null);
            assertTrue(operate(1, "promote").contains("BUSY"));
            slow.getOutputStream().write("body".getBytes(StandardCharsets.US_ASCII));
            slow.getOutputStream().flush();
            String reply = new String(slow.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(reply.startsWith("HTTP/1.1 200") && reply.toLowerCase().contains("x-version: v1"), reply);
        }
        until("the last one", () -> members().equals("4 4 0 0"));
        operate(0, "promote");
        assertEquals(Set.of("v2"), versions());
        assertNull(target.problem());
        assertEquals(WORKERS, pool.created());
    }

    /** Without requests there are no workers, and nothing shows that the version is good. */
    @Test void aCanaryWithoutTrafficIsNotPromoted() throws Exception {
        stage(0, "v2");
        operate(1, "canary", "--steps", "100", "--samples", "1", "--step-timeout", "1");
        assertEquals("rolled-back", field("canary"));
    }
}
