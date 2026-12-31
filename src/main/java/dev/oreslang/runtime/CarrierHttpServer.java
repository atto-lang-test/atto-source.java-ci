package dev.oreslang.runtime;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpPrincipal;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** One exchange per socket at a time. Socket operations run in bounded
 * control turns. Readiness only publishes work to existing VM carriers. */
final class CarrierHttpServer {
    private final OresVM vm;
    private final NioReadinessGroup ready;
    private final ServerSocketChannel listener;
    private final InetSocketAddress address;
    private final Consumer<HttpExchange> receive;
    private final int capacity, bodyLimit;
    private final long timeout;
    private final Set<Connection> clients = new HashSet<>();
    private final OresFuture<Void> drained = new OresFuture<>();
    private OresFuture<Integer> accepting;
    private OresFuture<Void> deadline;
    private volatile boolean stopped;

    CarrierHttpServer(OresVM vm, InetSocketAddress address, int capacity, int bodyLimit,
                      int millis, Consumer<HttpExchange> receive) throws IOException {
        this.vm = vm;
        ready = vm.nioReadiness();
        this.receive = receive;
        this.capacity = Math.min(65536, Math.max(32, 2 * capacity));
        this.bodyLimit = bodyLimit;
        timeout = TimeUnit.MILLISECONDS.toNanos(millis);
        listener = ServerSocketChannel.open();
        try {
            listener.configureBlocking(false);
            listener.bind(address, capacity);
            this.address = (InetSocketAddress) listener.getLocalAddress();
        } catch (Throwable failure) {
            listener.close();
            throw failure;
        }
    }

    int port() { return address.getPort(); }

    synchronized void start() {
        if (stopped) return;
        accepting = ready.watch(listener, SelectionKey.OP_ACCEPT);
        accepting.whenCompleteRuntime((op, error) -> {
            if (stopped) return;
            if (error == null) {
                try { vm.executeTransport(this::accept); return; }
                catch (RejectedExecutionException ignored) { }
            }
            stop(0);
        });
    }

    private void accept() {
        try {
            for (int i = 0; i < 32 && !stopped; i++) {
                SocketChannel channel = listener.accept();
                if (channel == null) break;
                Connection client;
                try {
                    channel.configureBlocking(false);
                    channel.setOption(StandardSocketOptions.TCP_NODELAY, true);
                    synchronized (this) {
                        if (stopped || clients.size() >= capacity) {
                            channel.close();
                            continue;
                        }
                        client = new Connection(channel);
                        clients.add(client);
                    }
                } catch (IOException invalid) {
                    channel.close();
                    continue;
                }
                client.read();
            }
            start();
        } catch (IOException failure) {
            if (!stopped) stop(0);
        }
    }

    OresFuture<Void> stop(int graceMillis) {
        List<Connection> snapshot;
        synchronized (this) {
            if (!stopped) {
                stopped = true;
                if (accepting != null) accepting.cancel(false);
                try { listener.close(); } catch (IOException ignored) { }
            }
            snapshot = List.copyOf(clients);
            if (graceMillis > 0 && !snapshot.isEmpty() && deadline == null) {
                deadline = ready.afterNanos(TimeUnit.MILLISECONDS.toNanos(graceMillis));
                deadline.whenCompleteRuntime((ignored, failure) -> {
                    if (!deadline.isCancelled()) stop(0);
                });
            }
        }
        for (Connection connection : snapshot) {
            if (graceMillis == 0 || !connection.serving) connection.close();
        }
        if (snapshot.isEmpty()) drained.completeFromRuntime(null);
        return drained;
    }

    private void retired(Connection connection) {
        boolean last;
        synchronized (this) {
            clients.remove(connection);
            last = stopped && clients.isEmpty();
            if (last && deadline != null) deadline.cancel(false);
        }
        if (last) drained.completeFromRuntime(null);
    }

    private final class Connection {
        private final SocketChannel channel;
        private final InetSocketAddress remote;
        private final ByteBuffer incoming = ByteBuffer.allocate(8192);
        private Http1Input decoder = new Http1Input(bodyLimit);
        private OresFuture<Integer> watch;
        private long expires = System.nanoTime() + timeout;
        private volatile boolean serving;
        private volatile boolean closed;
        private ByteBuffer output;
        private OresFuture<Void> pending;

