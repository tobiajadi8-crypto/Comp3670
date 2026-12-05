package server;

import java.io.IOException;
import java.io.InputStream;
import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Serves files and checks paths to keep requests inside the document root. */
public class StaticFileHandler implements RequestHandler {

    private static final String ALLOW = "GET, HEAD, POST, OPTIONS";

    private final Path root;
    private final long chunkedThreshold;

    public StaticFileHandler(ServerConfig config) {
        this.root = config.getDocumentRoot();
        this.chunkedThreshold = config.getChunkedThreshold();
    }

    @Override
    public HttpResponse handle(HttpRequest req) {
        String method = req.getMethod();

        if (method.equals("OPTIONS")) {
            return new HttpResponse(204).header("Allow", ALLOW);
        }
        if (method.equals("POST")) {
            return handlePost(req);
        }
        if (!method.equals("GET") && !method.equals("HEAD")) {
            if (isKnownMethod(method)) {
                return HttpResponse.error(405, "Method " + method + " is not allowed on static files")
                        .header("Allow", ALLOW);
            }
            return HttpResponse.error(501, "Method " + method + " is not implemented");
        }

        Path file;
        try {
            file = resolveSafely(req.getPath());
        } catch (SecurityException e) {
            System.out.println("[security] blocked traversal attempt: " + req.getTarget());
            return HttpResponse.error(403, "Access outside the document root is not allowed");
        }
        if (file == null) {
            return HttpResponse.error(404, "The requested file was not found");
        }

        try {
            if (Files.isDirectory(file)) {
                // Browsers resolve relative links against the URL, so /docs must become /docs/
                if (!req.getPath().endsWith("/")) {
                    String location = req.getTarget().split("\\?", 2)[0] + "/";
                    if (req.getQuery() != null) {
                        location += "?" + req.getQuery();
                    }
                    return HttpResponse.error(301, "Moved to " + location).header("Location", location);
                }
                Path index = resolveSafely(req.getPath() + "index.html");
                if (index != null && Files.isRegularFile(index)) {
                    return serveFile(index, req);
                }
                return directoryListing(file, req.getPath());
            }
            if (!Files.isRegularFile(file)) {
                return HttpResponse.error(404, "The requested file was not found");
            }
            if (!Files.isReadable(file)) {
                return HttpResponse.error(403, "The file is not readable");
            }
            return serveFile(file, req);
        } catch (SecurityException e) {
            return HttpResponse.error(403, "Access outside the document root is not allowed");
        } catch (IOException e) {
            System.err.println("[error] I/O error serving " + req.getPath() + ": " + e.getMessage());
            return HttpResponse.error(500, "Error reading the file");
        }
    }

