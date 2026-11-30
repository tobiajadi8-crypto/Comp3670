package server;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;

/**
 * Handles one client connection: read request -> handle -> write response.
 * Runs on its own thread (see HttpServer), so one slow client never blocks others.
 *
 * The loop is already shaped for persistent connections: the parser never reads
 * past the end of a request, so several requests can be read from the same stream.
 * Whether we loop again is decided in shouldKeepAlive().
 */
public class ConnectionHandler implements Runnable {

    /** How long we wait for a client to send (part of) a request before giving up. */
    public static final int READ_TIMEOUT_MS = 10_000;

    private final Socket socket;
    private final RequestHandler handler;

    public ConnectionHandler(Socket socket, RequestHandler handler) {
        this.socket = socket;
        this.handler = handler;
    }

    @Override
    public void run() {
        String client = socket.getRemoteSocketAddress().toString();
        try (Socket s = socket) {
            s.setSoTimeout(READ_TIMEOUT_MS);
            s.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = new BufferedOutputStream(s.getOutputStream());
            HttpRequestParser parser = new HttpRequestParser(in);

            boolean keepGoing = true;
            while (keepGoing) {
                long start = System.nanoTime();
                HttpRequest req;
                try {
                    req = parser.parse();
                } catch (HttpParseException e) {
                    // Bad input: answer with the right error code, then close.
                    // After a framing error we can't trust where the next request starts.
                    log(client, "<bad request>", e.getStatusCode(), start, e.getMessage());
                    HttpResponse.error(e.getStatusCode(), e.getMessage())
                            .writeTo(out, "HTTP/1.1", false, false);
                    return;
                } catch (SocketTimeoutException e) {
                    return; // client went quiet; just close
                }
                if (req == null) {
                    return; // client closed the connection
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
                boolean isHead = req.getMethod().equals("HEAD");
                res.writeTo(out, req.getVersion(), isHead, keepGoing);
                log(client, req.toString(), res.getStatus(), start, null);

                if (res.getContentLength() < 0 && !res.isChunked() && !"HTTP/1.1".equals(req.getVersion())) {
                    keepGoing = false; // body was delimited by closing the connection
                }
            }
        } catch (IOException e) {
            // Client disconnected mid-response (e.g. closed the browser tab). Not a server error.
        }
    }

    /**
     * Decides if the connection stays open after this response.
     *
     * Persistent connections are a separate part of the project. To turn them on:
     *     return req.wantsKeepAlive() && !res.forcesClose();
     * and add an idle timeout and a max-requests-per-connection limit.
     */
    protected boolean shouldKeepAlive(HttpRequest req, HttpResponse res) {
        return false;
    }

    private static void log(String client, String what, int status, long startNanos, String note) {
        double ms = (System.nanoTime() - startNanos) / 1_000_000.0;
        System.out.printf("[%s] %s -> %d (%.2f ms)%s%n", client, what, status, ms,
                note == null ? "" : " " + note);
    }
}
