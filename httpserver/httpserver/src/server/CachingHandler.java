package server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;

/**
 * Caching layer. Wraps StaticFileHandler (decorator pattern), so the parser and
 * file-serving code don't change:
 *
 *     RequestHandler h = new CachingHandler(new StaticFileHandler(config), cacheConfig);
 *
 * For a GET/HEAD of a regular file it does three things:
 *
 *  1. HTTP conditional caching (saves bandwidth):
 *     Every 200 response carries Last-Modified, ETag and Cache-Control.
 *     The browser stores the file and next time sends If-None-Match / If-Modified-Since.
 *     If the file hasn't changed we answer "304 Not Modified" with NO body.
 *
 *  2. Server-side cache (saves disk reads / time):
 *     Small files are served from FileCache (in-memory LRU) instead of disk.
 *     Big files (videos) are streamed by StaticFileHandler, but still get ETag + 304.
 *
 *  3. gzip: if the client sends "Accept-Encoding: gzip" and the file is text,
 *     we send the pre-compressed copy with "Content-Encoding: gzip".
 *
 * Everything else (POST, OPTIONS, directories without index, 403/404, Range
 * requests) goes straight to the wrapped handler.
 *
 * GET /__cache_stats shows hit/miss numbers (add ?reset to zero them between test runs).
 */
public class CachingHandler implements RequestHandler {

    public static final String STATS_PATH = "/__cache_stats";
    private static final DateTimeFormatter HTTP_DATE = DateTimeFormatter.RFC_1123_DATE_TIME;

    private final StaticFileHandler files;
    private final CacheConfig config;
    private final FileCache cache;

    public CachingHandler(StaticFileHandler files, CacheConfig config) {
        this.files = files;
        this.config = config;
        this.cache = new FileCache(config);
    }

    public FileCache getCache() {
        return cache;
    }

    @Override
    public HttpResponse handle(HttpRequest req) {
        String method = req.getMethod();
        if (!method.equals("GET") && !method.equals("HEAD")) {
            return files.handle(req); // POST, OPTIONS, ... not cacheable here
        }
        if (req.getPath().equals(STATS_PATH)) {
            return statsPage(req);
        }
        if (req.getHeader("range") != null) {
            return files.handle(req); // partial content (206) is handled elsewhere
        }

        Path file = findFile(req.getPath());
        if (file == null) {
            return files.handle(req); // let StaticFileHandler produce 301/403/404/listing
        }

        try {
            long lastModified = Files.getLastModifiedTime(file).toMillis();
            long size = Files.size(file);
            String etag = FileCache.makeEtag(lastModified, size);
            String mime = MimeTypes.forFileName(file.getFileName().toString());
            boolean useGzip = config.gzipEnabled && acceptsGzip(req) && FileCache.isCompressible(mime)
                    && size <= config.maxEntryBytes;
            String sentEtag = useGzip ? gzipEtag(etag) : etag;

            // ---- 1. Conditional request -> 304 ------------------------------------
            if (config.conditionalEnabled && notModified(req, etag, lastModified)) {
                HttpResponse res = new HttpResponse(304);
                addCacheHeaders(res, sentEtag, lastModified, useGzip);
                return res;
            }

            // ---- 2a. Big file: stream from disk, just add our headers ------------
            if (size > config.maxEntryBytes) {
                HttpResponse res = files.handle(req);
                if (res.getStatus() == 200) {
                    addCacheHeaders(res, etag, lastModified, false);
                }
                return res;
            }

            // ---- 2b. Small file: serve from the in-memory cache --------------------
            CachedFile cf = cache.get(file);
            HttpResponse res = new HttpResponse(200);
            if (useGzip && cf.gzipData() != null) {
                res.body(cf.gzipData(), cf.mimeType()).header("Content-Encoding", "gzip");
                addCacheHeaders(res, gzipEtag(cf.etag()), cf.lastModified(), true);
            } else {
                res.body(cf.data(), cf.mimeType());
                addCacheHeaders(res, cf.etag(), cf.lastModified(), useGzip);
            }
            return res;
        } catch (IOException e) {
            // e.g. file deleted between the check and the read: fall back to the normal handler
            return files.handle(req);
        }
    }

