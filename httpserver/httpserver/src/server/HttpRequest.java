package server;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * An already-parsed HTTP request. Immutable once built by HttpRequestParser.
 * Header names are stored in lower case because HTTP header names are
 * case-insensitive ("Host", "host" and "HOST" are the same header).
 */
public class HttpRequest {

    private final String method;
    private final String target;     // raw target as sent, e.g. /docs/a%20b.html?x=1
    private final String path;       // decoded path, e.g. /docs/a b.html
    private final String query;      // e.g. x=1, or null
    private final String version;    // HTTP/1.1 or HTTP/1.0
    private final Map<String, String> headers;
    private final byte[] body;

    public HttpRequest(String method, String target, String path, String query,
                       String version, Map<String, String> headers, byte[] body) {
        this.method = method;
        this.target = target;
        this.path = path;
        this.query = query;
        this.version = version;
        this.headers = Collections.unmodifiableMap(new LinkedHashMap<>(headers));
        this.body = body;
    }

    public String getMethod() { return method; }
    public String getTarget() { return target; }
    public String getPath() { return path; }
    public String getQuery() { return query; }
    public String getVersion() { return version; }
    public Map<String, String> getHeaders() { return headers; }
    public byte[] getBody() { return body; }

    public String getHeader(String name) {
        return headers.get(name.toLowerCase(Locale.ROOT));
    }

    /**
     * HTTP/1.1 connections are persistent by default unless the client sends
     * "Connection: close". HTTP/1.0 connections close unless the client sends
     * "Connection: keep-alive". (Used by the persistent-connection code.)
     */
    public boolean wantsKeepAlive() {
        String conn = getHeader("connection");
        String c = conn == null ? "" : conn.toLowerCase(Locale.ROOT);
        if ("HTTP/1.1".equals(version)) {
            return !c.contains("close");
        }
        return c.contains("keep-alive");
    }

    @Override
    public String toString() {
        return method + " " + target + " " + version;
    }
}
