package server;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.Set;

/**
 * Handles one client connection: read request -> handle -> write response,
 * repeated while the connection is kept alive. Runs on a worker thread.
 */
public class ConnectionHandler implements Runnable {

    /** How long we wait for a client to send (part of) its first request before giving up. */
    public static final int READ_TIMEOUT_MS = 10_000;

    private final Socket socket;
    private final RequestHandler handler;
    private final boolean keepAliveEnabled;
    private final int keepAliveTimeoutMs;
    private final int maxRequests;
    /** Every live handler, so HttpServer.stop() can reach them. Null when used standalone. */
    private final Set<ConnectionHandler> liveConnections;

    /** Number of requests answered on this connection so far. */
    private int requestCount = 0;
    /** True while blocked waiting for the next request (safe to close on shutdown). */
    private volatile boolean idle = false;
    /** Set by HttpServer.stop(): finish the current response, then close. */
    private volatile boolean shuttingDown = false;

    /** Original constructor: one request per connection, no keep-alive. */
    public ConnectionHandler(Socket socket, RequestHandler handler) {
        this(socket, handler, false, READ_TIMEOUT_MS, 1, null);
    }

    public ConnectionHandler(Socket socket, RequestHandler handler, ServerConfig config,
                             Set<ConnectionHandler> liveConnections) {
        this(socket, handler, config.isKeepAliveEnabled(), config.getKeepAliveTimeoutMs(),
                config.getKeepAliveMaxRequests(), liveConnections);
    }

    private ConnectionHandler(Socket socket, RequestHandler handler, boolean keepAliveEnabled,
                              int keepAliveTimeoutMs, int maxRequests,
                              Set<ConnectionHandler> liveConnections) {
        this.socket = socket;
        this.handler = handler;
        this.keepAliveEnabled = keepAliveEnabled;
        this.keepAliveTimeoutMs = keepAliveTimeoutMs;
        this.maxRequests = maxRequests;
        this.liveConnections = liveConnections;
    }

    /** Adds this connection to the server's open-connection set when it's accepted. */
    void register() {
        if (liveConnections != null) {
            liveConnections.add(this);
        }
    }

    /** Called when the connection ends, or when the executor refuses it. */
    void unregister() {
        if (liveConnections != null) {
            liveConnections.remove(this);
        }
    }

    @Override
    public void run() {
        String client = socket.getRemoteSocketAddress().toString();
        Metrics.activeConnections.incrementAndGet();
        try (Socket s = socket) {
            s.setSoTimeout(READ_TIMEOUT_MS);
            s.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = new BufferedOutputStream(s.getOutputStream());
            HttpRequestParser parser = new HttpRequestParser(in);

            boolean keepGoing = true;
            while (keepGoing) {
                HttpRequest req;
                long start;
                idle = true;
                try {
                    if (shuttingDown && requestCount > 0) {
                        // Server is stopping: don't wait for another request
                        return;
                    }
                    req = parser.parse();
                } catch (HttpParseException e) {
                    // Bad input: answer with the right error code, then close.
                    // After a framing error we can't trust where the next request starts.
                    idle = false;
                    log(client, "<bad request>", e.getStatusCode(), System.nanoTime(), e.getMessage());
                    HttpResponse.error(e.getStatusCode(), e.getMessage())
                            .writeTo(out, "HTTP/1.1", false, false);
                    return;
                } catch (SocketTimeoutException e) {
                    return; // client went quiet (idle timeout); just close
                } finally {
                    idle = false;
                }
                if (req == null) {
                    return; // client closed the connection
                }
                start = System.nanoTime();
                requestCount++;
                Metrics.totalRequests.incrementAndGet();
                if (requestCount > 1) {
                    Metrics.keepAliveReuses.incrementAndGet();
                }

                HttpResponse res;
                try {
                    res = handler.handle(req);
                } catch (RuntimeException e) {
                    // A bug in a handler must not kill the server thread silently
                    System.err.println("[error] handler crashed on " + req + ": " + e);
                    res = HttpResponse.error(500, "Internal server error");
                }

                keepGoing = shouldKeepAlive(req, res);
                if (keepGoing && res.getContentLength() < 0 && !res.isChunked()
                        && !"HTTP/1.1".equals(req.getVersion())) {
                    keepGoing = false; // HTTP/1.0 + unknown length: closing the connection marks the end of the body
                }
                if (keepGoing) {
                    // Informational header that tells the client our limits
                    res.header("Keep-Alive", "timeout=" + (keepAliveTimeoutMs / 1000)
                            + ", max=" + (maxRequests - requestCount));
                }

                boolean isHead = req.getMethod().equals("HEAD");
                res.writeTo(out, req.getVersion(), isHead, keepGoing);
                log(client, req + " [req " + requestCount + " on conn]", res.getStatus(), start, null);

                // From now on, the wait for the next request is the idle timeout
                s.setSoTimeout(keepAliveTimeoutMs);
            }
        } catch (IOException e) {
            // Client disconnected, or shutdown closed an idle socket. Not a server error.
        } finally {
            Metrics.activeConnections.decrementAndGet();
            unregister();
        }
    }

    /** Decides if the connection stays open after this response. */
    protected boolean shouldKeepAlive(HttpRequest req, HttpResponse res) {
        return keepAliveEnabled
                && !shuttingDown
                && req.wantsKeepAlive()
                && !res.forcesClose()
                && requestCount < maxRequests;
    }

    /** Called on server shutdown: idle connections close now, busy ones after their response. */
    void beginShutdown() {
        shuttingDown = true;
        if (idle) {
            forceClose();
        }
    }

    /** Closes the socket immediately, whatever the connection is doing. */
    void forceClose() {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    private static void log(String client, String what, int status, long startNanos, String note) {
        double ms = (System.nanoTime() - startNanos) / 1_000_000.0;
        System.out.printf("[%s] %s -> %d (%.2f ms)%s%n", client, what, status, ms,
                note == null ? "" : " " + note);
    }
}
