package server;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Parses HTTP/1.1 requests (RFC 9112) straight from a socket's InputStream.
 *
 * Message layout:
 *   request-line   = method SP request-target SP HTTP-version CRLF
 *   header-field   = field-name ":" OWS field-value OWS CRLF   (repeated)
 *   CRLF                                                       (blank line)
 *   [ message body ]   length from Content-Length or chunked encoding
 *
 * Design notes:
 *  - Reads byte-by-byte from a buffered stream and never reads past the end
 *    of the current request, so the next request on a persistent
 *    (keep-alive) connection is left untouched in the stream.
 *  - Every part has a hard size limit, so a malicious or broken client
 *    cannot make the server use unbounded memory.
 *  - Any problem becomes an HttpParseException carrying the right status
 *    code. The parser never crashes the connection thread on bad input.
 */
public class HttpRequestParser {

    // Limits (similar in spirit to the defaults of Apache / nginx)
    public static final int MAX_REQUEST_LINE = 8 * 1024;
    public static final int MAX_HEADER_LINE = 8 * 1024;
    public static final int MAX_HEADERS = 100;
    public static final int MAX_BODY = 10 * 1024 * 1024;
    private static final int MAX_LEADING_BLANK_LINES = 10;

    private final InputStream in;

    /** @param in should be buffered (e.g. BufferedInputStream) because we read one byte at a time. */
    public HttpRequestParser(InputStream in) {
        this.in = in;
    }

    /**
     * Reads and parses one request.
     *
     * @return the request, or null if the client closed the connection cleanly
     *         before sending anything (normal at the end of a keep-alive session).
     */
    public HttpRequest parse() throws IOException, HttpParseException {
        // ---- 1. Request line --------------------------------------------------
        // RFC 9112 2.2: servers SHOULD ignore at least one empty line before the request line.
        String requestLine;
        int blanks = 0;
        while (true) {
            requestLine = readLine(MAX_REQUEST_LINE, 414, "Request line too long");
            if (requestLine == null) {
                return null; // clean EOF
            }
            if (!requestLine.isEmpty()) {
                break;
            }
            if (++blanks > MAX_LEADING_BLANK_LINES) {
                throw new HttpParseException(400, "Too many empty lines before request");
            }
        }

        String[] parts = requestLine.split(" ", -1);
        if (parts.length != 3) {
            throw new HttpParseException(400, "Malformed request line: expected 'METHOD TARGET VERSION'");
        }
        String method = parts[0];
        String target = parts[1];
        String version = parts[2];

        if (!isToken(method)) {
            throw new HttpParseException(400, "Invalid method");
        }
        if (!version.matches("HTTP/\\d\\.\\d")) {
            throw new HttpParseException(400, "Malformed HTTP version");
        }
        if (!version.equals("HTTP/1.1") && !version.equals("HTTP/1.0")) {
            throw new HttpParseException(505, "HTTP version not supported: " + version);
        }
        if (target.isEmpty()) {
            throw new HttpParseException(400, "Empty request target");
        }

        // ---- 2. Headers -------------------------------------------------------
        Map<String, String> headers = new LinkedHashMap<>();
        int count = 0;
        while (true) {
            String line = readLine(MAX_HEADER_LINE, 431, "Header line too long");
            if (line == null) {
                throw new HttpParseException(400, "Connection closed in the middle of headers");
            }
            if (line.isEmpty()) {
                break; // blank line = end of headers
            }
            if (++count > MAX_HEADERS) {
                throw new HttpParseException(431, "Too many headers");
            }
            if (line.charAt(0) == ' ' || line.charAt(0) == '\t') {
                // Obsolete line folding (RFC 9112 5.2): must be rejected or unfolded. We reject.
                throw new HttpParseException(400, "Obsolete header line folding not allowed");
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                throw new HttpParseException(400, "Malformed header (no colon): " + abbreviate(line));
            }
            String name = line.substring(0, colon);
            if (!isToken(name)) {
                // also catches "Name : value" (whitespace before colon), which RFC 9112 forbids
                throw new HttpParseException(400, "Invalid header name: " + abbreviate(name));
            }
            String value = line.substring(colon + 1).trim();
            String key = name.toLowerCase(Locale.ROOT);

            if (key.equals("content-length") && headers.containsKey(key)
                    && !headers.get(key).equals(value)) {
                throw new HttpParseException(400, "Conflicting Content-Length headers");
            }
            // Repeated headers are combined with a comma (RFC 9110 5.3)
            headers.merge(key, value, (a, b) -> key.equals("content-length") ? a : a + ", " + b);
        }

        if (version.equals("HTTP/1.1") && !headers.containsKey("host")) {
            throw new HttpParseException(400, "HTTP/1.1 request is missing the Host header");
        }

        // ---- 3. Request target -> path + query ------------------------------
        String rawPath;
        String query = null;
        if (target.equals("*")) {
            if (!method.equals("OPTIONS")) {
                throw new HttpParseException(400, "'*' target only allowed with OPTIONS");
            }
            rawPath = "*";
        } else {
            String t = target;
            // absolute-form: GET http://host:port/path HTTP/1.1 (used by proxies)
            String lower = t.toLowerCase(Locale.ROOT);
            if (lower.startsWith("http://") || lower.startsWith("https://")) {
                int slash = t.indexOf('/', t.indexOf("//") + 2);
                t = slash < 0 ? "/" : t.substring(slash);
            }
            if (!t.startsWith("/")) {
                throw new HttpParseException(400, "Request target must start with '/'");
            }
            int q = t.indexOf('?');
            if (q >= 0) {
                query = t.substring(q + 1);
                t = t.substring(0, q);
            }
            int frag = t.indexOf('#'); // clients should never send this, but be safe
            if (frag >= 0) {
                t = t.substring(0, frag);
            }
            rawPath = t;
        }
        String path = rawPath.equals("*") ? "*" : percentDecode(rawPath);

        // ---- 4. Body ----------------------------------------------------------
        byte[] body = readBody(headers);

        return new HttpRequest(method, target, path, query, version, headers, body);
    }

