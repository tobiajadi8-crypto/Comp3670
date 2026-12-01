package server;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * Caching settings, read from the same server.properties file as ServerConfig.
 *
 *   cache_enabled=true              in-memory file cache on/off (for the "cache on vs off" experiment)
 *   cache_max_bytes=52428800        total memory the cache may use (50 MB)
 *   cache_max_entry_bytes=2097152   files bigger than this (e.g. videos) are streamed, never cached (2 MB)
 *   cache_max_age_seconds=60        value for "Cache-Control: max-age=..."
 *   conditional_enabled=true        304 Not Modified support on/off
 *   gzip_enabled=true               gzip text files when the client sends Accept-Encoding: gzip
 */
public class CacheConfig {

    public final boolean enabled;
    public final long maxBytes;
    public final long maxEntryBytes;
    public final int maxAgeSeconds;
    public final boolean conditionalEnabled;
    public final boolean gzipEnabled;

    public CacheConfig(boolean enabled, long maxBytes, long maxEntryBytes, int maxAgeSeconds,
                       boolean conditionalEnabled, boolean gzipEnabled) {
        this.enabled = enabled;
        this.maxBytes = maxBytes;
        this.maxEntryBytes = maxEntryBytes;
        this.maxAgeSeconds = maxAgeSeconds;
        this.conditionalEnabled = conditionalEnabled;
        this.gzipEnabled = gzipEnabled;
    }

    /** Defaults used when a key is missing from the file. */
    public static CacheConfig defaults() {
        return new CacheConfig(true, 50L * 1024 * 1024, 2L * 1024 * 1024, 60, true, true);
    }

    public static CacheConfig load(Path configFile) throws IOException {
        Properties p = new Properties();
        if (Files.exists(configFile)) {
            try (InputStream in = Files.newInputStream(configFile)) {
                p.load(in);
            }
        }
        CacheConfig d = defaults();
        try {
            return new CacheConfig(
                    bool(p, "cache_enabled", d.enabled),
                    Long.parseLong(p.getProperty("cache_max_bytes", "" + d.maxBytes).trim()),
                    Long.parseLong(p.getProperty("cache_max_entry_bytes", "" + d.maxEntryBytes).trim()),
                    Integer.parseInt(p.getProperty("cache_max_age_seconds", "" + d.maxAgeSeconds).trim()),
                    bool(p, "conditional_enabled", d.conditionalEnabled),
                    bool(p, "gzip_enabled", d.gzipEnabled));
        } catch (NumberFormatException e) {
            throw new IOException("Invalid number in cache settings: " + e.getMessage());
        }
    }

    private static boolean bool(Properties p, String key, boolean def) {
        return Boolean.parseBoolean(p.getProperty(key, String.valueOf(def)).trim());
    }

    @Override
    public String toString() {
        return "cache=" + (enabled ? "on" : "off") + ", max=" + maxBytes / 1024 + " KB"
                + ", maxEntry=" + maxEntryBytes / 1024 + " KB, max-age=" + maxAgeSeconds + "s"
                + ", 304=" + (conditionalEnabled ? "on" : "off") + ", gzip=" + (gzipEnabled ? "on" : "off");
    }
}