    /**
     * Maps the URL to a regular, readable file using StaticFileHandler's safe resolver
     * (so path traversal protection is shared). Returns null if StaticFileHandler should
     * deal with it instead.
     */
    private Path findFile(String urlPath) {
        Path p;
        try {
            p = files.resolveSafely(urlPath);
        } catch (SecurityException e) {
            return null; // StaticFileHandler will log it and send 403
        }
        if (p == null) {
            return null;
        }
        if (Files.isDirectory(p)) {
            if (!urlPath.endsWith("/")) {
                return null; // needs the 301 redirect
            }
            p = p.resolve("index.html");
        }
        return Files.isRegularFile(p) && Files.isReadable(p) ? p : null;
    }

    /**
     * RFC 9110 section 13.1: If-None-Match is checked first. If-Modified-Since is only
     * used when the client did NOT send If-None-Match.
     */
    static boolean notModified(HttpRequest req, String etag, long lastModifiedMs) {
        String inm = req.getHeader("if-none-match");
        if (inm != null) {
            for (String tag : inm.split(",")) {
                tag = tag.trim();
                if (tag.equals("*")) {
                    return true;
                }
                if (tag.startsWith("W/")) {
                    tag = tag.substring(2); // weak comparison is fine for GET/HEAD
                }
                if (tag.equals(etag) || tag.equals(gzipEtag(etag))) {
                    return true;
                }
            }
            return false;
        }
        String ims = req.getHeader("if-modified-since");
        if (ims != null) {
            try {
                long since = ZonedDateTime.parse(ims.trim(), HTTP_DATE).toEpochSecond();
                // HTTP dates have 1-second precision, so compare whole seconds
                return lastModifiedMs / 1000 <= since;
            } catch (DateTimeParseException e) {
                return false; // invalid date: ignore the header (RFC says so)
            }
        }
        return false;
    }

    private void addCacheHeaders(HttpResponse res, String etag, long lastModifiedMs, boolean gzipVariant) {
        res.header("Last-Modified", HTTP_DATE.format(Instant.ofEpochMilli(lastModifiedMs).atZone(ZoneOffset.UTC)));
        res.header("ETag", etag);
        res.header("Cache-Control", config.maxAgeSeconds > 0
                ? "public, max-age=" + config.maxAgeSeconds
                : "no-cache"); // no-cache = may store, but must check with us (304) every time
        if (config.gzipEnabled) {
            res.header("Vary", "Accept-Encoding"); // tells caches the body depends on this header
        }
    }

    /** The gzipped body is a different representation, so it gets a different ETag. */
    static String gzipEtag(String etag) {
        return etag.substring(0, etag.length() - 1) + "-gz\"";
    }

    /** True if Accept-Encoding lists gzip (and doesn't say gzip;q=0). */
    static boolean acceptsGzip(HttpRequest req) {
        String ae = req.getHeader("accept-encoding");
        if (ae == null) {
            return false;
        }
        for (String part : ae.toLowerCase(Locale.ROOT).split(",")) {
            String[] bits = part.trim().split(";");
            if (bits[0].trim().equals("gzip") || bits[0].trim().equals("*")) {
                for (int i = 1; i < bits.length; i++) {
                    String b = bits[i].trim().replace(" ", "");
                    if (b.equals("q=0") || b.matches("q=0\\.0*")) {
                        return false;
                    }
                }
                return true;
            }
        }
        return false;
    }

    private HttpResponse statsPage(HttpRequest req) {
        if (req.getQuery() != null && req.getQuery().contains("reset")) {
            cache.resetStats();
        }
        return new HttpResponse(200)
                .body(cache.statsText().getBytes(StandardCharsets.UTF_8), "text/plain; charset=utf-8")
                .header("Cache-Control", "no-store");
    }
}