    private byte[] readBody(Map<String, String> headers) throws IOException, HttpParseException {
        String te = headers.get("transfer-encoding");
        String cl = headers.get("content-length");

        if (te != null && cl != null) {
            // Both present is a classic request-smuggling trick. Refuse it.
            throw new HttpParseException(400, "Both Transfer-Encoding and Content-Length present");
        }

        if (te != null) {
            if (!te.trim().equalsIgnoreCase("chunked")) {
                throw new HttpParseException(501, "Unsupported Transfer-Encoding: " + te);
            }
            return readChunkedBody();
        }

        if (cl != null) {
            long length;
            if (!cl.matches("\\d{1,19}")) {
                throw new HttpParseException(400, "Invalid Content-Length: " + abbreviate(cl));
            }
            try {
                length = Long.parseLong(cl);
            } catch (NumberFormatException e) {
                throw new HttpParseException(400, "Invalid Content-Length");
            }
            if (length > MAX_BODY) {
                throw new HttpParseException(413, "Request body too large");
            }
            return readExactly((int) length);
        }

        return new byte[0]; // no body
    }

    /** Reads a body sent with "Transfer-Encoding: chunked": hex-size CRLF data CRLF ... 0 CRLF CRLF */
    private byte[] readChunkedBody() throws IOException, HttpParseException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (true) {
            String sizeLine = readLine(1024, 400, "Chunk size line too long");
            if (sizeLine == null) {
                throw new HttpParseException(400, "Connection closed inside chunked body");
            }
            int semi = sizeLine.indexOf(';'); // ignore chunk extensions
            String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
            if (!hex.matches("[0-9A-Fa-f]{1,8}")) {
                throw new HttpParseException(400, "Invalid chunk size: " + abbreviate(hex));
            }
            long size = Long.parseLong(hex, 16);
            if (size == 0) {
                break;
            }
            if (out.size() + size > MAX_BODY) {
                throw new HttpParseException(413, "Request body too large");
            }
            out.write(readExactly((int) size));
            String crlf = readLine(2, 400, "Missing CRLF after chunk");
            if (crlf == null || !crlf.isEmpty()) {
                throw new HttpParseException(400, "Missing CRLF after chunk data");
            }
        }
        // Trailer fields (rarely used): read and discard until the blank line
        int trailers = 0;
        while (true) {
            String line = readLine(MAX_HEADER_LINE, 431, "Trailer line too long");
            if (line == null || line.isEmpty()) {
                break;
            }
            if (++trailers > MAX_HEADERS) {
                throw new HttpParseException(431, "Too many trailer fields");
            }
        }
        return out.toByteArray();
    }

    private byte[] readExactly(int n) throws IOException, HttpParseException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) {
                throw new HttpParseException(400, "Body shorter than declared length");
            }
            off += r;
        }
        return buf;
    }

    /**
     * Reads one line ending in CRLF (a bare LF is also accepted, as RFC 9112 allows).
     * Returns null on EOF before any byte was read.
     * HTTP headers are ISO-8859-1, so each byte maps to exactly one char.
     */
    private String readLine(int maxLen, int tooLongStatus, String tooLongMsg)
            throws IOException, HttpParseException {
        StringBuilder sb = new StringBuilder();
        boolean readAny = false;
        while (true) {
            int b = in.read();
            if (b < 0) {
                if (!readAny) {
                    return null;
                }
                throw new HttpParseException(400, "Unexpected end of stream in the middle of a line");
            }
            readAny = true;
            if (b == '\n') {
                break;
            }
            if (b == '\r') {
                int next = in.read();
                if (next != '\n') {
                    throw new HttpParseException(400, "Bare CR in request");
                }
                break;
            }
            if (b == 0) {
                throw new HttpParseException(400, "NUL byte in request");
            }
            if (sb.length() >= maxLen) {
                throw new HttpParseException(tooLongStatus, tooLongMsg);
            }
            sb.append((char) b);
        }
        return sb.toString();
    }

    /**
     * Decodes %XX escapes in a URL path. We do NOT use java.net.URLDecoder,
     * because that decodes '+' as a space, which is only correct for HTML
     * form data, not for paths. Bytes are decoded as UTF-8.
     */
    static String percentDecode(String s) throws HttpParseException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%') {
                if (i + 2 >= s.length()) {
                    throw new HttpParseException(400, "Truncated percent-encoding in path");
                }
                int hi = Character.digit(s.charAt(i + 1), 16);
                int lo = Character.digit(s.charAt(i + 2), 16);
                if (hi < 0 || lo < 0) {
                    throw new HttpParseException(400, "Invalid percent-encoding in path");
                }
                int b = (hi << 4) | lo;
                if (b == 0) {
                    throw new HttpParseException(400, "Encoded NUL byte in path");
                }
                out.write(b);
                i += 2;
            } else if (c <= 0x20 || c >= 0x7F) {
                throw new HttpParseException(400, "Illegal character in path");
            } else {
                out.write(c);
            }
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    /** RFC 9110 "token": the characters allowed in methods and header names. */
    private static boolean isToken(String s) {
        if (s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || "!#$%&'*+-.^_`|~".indexOf(c) >= 0;
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static String abbreviate(String s) {
        return s.length() > 60 ? s.substring(0, 60) + "..." : s;
    }
}