        Connection(SocketChannel channel) throws IOException {
            this.channel = channel;
            remote = (InetSocketAddress) channel.getRemoteAddress();
        }

        void close() {
            OresFuture<Void> fail;
            synchronized (this) {
                if (closed) return;
                closed = true;
                if (watch != null) watch.cancel(false);
                try { channel.close(); } catch (IOException ignored) { }
                fail = pending;
                pending = null;
                output = null;
            }
            if (fail != null) fail.failFromRuntime(new IOException("HTTP connection closed before flush"));
            retired(this);
        }

        void publish(Runnable next) {
            try { vm.executeTransport(next); }
            catch (RejectedExecutionException stopped) { close(); }
        }

        void waitFor(int op, Runnable next) {
            OresFuture<Integer> interest;
            synchronized (this) {
                if (closed) return;
                interest = ready.watchDirection(channel, op, expires);
                watch = interest;
            }
            interest.whenCompleteRuntime((mask, failure) -> {
                if (closed) return;
                if (failure == null) publish(next);
                else close();
            });
        }

        void read() {
            if (closed || stopped) { close(); return; }
            try {
                for (int round = 0; round < 8; round++) {
                    if (incoming.position() > 0) {
                        incoming.flip();
                        Http1Input.Request request = decoder.feed(incoming);
                        incoming.compact();
                        if (request != null) {
                            serving = true;
                            decoder = null;
                            expires = System.nanoTime() + timeout;
                            if (stopped) { close(); return; }
                            receive.accept(new Exchange(this, request));
                            return;
                        }
                        if (decoder.takeContinue()) {
                            flush(ascii("HTTP/1.1 100 Continue\r\n\r\n")).whenCompleteRuntime((ignored, failure) -> {
                                if (failure == null) publish(this::read);
                                else close();
                            });
                            return;
                        }
                    }
                    int count = channel.read(incoming);
                    if (count == 0) { waitFor(SelectionKey.OP_READ, this::read); return; }
                    if (count < 0) { decoder.endOfInput(); close(); return; }
                }
                publish(this::read);
            } catch (Http1Input.Failure invalid) {
                serving = true;
                flush(ascii("HTTP/1.1 " + invalid.status() + " Bad Request\r\n"
                        + "Content-Length: 0\r\nConnection: close\r\n\r\n"))
                        .whenCompleteRuntime((ignored, failure) -> close());
            } catch (IOException | RuntimeException failure) { close(); }
        }

        void next(boolean reusable) {
            serving = false;
            if (stopped || closed || !reusable) { close(); return; }
            expires = System.nanoTime() + timeout;
            decoder = new Http1Input(bodyLimit);
            publish(this::read);
        }

        OresFuture<Void> flush(byte[] bytes) {
            OresFuture<Void> written;
            synchronized (this) {
                if (closed) return OresFuture.failed(new IOException("HTTP socket closed"));
                if (pending != null) return OresFuture.failed(new IOException("overlapping HTTP writes"));
                if (bytes.length == 0) return OresFuture.completed(null);
                pending = written = new OresFuture<>();
                output = ByteBuffer.wrap(bytes);
            }
            write();
            return written;
        }

        private void write() {
            OresFuture<Void> written = null;
            try {
                synchronized (this) {
                    if (closed || output == null) return;
                    int limit = output.limit();
                    output.limit(Math.min(limit, output.position() + 65536));
                    channel.write(output);
                    output.limit(limit);
                    if (!output.hasRemaining()) {
                        output = null;
                        written = pending;
                        pending = null;
                    }
                }
                if (written != null) written.completeFromRuntime(null);
                else waitFor(SelectionKey.OP_WRITE, this::write);
            } catch (IOException | RuntimeException failure) { close(); }
        }
    }

    private static byte[] ascii(String value) { return value.getBytes(StandardCharsets.ISO_8859_1); }

