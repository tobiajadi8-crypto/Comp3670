package server;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * An HTTP response. The body comes from an InputStream so large files are
 * streamed from disk in small blocks instead of loaded into memory.
 *
 * Two ways to frame the body:
 *  - Fixed length: "Content-Length: N", then exactly N bytes.
 *  - Chunked:      "Transfer-Encoding: chunked", then a series of
 *                  <hex size>\r\n<data>\r\n blocks ending with 0\r\n\r\n.
 *                  Used when the length isn't known up front (dynamic content),
 *                  or for large files when chunking is enabled in the config.
 */
public class HttpResponse {

    public static final String SERVER_NAME = "JavaSocketServer/1.0";
    private static final int CHUNK_SIZE = 8 * 1024;
    private static final DateTimeFormatter HTTP_DATE = DateTimeFormatter.RFC_1123_DATE_TIME;

    private final int status;
    private final Map<String, String> headers = new LinkedHashMap<>();
    private InputStream body;
    private long contentLength = -1;   // -1 = unknown
    private boolean chunked = false;

    public HttpResponse(int status) {
        this.status = status;
    }

    public int getStatus() { return status; }
    public long getContentLength() { return contentLength; }
    public Map<String, String> getHeaders() { return headers; }

    public HttpResponse header(String name, String value) {
        headers.put(name, value);
        return this;
    }

    public HttpResponse body(byte[] bytes, String contentType) {
        this.body = new ByteArrayInputStream(bytes);
        this.contentLength = bytes.length;
        headers.put("Content-Type", contentType);
        return this;
    }

    /** Body streamed from a source whose length is known (e.g. a file). */
    public HttpResponse body(InputStream stream, long length, String contentType) {
        this.body = stream;
        this.contentLength = length;
        headers.put("Content-Type", contentType);
        return this;
    }

    /** Ask for chunked framing (only honoured for HTTP/1.1 clients). */
    public HttpResponse chunked(boolean chunked) {
        this.chunked = chunked;
        return this;
    }

    public boolean isChunked() { return chunked; }

    /** Simple HTML error page, e.g. HttpResponse.error(404, "File not found"). */
    public static HttpResponse error(int status, String detail) {
        String reason = reasonPhrase(status);
        String html = "<!DOCTYPE html><html><head><title>" + status + " " + reason + "</title></head>"
                + "<body><h1>" + status + " " + reason + "</h1><p>" + escapeHtml(detail) + "</p>"
                + "<hr><address>" + SERVER_NAME + "</address></body></html>";
        return new HttpResponse(status).body(html.getBytes(StandardCharsets.UTF_8), "text/html; charset=utf-8");
    }

    /**
     * Writes the full response to the socket.
     *
     * @param out        socket output stream (should be buffered)
     * @param httpVersion version of the request we're answering, decides if chunking is allowed
     * @param headOnly   true for HEAD requests: send headers only, no body
     * @param keepAlive  whether the connection stays open after this response
     */
    public void writeTo(OutputStream out, String httpVersion, boolean headOnly, boolean keepAlive)
            throws IOException {
        boolean canChunk = "HTTP/1.1".equals(httpVersion);
        boolean useChunked = body != null && (chunked || contentLength < 0) && canChunk;

        // An HTTP/1.0 client can't read chunked framing. If we don't know the
        // length, the only way to mark the end of the body is to close the connection.
        if (body != null && !useChunked && contentLength < 0) {
            keepAlive = false;
        }

        StringBuilder head = new StringBuilder();
        head.append("HTTP/1.1 ").append(status).append(' ').append(reasonPhrase(status)).append("\r\n");
        head.append("Date: ").append(HTTP_DATE.format(ZonedDateTime.now(ZoneOffset.UTC))).append("\r\n");
        head.append("Server: ").append(SERVER_NAME).append("\r\n");
        for (Map.Entry<String, String> h : headers.entrySet()) {
            head.append(h.getKey()).append(": ").append(h.getValue()).append("\r\n");
        }
        if (useChunked) {
            head.append("Transfer-Encoding: chunked\r\n");
        } else if (contentLength >= 0) {
            head.append("Content-Length: ").append(contentLength).append("\r\n");
        } else if (body == null && status != 304 && status != 204) {
            // 304 and 204 never have a body; "Content-Length: 0" on a 304 would wrongly
            // tell the browser the cached file is empty (RFC 9110 8.6)
            head.append("Content-Length: 0\r\n");
        }
        head.append("Connection: ").append(keepAlive ? "keep-alive" : "close").append("\r\n");
        head.append("\r\n");
        out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));

        try {
            if (body != null && !headOnly) {
                if (useChunked) {
                    writeChunked(out);
                } else {
                    copy(body, out);
                }
            }
        } finally {
            if (body != null) {
                body.close();
            }
        }
        out.flush();
    }

    private void writeChunked(OutputStream out) throws IOException {
        byte[] buf = new byte[CHUNK_SIZE];
        int n;
        while ((n = body.read(buf)) > 0) {
            out.write((Integer.toHexString(n) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
            out.write(buf, 0, n);
            out.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
        }
        out.write("0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1)); // last chunk + end of trailers
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[CHUNK_SIZE];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
    }

    /** True if this response says the connection should close (lets keep-alive code check). */
    public boolean forcesClose() {
        return status == 400 || status == 413 || status == 414 || status == 431 || status == 505;
    }

    public static String reasonPhrase(int status) {
        switch (status) {
            case 200: return "OK";
            case 201: return "Created";
            case 204: return "No Content";
            case 301: return "Moved Permanently";
            case 304: return "Not Modified";
            case 400: return "Bad Request";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 408: return "Request Timeout";
            case 413: return "Content Too Large";
            case 414: return "URI Too Long";
            case 415: return "Unsupported Media Type";
            case 431: return "Request Header Fields Too Large";
            case 500: return "Internal Server Error";
            case 501: return "Not Implemented";
            case 503: return "Service Unavailable";
            case 505: return "HTTP Version Not Supported";
            default:  return "Unknown";
        }
    }

    static String escapeHtml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
