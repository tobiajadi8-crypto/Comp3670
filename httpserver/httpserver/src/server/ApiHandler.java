package server;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Small JSON API for the website (replaces the PHP backend of the AutoCare Pro front end).
 *
 * Requests whose path starts with /api/ are answered here; everything else is passed on
 * to the next handler (the caching layer, then the static file handler):
 *
 *   RequestHandler h = new ApiHandler(new CachingHandler(new StaticFileHandler(cfg), cacheCfg), dataDir);
 *
 * Endpoints
 *   GET  /api/services           list of services (JSON array)
 *   POST /api/bookings           create a booking (form-urlencoded body) -> 201 + tracking code
 *   GET  /api/track?code=AC1234  look up a booking -> 200, or 404 if the code is unknown
 *   GET  /api/stats              number of bookings (useful while load testing)
 *
 * API responses are dynamic, so they are never cached: they never reach CachingHandler,
 * and they carry "Cache-Control: no-store".
 *
 * Thread safety: many worker threads can call handle() at the same time.
 * Bookings live in a ConcurrentHashMap, and a new tracking code is claimed with
 * putIfAbsent(), so two threads can never get the same code.
 */
public class ApiHandler implements RequestHandler {

    public static final String PREFIX = "/api/";

    /** Fields a booking form must contain (same as the original PHP portal). */
    private static final String[] REQUIRED = {
        "cust_name", "cust_email", "cust_phone", "car_make", "car_model",
        "car_year", "car_plate", "service_type", "appt_date", "appt_time"
    };

    private final RequestHandler next;
    private final List<Map<String, String>> services;
    private final Map<String, Map<String, String>> bookings = new ConcurrentHashMap<>();
    private final AtomicLong bookingsCreated = new AtomicLong();

    public ApiHandler(RequestHandler next, Path dataDir) throws IOException {
        this.next = next;
        this.services = Collections.unmodifiableList(
                readTsv(dataDir.resolve("services.tsv")));
        for (Map<String, String> b : readTsv(dataDir.resolve("bookings_seed.tsv"))) {
            bookings.put(b.get("tracking"), b);
        }
        System.out.println("[api] " + services.size() + " services, "
                + bookings.size() + " sample bookings loaded from " + dataDir);
    }

    @Override
    public HttpResponse handle(HttpRequest req) {
        String path = req.getPath();
        if (!path.startsWith(PREFIX)) {
            return next.handle(req); // not an API call: static files
        }
        String method = req.getMethod();

        switch (path) {
            case "/api/services":
                if (!isGetOrHead(method)) return notAllowed("GET, HEAD");
                return json(200, servicesJson());

            case "/api/bookings":
                if (!method.equals("POST")) return notAllowed("POST");
                return createBooking(req);

            case "/api/track":
                if (!isGetOrHead(method)) return notAllowed("GET, HEAD");
                return track(req);

            case "/api/stats":
                if (!isGetOrHead(method)) return notAllowed("GET, HEAD");
                return json(200, "{\"bookings\":" + bookings.size()
                        + ",\"createdSinceStart\":" + bookingsCreated.get() + "}");

            default:
                return jsonError(404, "Unknown API endpoint " + path);
        }
    }

    // ── POST /api/bookings ───────────────────────────────────────

    private HttpResponse createBooking(HttpRequest req) {
        String type = req.getHeader("content-type");
        if (type == null || !type.toLowerCase().startsWith("application/x-www-form-urlencoded")) {
            return jsonError(415, "Send the form as application/x-www-form-urlencoded");
        }
        Map<String, String> form = parseForm(new String(req.getBody(), StandardCharsets.UTF_8));

        for (String field : REQUIRED) {
            if (form.getOrDefault(field, "").isBlank()) {
                return jsonError(400, "Missing required field: " + field);
            }
        }
        if (!form.get("cust_email").contains("@")) {
            return jsonError(400, "Email address is not valid");
        }

        Map<String, String> b = new LinkedHashMap<>();
        b.put("customer", form.get("cust_name").trim());
        b.put("email", form.get("cust_email").trim().toLowerCase());
        b.put("phone", form.get("cust_phone").trim());
        b.put("vehicle", (form.get("car_year") + " " + form.get("car_make") + " "
                + form.get("car_model")).trim());
        b.put("license", form.get("car_plate").trim());
        b.put("service", form.get("service_type").trim());
        b.put("desc", form.getOrDefault("problem_desc", "").trim());
        b.put("apptDate", form.get("appt_date").trim());
        b.put("apptTime", form.get("appt_time").trim());
        b.put("status", "scheduled");
        b.put("mechanic", "Unassigned");
        b.put("estDate", LocalDate.now().plusDays(3).toString());

        // Claim a free tracking code. putIfAbsent is atomic, so if two threads pick the
        // same random code at the same moment, only one of them wins and the other retries.
        String code;
        do {
            code = "AC" + ThreadLocalRandom.current().nextInt(100000, 1000000);
            b.put("tracking", code);
        } while (bookings.putIfAbsent(code, b) != null);
        bookingsCreated.incrementAndGet();

        return json(201, "{\"tracking\":" + quote(code) + ",\"booking\":" + toJson(b) + "}")
                .header("Location", "/api/track?code=" + code);
    }

