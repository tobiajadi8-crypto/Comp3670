package server;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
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

    /**
     * @param chunkedThreshold files larger than this many bytes are sent with chunked
     *                         transfer encoding; -1 turns that off (files then always
     *                         use Content-Length). Dynamic content is always chunked.
     */
    public ServerConfig(int port, Path documentRoot, long chunkedThreshold) {
        this.port = port;
        this.documentRoot = documentRoot;
        this.chunkedThreshold = chunkedThreshold;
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

        return new ServerConfig(port, root, threshold);
    }

    public long getChunkedThreshold() {
        return chunkedThreshold;
    }

    public int getPort() {
        return port;
    }

    public Path getDocumentRoot() {
        return documentRoot;
    }
}