    /** In-memory request for a single admitted message. The wire buffer spans
     * at most one guest operation. The next operation waits for its drain. */
    final class Exchange extends HttpExchange {
        private final Http1Input.Request request;
        private final Connection connection;
        private final Headers headers = new Headers();
        private final InputStream input;
        private final ByteArrayOutputStream wire = new ByteArrayOutputStream(256);
        private int status = -1;
        private boolean chunked, ending;
        private long remaining;
        private final OutputStream body = new OutputStream() {
            @Override public void write(int b) throws IOException { write(new byte[] {(byte) b}); }

            @Override public void write(byte[] bytes, int offset, int length) throws IOException {
                if (length == 0) return;
                if (ending || status < 0 || (!chunked && length > remaining)
                        || length > bodyLimit || wire.size() > (long) bodyLimit + 65536 - length)
                    throw new IOException("invalid or oversized response operation");
                if (chunked) wire.writeBytes(ascii(Integer.toHexString(length) + "\r\n"));
                else remaining -= length;
                wire.write(bytes, offset, length);
                if (chunked) wire.writeBytes(ascii("\r\n"));
            }
        };

        Exchange(Connection connection, Http1Input.Request request) {
            this.connection = connection;
            this.request = request;
            input = new ByteArrayInputStream(request.body());
        }

        @Override public Headers getRequestHeaders() { return request.headers(); }
        @Override public Headers getResponseHeaders() { return headers; }
        @Override public URI getRequestURI() { return request.uri(); }
        @Override public String getRequestMethod() { return request.method(); }
        @Override public String getProtocol() { return request.protocol(); }
        @Override public int getResponseCode() { return status; }
        @Override public InputStream getRequestBody() { return input; }
        @Override public OutputStream getResponseBody() { return body; }
        @Override public InetSocketAddress getLocalAddress() { return address; }
        @Override public InetSocketAddress getRemoteAddress() { return connection.remote; }
        @Override public HttpContext getHttpContext() { return null; }
        @Override public HttpPrincipal getPrincipal() { return null; }
        @Override public Object getAttribute(String name) { return null; }
        @Override public void setAttribute(String name, Object value) { throw new UnsupportedOperationException(); }
        @Override public void setStreams(InputStream in, OutputStream out) { throw new UnsupportedOperationException(); }

        @Override public void sendResponseHeaders(int code, long length) throws IOException {
            if (status != -1 || ending) throw new IOException("HTTP headers already sent");
            status = code;
            chunked = length == 0;
            remaining = Math.max(0, length);
            if (chunked) headers.set("Transfer-Encoding", "chunked");
            else if (code != 204 && code != 304 && !headers.containsKey("Content-Length"))
                headers.set("Content-Length", Long.toString(remaining));
            if (!request.keepAlive() || stopped) headers.set("Connection", "close");
            else if ("HTTP/1.0".equals(request.protocol())) headers.set("Connection", "keep-alive");
            wire.writeBytes(ascii("HTTP/1.1 " + code + " " + reason(code) + "\r\n"));
            for (var h : headers.entrySet()) {
                for (String value : h.getValue()) {
                    if (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0
                            || h.getKey().indexOf('\r') >= 0 || h.getKey().indexOf('\n') >= 0)
                        throw new IOException("invalid response field");
                    wire.writeBytes(ascii(h.getKey() + ": " + value + "\r\n"));
                    if (wire.size() > 65536) throw new IOException("oversized response header");
                }
            }
            wire.writeBytes(ascii("\r\n"));
        }

        OresFuture<Void> flush(boolean last) {
            if (ending) return OresFuture.failed(new IOException("HTTP exchange closed"));
            ending = last;
            if (last && remaining != 0) {
                close();
                return OresFuture.failed(new IOException("HTTP body truncated"));
            }
            if (last && chunked) wire.writeBytes(ascii("0\r\n\r\n"));
            byte[] bytes = wire.toByteArray();
            wire.reset();
            return connection.flush(bytes);
        }

        void retire(boolean success) {
            if (!success) close();
            else connection.next(request.keepAlive() && !"close".equalsIgnoreCase(headers.getFirst("Connection")));
        }

        @Override public void close() {
            connection.close();
        }

        private String reason(int code) {
            return switch (code) {
                case 200 -> "OK";
                case 201 -> "Created";
                case 202 -> "Accepted";
                case 204 -> "No Content";
                case 304 -> "Not Modified";
                case 400 -> "Bad Request";
                case 401 -> "Unauthorized";
                case 403 -> "Forbidden";
                case 404 -> "Not Found";
                case 405 -> "Method Not Allowed";
                case 413 -> "Content Too Large";
                case 500 -> "Internal Server Error";
                case 503 -> "Service Unavailable";
                case 504 -> "Gateway Timeout";
                default -> "";
            };
        }
    }
}
