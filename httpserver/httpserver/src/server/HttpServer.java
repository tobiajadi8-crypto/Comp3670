package server;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.file.Paths;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Entry point. Opens a ServerSocket and runs the accept loop:
 *
 *   while running:
 *       client = serverSocket.accept()        // blocks until someone connects
 *       executor.submit(new ConnectionHandler(client, handler))
 *
 * The main thread does nothing but accept, so a new client can connect while
 * others are still being served. The ExecutorService decides how connections
 * map to threads (one per connection, a fixed pool, virtual threads...), which
 * keeps the threading choice separate from the networking code.
 *
 * Usage: java -cp out server.HttpServer [path/to/server.properties]
 */
public class HttpServer {

    private final ServerConfig config;
    private final RequestHandler handler;
    private final ExecutorService executor;
    private volatile boolean running = true;
    private ServerSocket serverSocket;

    public HttpServer(ServerConfig config, RequestHandler handler, ExecutorService executor) {
        this.config = config;
        this.handler = handler;
        this.executor = executor;
    }

    public void start() throws IOException {
        serverSocket = new ServerSocket();
        // Lets us restart the server right away without "Address already in use"
        serverSocket.setReuseAddress(true);
        serverSocket.bind(new InetSocketAddress(config.getPort()), 128); // 128 = backlog of pending connections

        System.out.println("Serving " + config.getDocumentRoot() + " on http://localhost:" + config.getPort());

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
            try {
                executor.submit(new ConnectionHandler(client, handler));
            } catch (RuntimeException e) {
                // e.g. executor rejected the task because it's overloaded
                System.err.println("[error] could not dispatch connection: " + e);
                client.close();
            }
        }
    }

    public void stop() {
        running = false;
        try {
            if (serverSocket != null) {
                serverSocket.close();
            }
        } catch (IOException ignored) {
        }
        executor.shutdown();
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
        // Simple default: one new thread per connection.
        // (Swap for Executors.newFixedThreadPool(n) for a bounded pool.)
        ExecutorService executor = Executors.newCachedThreadPool();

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
