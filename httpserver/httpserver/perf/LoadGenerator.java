package perf;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Collectors;

/** Closed-loop HTTP/1.1 GET client. Each simulated client has at most one request in flight. */
public final class LoadGenerator {
    private static final int TIMEOUT_MS = 3_000;
    private static final long ERROR_PAUSE_NS = TimeUnit.MILLISECONDS.toNanos(10);
    private static final int MAX_LINE_BYTES = 16_384;
    private static final long NO_LENGTH_CHECK = -1;

    public static void main(String[] args) throws Exception {
        if (args.length < 5 || args.length > 6) {
            System.err.println("Usage: java perf.LoadGenerator URL CLIENTS WARMUP_SECONDS MEASURE_SECONDS"
                    + " keep-alive|close [EXPECTED_BYTES]");
            System.exit(2);
            return;
        }
        URI uri = URI.create(args[0]);
        if (!"http".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                || uri.getUserInfo() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("Use an HTTP URL with a host and no credentials or fragment");
        }
        int clients = bounded(args[1], 1, 1_000);
        int warmup = bounded(args[2], 0, 3_600);
        int measure = bounded(args[3], 1, 3_600);
        String connectionMode = args[4];
        if (!connectionMode.equals("keep-alive") && !connectionMode.equals("close")) {
            throw new IllegalArgumentException("Connection mode must be keep-alive or close");
        }
        long expectedBytes = args.length == 6 ? Long.parseLong(args[5]) : NO_LENGTH_CHECK;
        if (args.length == 6 && expectedBytes < 0) {
            throw new IllegalArgumentException("Expected bytes must be nonnegative");
        }
        URI ascii = URI.create(uri.toASCIIString());
        String target = ascii.getRawPath().isEmpty() ? "/" : ascii.getRawPath();
        if (ascii.getRawQuery() != null) {
            target += "?" + ascii.getRawQuery();
        }
        int port = uri.getPort() == -1 ? 80 : uri.getPort();
        InetSocketAddress endpoint = new InetSocketAddress(uri.getHost(), port);
        if (endpoint.isUnresolved() || port == 0) {
            throw new IllegalArgumentException("Invalid HTTP endpoint: " + endpoint);
        }
        byte[] request = ("GET " + target + " HTTP/1.1\r\nHost: " + ascii.getRawAuthority()
                + "\r\nConnection: " + connectionMode + "\r\nAccept-Encoding: identity\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII);
        Phase phase = new Phase(clients);
        ExecutorService executor = Executors.newFixedThreadPool(clients);
        List<Future<Results>> pending = new ArrayList<>();
        long rampNanos = TimeUnit.MILLISECONDS.toNanos(warmup == 0 ? 0 : 500);
        try {
            for (int i = 0; i < clients; i++) {
                long delay = rampNanos * i / clients;
                pending.add(executor.submit(() -> runClient(endpoint, request, connectionMode.equals("close"),
                        expectedBytes, phase, delay)));
            }
            phase.ready.await();
            phase.warmupStart = System.nanoTime();
            phase.measureStart = phase.warmupStart + TimeUnit.SECONDS.toNanos(warmup);
            phase.deadline = phase.measureStart + TimeUnit.SECONDS.toNanos(measure);
            phase.go.countDown();
            List<Results> results = new ArrayList<>();
            for (Future<Results> future : pending) {
                results.add(future.get());
            }
            printResults(results, measure);
        } finally {
            executor.shutdownNow();
        }
    }

    private static Results runClient(InetSocketAddress endpoint, byte[] request, boolean closeAfterRequest,
                                     long expectedBytes, Phase phase, long rampDelay) throws InterruptedException {
        Results results = new Results();
        byte[] buffer = new byte[8192];
        phase.ready.countDown();
        phase.go.await();
        long remainder;
        while ((remainder = phase.warmupStart + rampDelay - System.nanoTime()) > 0) {
            LockSupport.parkNanos(remainder);
            if (Thread.interrupted()) throw new InterruptedException();
        }
        try (Connection connection = new Connection()) {
            long start;
            while ((start = System.nanoTime()) < phase.deadline) {
                boolean measured = start >= phase.measureStart;
                boolean connecting = connection.socket == null;
                try {
                    if (connecting) {
                        connection.open(endpoint);
                        connecting = false;
                        if (measured) results.opened++;
                    }
                    connection.socket.getOutputStream().write(request);
                    Response response = readResponse(connection.in, buffer);
                    long finish = System.nanoTime();
                    if (measured) {
                        results.record(response, expectedBytes, finish - start, finish < phase.deadline);
                    }
                    if (closeAfterRequest || response.close) connection.close();
                } catch (IOException e) {
                    if (measured) {
                        results.errors.merge(errorLabel(e, connecting), 1L, Long::sum);
                        if (System.nanoTime() >= phase.deadline) results.afterDeadline++;
                    }
                    connection.close();
                    LockSupport.parkNanos(ERROR_PAUSE_NS);
                    if (Thread.interrupted()) throw new InterruptedException();
                }
            }
        }
        return results;
    }

    private static String errorLabel(IOException failure, boolean connecting) {
        if (failure instanceof SocketTimeoutException) {
            return connecting ? "ConnectTimeout" : "ReadTimeout";
        }
        if (failure instanceof ConnectException && failure.getMessage() != null) {
            String detail = failure.getMessage().toLowerCase(Locale.ROOT);
            if (detail.contains("refused")) return "ConnectionRefused";
            if (detail.contains("timed out")) return "ConnectTimeout";
        }
        return failure.getClass().getSimpleName();
    }

    private static Response readResponse(InputStream in, byte[] buffer) throws IOException {
        String[] statusLine = readLine(in).split(" ", 3);
        if (statusLine.length < 2 || !statusLine[0].startsWith("HTTP/1.")) {
            throw new IOException("Invalid HTTP/1.x status line");
        }
        int status = (int) parseNonnegative(statusLine[1], 10);
        boolean close = statusLine[0].equals("HTTP/1.0");
        boolean chunked = false;
        long length = -1;
        for (String line; !(line = readLine(in)).isEmpty(); ) {
            int separator = line.indexOf(':');
            if (separator < 1) throw new IOException("Invalid HTTP response header");
            String name = line.substring(0, separator).toLowerCase(Locale.ROOT);
            String value = line.substring(separator + 1).trim();
            switch (name) {
                case "content-length": length = parseNonnegative(value, 10); break;
                case "transfer-encoding":
                    if (!value.equalsIgnoreCase("chunked")) throw new IOException("Unsupported transfer encoding");
                    chunked = true;
                    break;
                case "connection":
                    for (String token : value.split(",")) {
                        if (token.trim().equalsIgnoreCase("close")) close = true;
                        if (token.trim().equalsIgnoreCase("keep-alive") && statusLine[0].equals("HTTP/1.0")) {
                            close = false;
                        }
                    }
                    break;
                default: break;
            }
        }
        if (status == 204 || status == 304) return new Response(status, 0, close);
        if (chunked) return new Response(status, drainChunks(in, buffer), close);
        if (length >= 0) {
            drain(in, buffer, length);
            return new Response(status, length, close);
        }
        long bytes = 0;
        for (int read; (read = in.read(buffer)) != -1; ) bytes += read;
        return new Response(status, bytes, true);
    }

    private static long drainChunks(InputStream in, byte[] buffer) throws IOException {
        long total = 0;
        while (true) {
            String line = readLine(in);
            int extension = line.indexOf(';');
            long size = parseNonnegative(extension < 0 ? line : line.substring(0, extension), 16);
            if (size == 0) {
                while (!readLine(in).isEmpty()) { /* Consume the trailers. */ }
                return total;
            }
            drain(in, buffer, size);
            total += size;
            if (!readLine(in).isEmpty()) throw new IOException("Missing chunk delimiter");
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream(128);
        while (line.size() < MAX_LINE_BYTES) {
            int next = in.read();
            if (next == -1) throw new EOFException("Incomplete HTTP response line");
            if (next == '\r' && in.read() == '\n') return line.toString(StandardCharsets.ISO_8859_1);
            if (next == '\r' || next == '\n') throw new IOException("Invalid HTTP response line ending");
            line.write(next);
        }
        throw new IOException("HTTP response line is too long");
    }

    private static void drain(InputStream in, byte[] buffer, long remaining) throws IOException {
        while (remaining > 0) {
            int read = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
            if (read == -1) throw new EOFException("Incomplete HTTP response body");
            remaining -= read;
        }
    }

    private static long parseNonnegative(String value, int radix) throws IOException {
        try {
            long number = Long.parseLong(value, radix);
            if (number >= 0) return number;
        } catch (NumberFormatException ignored) {
        }
        throw new IOException("Invalid HTTP response number: " + value);
    }

    private static int bounded(String value, int min, int max) {
        int number = Integer.parseInt(value);
        if (number < min || number > max) {
            throw new IllegalArgumentException("Expected " + min + " to " + max + ", got " + number);
        }
        return number;
    }

    private static void printResults(List<Results> results, int measure) {
        long[] times = results.stream().flatMap(r -> r.latencies.stream()).mapToLong(Long::longValue).sorted().toArray();
        long insideWindow = results.stream().mapToLong(r -> r.successInWindow).sum();
        long opened = results.stream().mapToLong(r -> r.opened).sum();
        long afterDeadline = results.stream().mapToLong(r -> r.afterDeadline).sum();
        Map<String, Long> errors = new TreeMap<>();
        results.forEach(r -> r.errors.forEach((key, count) -> errors.merge(key, count, Long::sum)));
        long failed = errors.values().stream().mapToLong(Long::longValue).sum();
        String errorCounts = errors.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue())
                .collect(Collectors.joining(";"));
        System.out.println("attempts,http_200,failed,http_503,success_in_window,after_deadline,new_connections,"
                + "goodput_rps,p50_ms,p95_ms,p99_ms,error_counts");
        System.out.printf(Locale.ROOT, "%d,%d,%d,%d,%d,%d,%d,%.3f,%s,%s,%s,%s%n",
                times.length + failed, times.length, failed, errors.getOrDefault("HTTP_503", 0L),
                insideWindow, afterDeadline, opened, (double) insideWindow / measure,
                percentile(times, 0.50), percentile(times, 0.95), percentile(times, 0.99), errorCounts);
    }

    private static String percentile(long[] values, double fraction) {
        if (values.length == 0) return "";
        int index = (int) Math.ceil(values.length * fraction) - 1;
        return String.format(Locale.ROOT, "%.3f", values[index] / 1_000_000.0);
    }

    private static final class Phase {
        final CountDownLatch ready;
        final CountDownLatch go = new CountDownLatch(1);
        long warmupStart;
        long measureStart;
        long deadline;

        Phase(int clients) { ready = new CountDownLatch(clients); }
    }

    private static final class Connection implements AutoCloseable {
        Socket socket;
        InputStream in;

        void open(InetSocketAddress endpoint) throws IOException {
            socket = new Socket();
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(TIMEOUT_MS);
            socket.connect(endpoint, TIMEOUT_MS);
            in = new BufferedInputStream(socket.getInputStream());
        }

        @Override
        public void close() {
            if (socket == null) return;
            try {
                socket.close();
            } catch (IOException ignored) {
            } finally {
                socket = null;
                in = null;
            }
        }
    }

    private static final class Response {
        final int status;
        final long size;
        final boolean close;

        Response(int status, long size, boolean close) {
            this.status = status;
            this.size = size;
            this.close = close;
        }
    }

    private static final class Results {
        final List<Long> latencies = new ArrayList<>();
        final Map<String, Long> errors = new TreeMap<>();
        long successInWindow;
        long afterDeadline;
        long opened;

        void record(Response response, long expectedBytes, long elapsed, boolean inWindow) {
            if (!inWindow) afterDeadline++;
            if (response.status != 200) {
                errors.merge("HTTP_" + response.status, 1L, Long::sum);
            } else if (expectedBytes != NO_LENGTH_CHECK && response.size != expectedBytes) {
                errors.merge("UnexpectedBodyLength", 1L, Long::sum);
            } else {
                latencies.add(elapsed);
                if (inWindow) successInWindow++;
            }
        }
    }
}
