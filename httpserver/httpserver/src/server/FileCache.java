package server;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.GZIPOutputStream;

/**
 * Server-side in-memory LRU (Least Recently Used) file cache with a size limit.
 *
 * - LRU order: a LinkedHashMap created with accessOrder=true moves an entry to the
 *   end every time it is read, so the FIRST entry is always the least recently used.
 *   When the cache is over its byte limit we remove entries from the front.
 * - Size limit is in bytes (not number of entries), because one video and one
 *   tiny CSS file use very different amounts of memory.
 * - Invalidation: on every lookup we check the file's last-modified time and size
 *   on disk. If either changed, the old entry is dropped and the file is read again.
 * - Thread safety: many worker threads (from the thread pool) call get() at the same
 *   time. The map is only touched inside synchronized blocks. The slow part
 *   (reading the file from disk) happens OUTSIDE the lock so other threads aren't blocked.
 * - When the cache is disabled, every get() reads the file from disk again.
 *   That's the "cache off" baseline for the performance tests.
 */
public class FileCache {

    private final CacheConfig config;
    private final LinkedHashMap<Path, CachedFile> map = new LinkedHashMap<>(16, 0.75f, true);
    private long currentBytes = 0; // guarded by "this"

    // Statistics for the performance chapter (Person 5)
    private final AtomicLong hits = new AtomicLong();
    private final AtomicLong misses = new AtomicLong();
    private final AtomicLong evictions = new AtomicLong();
    private final AtomicLong invalidations = new AtomicLong();

    public FileCache(CacheConfig config) {
        this.config = config;
    }

    /** Returns the file's bytes and metadata, from memory if possible, otherwise from disk. */
    public CachedFile get(Path file) throws IOException {
        // Cheap metadata check (no file read) - tells us if a cached copy is still valid
        long lastModified = Files.getLastModifiedTime(file).toMillis();
        long size = Files.size(file);

        if (config.enabled) {
            synchronized (this) {
                CachedFile cached = map.get(file); // also marks it "most recently used"
                if (cached != null) {
                    if (cached.lastModified() == lastModified && cached.data().length == size) {
                        hits.incrementAndGet();
                        return cached;
                    }
                    // File changed on disk since we cached it: drop the stale copy
                    map.remove(file);
                    currentBytes -= cached.sizeInBytes();
                    invalidations.incrementAndGet();
                }
            }
        }

        // Miss: read from disk (outside the lock)
        misses.incrementAndGet();
        CachedFile loaded = load(file, lastModified, size);

        if (config.enabled && loaded.sizeInBytes() <= config.maxBytes) {
            synchronized (this) {
                CachedFile old = map.put(file, loaded);
                if (old != null) {
                    currentBytes -= old.sizeInBytes(); // another thread loaded it at the same time
                }
                currentBytes += loaded.sizeInBytes();
                evictIfNeeded();
            }
        }
        return loaded;
    }

    /** Remove least-recently-used entries (front of the map) until we're under the limit. */
    private void evictIfNeeded() {
        Iterator<Map.Entry<Path, CachedFile>> it = map.entrySet().iterator();
        while (currentBytes > config.maxBytes && it.hasNext()) {
            CachedFile victim = it.next().getValue();
            it.remove();
            currentBytes -= victim.sizeInBytes();
            evictions.incrementAndGet();
        }
    }

    private CachedFile load(Path file, long lastModified, long size) throws IOException {
        byte[] data = Files.readAllBytes(file);
        String mime = MimeTypes.forFileName(file.getFileName().toString());
        byte[] gz = (config.gzipEnabled && isCompressible(mime) && data.length > 256) ? gzip(data) : null;
        return new CachedFile(data, gz, lastModified, makeEtag(lastModified, size), mime);
    }

    /**
     * ETag built from last-modified time + size, written in hex.
     * Any edit to the file changes at least one of them, so the tag changes.
     * Cheap: no need to hash the whole file.
     */
    public static String makeEtag(long lastModified, long size) {
        return "\"" + Long.toHexString(lastModified) + "-" + Long.toHexString(size) + "\"";
    }

    /** Text formats shrink a lot with gzip; images/videos are already compressed. */
    static boolean isCompressible(String mime) {
        return mime.startsWith("text/") || mime.startsWith("application/json")
                || mime.startsWith("application/xml") || mime.startsWith("application/javascript")
                || mime.startsWith("image/svg+xml");
    }

    static byte[] gzip(byte[] data) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(data.length / 2 + 64);
        try (GZIPOutputStream gz = new GZIPOutputStream(bos)) {
            gz.write(data);
        }
        return bos.toByteArray();
    }

    // ---- statistics ---------------------------------------------------------

    public long hits() { return hits.get(); }
    public long misses() { return misses.get(); }
    public synchronized int entries() { return map.size(); }
    public synchronized long bytesUsed() { return currentBytes; }

    public void resetStats() {
        hits.set(0);
        misses.set(0);
        evictions.set(0);
        invalidations.set(0);
    }

    public synchronized void clear() {
        map.clear();
        currentBytes = 0;
    }

    public String statsText() {
        long h = hits.get(), m = misses.get();
        double rate = (h + m) == 0 ? 0 : 100.0 * h / (h + m);
        return String.format("cache_enabled=%s%nhits=%d%nmisses=%d%nhit_rate=%.1f%%%nevictions=%d%n"
                        + "invalidations=%d%nentries=%d%nbytes_used=%d%nmax_bytes=%d%n",
                config.enabled, h, m, rate, evictions.get(), invalidations.get(),
                entries(), bytesUsed(), config.maxBytes);
    }
}