    /**
     * Maps a decoded URL path to a file inside the root.
     * @return the file, or null if it doesn't exist
     * @throws SecurityException if the path tries to leave the document root
     */
    Path resolveSafely(String urlPath) {
        if (urlPath.indexOf('\\') >= 0 || urlPath.indexOf(':') >= 0) {
            throw new SecurityException("backslash or colon in path");
        }
        List<String> segments = new ArrayList<>();
        for (String seg : urlPath.split("/")) {
            if (seg.isEmpty() || seg.equals(".")) {
                continue;
            }
            if (seg.equals("..")) {
                throw new SecurityException("parent directory segment");
            }
            if (seg.startsWith(".")) {
                return null; // hide dotfiles like .git, .env, .htpasswd
            }
            segments.add(seg);
        }

        Path candidate;
        try {
            candidate = root.resolve(String.join("/", segments)).normalize();
        } catch (InvalidPathException e) {
            return null;
        }
        if (!candidate.startsWith(root)) {
            throw new SecurityException("resolved outside root");
        }
        if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS) && !Files.exists(candidate)) {
            return null;
        }
        try {
            Path real = candidate.toRealPath(); // follows symlinks
            if (!real.startsWith(root)) {
                throw new SecurityException("symlink points outside root");
            }
            return real;
        } catch (IOException e) {
            return null; // e.g. broken symlink
        }
    }

    private HttpResponse handlePost(HttpRequest req) {
        if (!req.getPath().equals("/uploads")) {
            return HttpResponse.error(405, "POST is only supported at /uploads").header("Allow", "GET, HEAD, OPTIONS");
        }
        String type = req.getHeader("content-type");
        if (type == null || !type.toLowerCase(java.util.Locale.ROOT).startsWith("application/x-www-form-urlencoded")) {
            return HttpResponse.error(400, "Expected application/x-www-form-urlencoded form data");
        }
        try {
            Path uploads = root.resolve("uploads");
            Files.createDirectories(uploads);
            if (!uploads.toRealPath().startsWith(root) || Files.isSymbolicLink(uploads)) {
                return HttpResponse.error(403, "Invalid uploads directory");
            }
            Path saved = Files.createTempFile(uploads, "form-", ".txt");
            Files.write(saved, req.getBody());
            String message = "<!DOCTYPE html><html><head><title>Form received</title></head><body><h1>Form received</h1><p>Saved as "
                    + HttpResponse.escapeHtml(saved.getFileName().toString()) + "</p></body></html>";
            return new HttpResponse(200).body(message.getBytes(StandardCharsets.UTF_8), "text/html; charset=utf-8");
        } catch (IOException | SecurityException e) {
            return HttpResponse.error(500, "Could not save the form");
        }
    }

    private HttpResponse serveFile(Path file, HttpRequest req) throws IOException {
        long size = Files.size(file);
        // Without a validator check, a conditional range must fall back to a full representation.
        String range = req.getMethod().equals("GET") && req.getHeader("if-range") == null ? req.getHeader("range") : null;
        if (range != null && range.matches("bytes=\\d*-\\d*")) {
            String[] parts = range.substring(6).split("-", -1);
            try {
                long start, end;
                if (parts[0].isEmpty()) {
                    long suffix = Long.parseLong(parts[1]);
                    start = Math.max(0, size - suffix);
                    end = size - 1;
                } else {
                    start = Long.parseLong(parts[0]);
                    end = parts[1].isEmpty() ? size - 1 : Math.min(size - 1, Long.parseLong(parts[1]));
                }
                if (start >= size || start > end) {
                    return HttpResponse.error(416, "Requested range is not satisfiable").header("Content-Range", "bytes */" + size);
                }
                InputStream stream = Files.newInputStream(file);
                try {
                    long remaining = start;
                    while (remaining > 0) {
                        long skipped = stream.skip(remaining);
                        if (skipped == 0) {
                            if (stream.read() < 0) throw new IOException("File shortened");
                            skipped = 1;
                        }
                        remaining -= skipped;
                    }
                } catch (IOException e) {
                    stream.close();
                    throw e;
                }
                final long length = end - start + 1;
                InputStream limited = new FilterInputStream(stream) {
                    long left = length;
                    @Override public int read() throws IOException {
                        if (left == 0) return -1;
                        int b = in.read();
                        if (b >= 0) left--;
                        return b;
                    }
                    @Override public int read(byte[] b, int off, int len) throws IOException {
                        if (left == 0) return -1;
                        int n = in.read(b, off, (int) Math.min(len, left));
                        if (n > 0) left -= n;
                        return n;
                    }
                };
                return new HttpResponse(206).body(limited, length, MimeTypes.forFileName(file.getFileName().toString()))
                        .header("Accept-Ranges", "bytes").header("Content-Range", "bytes " + start + "-" + end + "/" + size);
            } catch (NumberFormatException ignored) {
                // Ignore malformed ranges.
            }
        }
        InputStream in = Files.newInputStream(file);
        HttpResponse res = new HttpResponse(200)
                .body(in, size, MimeTypes.forFileName(file.getFileName().toString()))
                .header("Accept-Ranges", "bytes")
                .header("Last-Modified", DateTimeFormatter.RFC_1123_DATE_TIME.format(
                        Files.getLastModifiedTime(file).toInstant().atZone(ZoneOffset.UTC)));
        if (chunkedThreshold >= 0 && size > chunkedThreshold) {
            res.chunked(true);
        }
        return res;
    }

    /**
     * Generated (dynamic) HTML page. We don't advertise a length, so the
     * response is sent chunked to HTTP/1.1 clients.
     */
    private HttpResponse directoryListing(Path dir, String urlPath) throws IOException {
        List<String> names = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path p : stream) {
                String name = p.getFileName().toString();
                if (name.startsWith(".")) {
                    continue;
                }
                names.add(Files.isDirectory(p) ? name + "/" : name);
            }
        }
        Collections.sort(names);

        String title = HttpResponse.escapeHtml("Index of " + urlPath);
        StringBuilder html = new StringBuilder();
        html.append("<!DOCTYPE html><html><head><meta charset=\"utf-8\"><title>").append(title)
            .append("</title></head><body><h1>").append(title).append("</h1><ul>");
        if (!urlPath.equals("/")) {
            html.append("<li><a href=\"../\">../</a></li>");
        }
        for (String n : names) {
            String esc = HttpResponse.escapeHtml(n);
            html.append("<li><a href=\"").append(encodeForUrl(n)).append("\">").append(esc).append("</a></li>");
        }
        html.append("</ul><hr><address>").append(HttpResponse.SERVER_NAME).append("</address></body></html>");

        byte[] bytes = html.toString().getBytes(StandardCharsets.UTF_8);
        // length -1 = unknown, which makes the response chunked
        return new HttpResponse(200).body(new ByteArrayInputStream(bytes), -1, "text/html; charset=utf-8");
    }

    private static String encodeForUrl(String name) {
        StringBuilder sb = new StringBuilder();
        for (byte b : name.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xFF;
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || "-._~/".indexOf(c) >= 0) {
                sb.append((char) c);
            } else {
                sb.append('%').append(String.format("%02X", c));
            }
        }
        return sb.toString();
    }

    private static boolean isKnownMethod(String m) {
        switch (m) {
            case "POST": case "PUT": case "DELETE": case "PATCH": case "TRACE": case "CONNECT":
                return true;
            default:
                return false;
        }
    }
}
