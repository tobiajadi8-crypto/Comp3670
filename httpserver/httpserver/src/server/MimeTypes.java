package server;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** Maps file extensions to Content-Type values. */
public final class MimeTypes {

    private static final Map<String, String> TYPES = new HashMap<>();
    private static final String DEFAULT = "application/octet-stream";

    static {
        // text
        TYPES.put("html", "text/html; charset=utf-8");
        TYPES.put("htm", "text/html; charset=utf-8");
        TYPES.put("css", "text/css; charset=utf-8");
        TYPES.put("js", "text/javascript; charset=utf-8");
        TYPES.put("mjs", "text/javascript; charset=utf-8");
        TYPES.put("json", "application/json");
        TYPES.put("txt", "text/plain; charset=utf-8");
        TYPES.put("csv", "text/csv; charset=utf-8");
        TYPES.put("xml", "application/xml");
        TYPES.put("md", "text/markdown; charset=utf-8");
        // images
        TYPES.put("png", "image/png");
        TYPES.put("jpg", "image/jpeg");
        TYPES.put("jpeg", "image/jpeg");
        TYPES.put("gif", "image/gif");
        TYPES.put("svg", "image/svg+xml");
        TYPES.put("ico", "image/x-icon");
        TYPES.put("webp", "image/webp");
        TYPES.put("bmp", "image/bmp");
        // audio / video
        TYPES.put("mp4", "video/mp4");
        TYPES.put("webm", "video/webm");
        TYPES.put("mp3", "audio/mpeg");
        TYPES.put("wav", "audio/wav");
        TYPES.put("ogg", "audio/ogg");
        // fonts
        TYPES.put("woff", "font/woff");
        TYPES.put("woff2", "font/woff2");
        TYPES.put("ttf", "font/ttf");
        // documents / archives
        TYPES.put("pdf", "application/pdf");
        TYPES.put("zip", "application/zip");
        TYPES.put("gz", "application/gzip");
        TYPES.put("wasm", "application/wasm");
    }

    private MimeTypes() {}

    /** Unknown types become application/octet-stream, so the browser downloads them instead of guessing. */
    public static String forFileName(String fileName) {
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) {
            return DEFAULT;
        }
        String ext = fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
        return TYPES.getOrDefault(ext, DEFAULT);
    }
}
