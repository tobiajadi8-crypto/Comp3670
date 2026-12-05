package server;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;
import java.util.Properties;

/**
 * Loads server settings from a .properties file.
 *
 * Example server.properties:
 *   port=8080
 *   document_root=./www
 *   chunked_threshold_bytes=1048576   (optional, -1 = off)
 *
 * Missing keys fall back to sensible defaults, so the server still starts
 * if the config file only sets some of them.
 */
public class ServerConfig {

    public static final int DEFAULT_PORT = 8080;
    public static final String DEFAULT_DOC_ROOT = "./www";

    private final int port;
    private final Path documentRoot;
    private final long chunkedThreshold;
    /** Every key from the file, read through the getters below. */
    private final Properties props;

    /**
     * @param chunkedThreshold files larger than this many bytes are sent with chunked
     *                         transfer encoding; -1 turns that off (files then always
     *                         use Content-Length). Dynamic content is always chunked.
     */
    public ServerConfig(int port, Path documentRoot, long chunkedThreshold) {
        this(port, documentRoot, chunkedThreshold, new Properties());
    }

    public ServerConfig(int port, Path documentRoot, long chunkedThreshold, Properties props) {
        this.port = port;
        this.documentRoot = documentRoot;
        this.chunkedThreshold = chunkedThreshold;
        this.props = props;
    }

    public static ServerConfig load(Path configFile) throws IOException {
        Properties props = new Properties();
        if (Files.exists(configFile)) {
            try (InputStream in = Files.newInputStream(configFile)) {
                props.load(in);
            }
        } else {
            System.out.println("[config] " + configFile + " not found, using defaults");
        }

        int port;
        try {
            port = Integer.parseInt(props.getProperty("port", String.valueOf(DEFAULT_PORT)).trim());
        } catch (NumberFormatException e) {
            throw new IOException("Invalid port in config: " + props.getProperty("port"));
        }
        if (port < 1 || port > 65535) {
            throw new IOException("Port out of range (1-65535): " + port);
        }

        Path root = Paths.get(props.getProperty("document_root", DEFAULT_DOC_ROOT).trim());
        if (!Files.isDirectory(root)) {
            throw new IOException("document_root is not a directory: " + root.toAbsolutePath());
        }
        // Resolve to a canonical absolute path once at startup. Every requested
        // file is later checked against this path to block traversal attacks.
        root = root.toRealPath();

        long threshold;
        try {
            threshold = Long.parseLong(props.getProperty("chunked_threshold_bytes", "-1").trim());
        } catch (NumberFormatException e) {
            throw new IOException("Invalid chunked_threshold_bytes: " + props.getProperty("chunked_threshold_bytes"));
        }

        ServerConfig config = new ServerConfig(port, root, threshold, props);
        config.validate();
        return config;
    }

    /** Reads every setting once at startup, so a bad value stops the server right away. */
    private void validate() throws IOException {
        try {
            getThreadingModel();
            getThreadPoolSize();
            getQueueSize();
            isKeepAliveEnabled();
            getKeepAliveTimeoutMs();
            getKeepAliveMaxRequests();
            getShutdownGraceMs();
        } catch (IllegalArgumentException e) {
            throw new IOException(e.getMessage());
        }
    }

    // ---- Shared helpers: use these when adding your own settings ----

    public String getString(String key, String def) {
        return props.getProperty(key, def).trim();
    }

    public int getInt(String key, int def, int min, int max) {
        String raw = getString(key, String.valueOf(def));
        int value;
        try {
            value = Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid " + key + " in config: " + raw);
        }
        if (value < min || value > max) {
            throw new IllegalArgumentException(key + " out of range (" + min + "-" + max + "): " + value);
        }
        return value;
    }

    public boolean getBoolean(String key, boolean def) {
        String raw = getString(key, String.valueOf(def)).toLowerCase(Locale.ROOT);
        if (raw.equals("true")) return true;
        if (raw.equals("false")) return false;
        throw new IllegalArgumentException("Invalid " + key + " in config (true/false): " + raw);
    }

    // ---- concurrency & persistent connections ----

    /** "pool" (fixed thread pool) or "per_connection" (a new thread for every connection). */
    public String getThreadingModel() {
        String model = getString("threading_model", "pool").toLowerCase(Locale.ROOT);
        if (!model.equals("pool") && !model.equals("per_connection")) {
            throw new IllegalArgumentException("threading_model must be pool or per_connection: " + model);
        }
        return model;
    }

    /** Worker threads in pool mode. */
    public int getThreadPoolSize() {
        return getInt("thread_pool_size", 50, 1, 10_000);
    }

    /** Connections that may wait for a free worker; beyond this the server answers 503. */
    public int getQueueSize() {
        return getInt("queue_size", 100, 0, 100_000);
    }

    /** Switch for persistent connections. */
    public boolean isKeepAliveEnabled() {
        return getBoolean("keep_alive", true);
    }

    /** How long an idle connection may wait for its next request before we close it. */
    public int getKeepAliveTimeoutMs() {
        return getInt("keep_alive_timeout_ms", 5000, 100, 600_000);
    }

    /** After this many requests on one connection, the server closes it. */
    public int getKeepAliveMaxRequests() {
        return getInt("keep_alive_max_requests", 100, 1, 1_000_000);
    }

    /** On shutdown, how long to wait for in-flight requests to finish. */
    public int getShutdownGraceMs() {
        return getInt("shutdown_grace_ms", 5000, 0, 600_000);
    }


    public long getChunkedThreshold() {
        return chunkedThreshold;
    }

    public int getPort() {
        return port;
    }

    public String getBindAddress() {
        return getString("bind_address", "");
    }

    public Path getDocumentRoot() {
        return documentRoot;
    }
}
