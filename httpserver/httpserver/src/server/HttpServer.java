package server;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.file.Paths;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLServerSocket;

/**
 * Entry point. Opens a ServerSocket and hands each accepted connection to the
 * ExecutorService (see ConnectionExecutors).
 *
 * Usage: java -cp out server.HttpServer [path/to/server.properties]
 */
public class HttpServer {

    private final ServerConfig config;
    private final RequestHandler handler;
    private final ExecutorService executor;
    private volatile boolean running = true;
    private ServerSocket serverSocket;
    /** Open connections, so stop() can close idle ones and wait for busy ones. */
    private final Set<ConnectionHandler> liveConnections = ConcurrentHashMap.newKeySet();

    public HttpServer(ServerConfig config, RequestHandler handler, ExecutorService executor) {
        this.config = config;
        this.handler = handler;
        this.executor = executor;
    }

    public void start() throws IOException {
        serverSocket = TlsServerSocket.open(config);
        boolean tls = serverSocket instanceof SSLServerSocket;
        String bindAddress = config.getBindAddress();
        InetSocketAddress endpoint = bindAddress.isEmpty()
                ? new InetSocketAddress(config.getPort())
                : new InetSocketAddress(bindAddress, config.getPort());
        // Lets us restart the server right away without "Address already in use"
        try {
            serverSocket.setReuseAddress(true);
            serverSocket.bind(endpoint, 128); // 128 = backlog of pending connections
        } catch (IOException e) {
            serverSocket.close();
            throw e;
        }

        System.out.println("Serving " + config.getDocumentRoot() + " over "
                + (tls ? "HTTPS" : "HTTP") + " at " + serverSocket.getLocalSocketAddress());
        System.out.println("Threading: " + config.getThreadingModel()
                + (config.getThreadingModel().equals("pool")
                    ? " (" + config.getThreadPoolSize() + " workers, queue " + config.getQueueSize() + ")" : "")
                + ", keep-alive: " + (config.isKeepAliveEnabled()
                    ? "on (timeout " + config.getKeepAliveTimeoutMs() + " ms, max "
                      + config.getKeepAliveMaxRequests() + " requests)"
                    : "off"));

        while (running) {
            Socket client;
            try {
                client = serverSocket.accept();
            } catch (SocketException e) {
                if (!running) {
                    break; // stop() closed the socket
                }
                System.err.println("[error] accept failed: " + e.getMessage());
                continue;
            }
            Metrics.totalConnections.incrementAndGet();
            ConnectionHandler conn = new ConnectionHandler(client, handler, config, liveConnections);
            conn.register();
            try {
                executor.execute(conn);
            } catch (RejectedExecutionException e) {
                // Every worker is busy and the queue is full (or we're shutting down).
                conn.unregister();
                Metrics.rejectedConnections.incrementAndGet();
                rejectOverloaded(client, tls);
            }
        }
    }

    /** Rejects excess connections without running a TLS handshake on the accept loop. */
    private static void rejectOverloaded(Socket client, boolean tls) {
        try (Socket s = client) {
            if (tls) {
                return;
            }
            s.setSoTimeout(1000);
            OutputStream out = s.getOutputStream();
            long bytes = HttpResponse.error(503, "Server is busy, please retry shortly")
                    .header("Retry-After", "1")
                    .writeTo(out, "HTTP/1.1", false, false);
            ConnectionHandler.log(s.getInetAddress().getHostAddress(), "-", 503, bytes);
            out.flush();
        } catch (IOException ignored) {
        }
    }

    /** Graceful shutdown on Ctrl+C: finish in-flight requests, then close everything. */
    public void stop() {
        if (!running) {
            return;
        }
        running = false;
        System.out.println("[shutdown] stopping: no new connections, finishing "
                + liveConnections.size() + " open connection(s)...");
        try {
            if (serverSocket != null) {
                serverSocket.close();
            }
        } catch (IOException ignored) {
        }
        executor.shutdown(); // queued connections still run, but no new ones are accepted
        for (ConnectionHandler c : liveConnections) {
            c.beginShutdown();
        }
        try {
            if (!executor.awaitTermination(config.getShutdownGraceMs(), TimeUnit.MILLISECONDS)) {
                System.out.println("[shutdown] grace period over, closing "
                        + liveConnections.size() + " connection(s) by force");
                for (ConnectionHandler c : liveConnections) {
                    c.forceClose();
                }
                executor.shutdownNow();
                executor.awaitTermination(1, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        System.out.println("[shutdown] done. " + Metrics.snapshot());
    }

    public static void main(String[] args) {
        String configPath = args.length > 0 ? args[0] : "server.properties";
        ServerConfig config;
        try {
            config = ServerConfig.load(Paths.get(configPath));
        } catch (IOException e) {
            System.err.println("Could not load config: " + e.getMessage());
            System.exit(1);
            return;
        }

        CacheConfig cacheConfig;
        try {
            cacheConfig = CacheConfig.load(Paths.get(configPath));
        } catch (IOException e) {
            System.err.println("Could not load cache settings: " + e.getMessage());
            System.exit(1);
            return;
        }
        System.out.println("[cache] " + cacheConfig);
        // Caching layer wraps the static file handler (see CachingHandler)
        CachingHandler handler = new CachingHandler(new StaticFileHandler(config), cacheConfig);
        Runtime.getRuntime().addShutdownHook(new Thread(() ->
                System.out.print("[cache] final stats:\n" + handler.getCache().statsText())));
        ExecutorService executor = ConnectionExecutors.create(config);

        HttpServer server = new HttpServer(config, handler, executor);
        Runtime.getRuntime().addShutdownHook(new Thread(server::stop)); // Ctrl+C shuts down cleanly

        try {
            server.start();
        } catch (IOException e) {
            System.err.println("Server failed: " + e.getMessage());
            System.exit(1);
        }
    }
}