    // ── GET /api/track?code=... ──────────────────────────────────

    private HttpResponse track(HttpRequest req) {
        Map<String, String> query = parseForm(req.getQuery() == null ? "" : req.getQuery());
        String code = query.getOrDefault("code", "").trim().toUpperCase();
        if (code.isEmpty()) {
            return jsonError(400, "Add ?code=YOUR_TRACKING_CODE to the URL");
        }
        Map<String, String> b = bookings.get(code);
        if (b == null) {
            return jsonError(404, "No booking found for tracking code " + code);
        }
        return json(200, toJson(b));
    }

    // ── Responses ────────────────────────────────────────────────

    private static boolean isGetOrHead(String method) {
        return method.equals("GET") || method.equals("HEAD");
    }

    private static HttpResponse json(int status, String body) {
        return new HttpResponse(status)
                .body(body.getBytes(StandardCharsets.UTF_8), "application/json; charset=utf-8")
                .header("Cache-Control", "no-store");
    }

    private static HttpResponse jsonError(int status, String message) {
        return json(status, "{\"error\":" + quote(message) + "}");
    }

    private static HttpResponse notAllowed(String allow) {
        return jsonError(405, "Method not allowed here. Allowed: " + allow).header("Allow", allow);
    }

    private String servicesJson() {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < services.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(toJson(services.get(i)));
        }
        return sb.append(']').toString();
    }

    // ── Tiny helpers (no libraries allowed) ──────────────────────

    /** {"key":"value",...}; every value is a string. */
    static String toJson(Map<String, String> map) {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, String> e : map.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append(quote(e.getKey())).append(':').append(quote(e.getValue()));
        }
        return sb.append('}').toString();
    }

    /** JSON string literal with escaping. "<" is escaped so the JSON is safe inside HTML too. */
    static String quote(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"':  sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '<':  sb.append("\\u003c"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.append('"').toString();
    }

    /** Parses a=1&b=hello+world (form bodies and query strings). */
    static Map<String, String> parseForm(String s) {
        Map<String, String> out = new LinkedHashMap<>();
        if (s.isEmpty()) return out;
        for (String pair : s.split("&")) {
            if (pair.isEmpty()) continue;
            String[] kv = pair.split("=", 2);
            try {
                String key = URLDecoder.decode(kv[0], StandardCharsets.UTF_8);
                String value = kv.length > 1 ? URLDecoder.decode(kv[1], StandardCharsets.UTF_8) : "";
                out.put(key, value);
            } catch (IllegalArgumentException e) {
                // bad %-escape: skip this pair
            }
        }
        return out;
    }

    /** Tab-separated file: first line is the column names, one record per line after it. */
    private static List<Map<String, String>> readTsv(Path file) throws IOException {
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        List<Map<String, String>> rows = new ArrayList<>();
        if (lines.isEmpty()) return rows;
        String[] cols = lines.get(0).split("\t");
        for (String line : lines.subList(1, lines.size())) {
            if (line.isBlank()) continue;
            String[] vals = line.split("\t", -1);
            Map<String, String> row = new LinkedHashMap<>();
            for (int i = 0; i < cols.length; i++) {
                row.put(cols[i], i < vals.length ? vals[i] : "");
            }
            rows.add(row);
        }
        return rows;
    }
}
