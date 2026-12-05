# Java Socket HTTP Server: Core Server & Request Parsing (Samuel)

Plain Java (11+), no libraries. Only `java.net` sockets and `java.io`/`java.nio`.

## Run
```bash
javac -d out src/server/*.java
java -cp out server.HttpServer server.properties
# open http://localhost:8080
```

## Test
With the server running, in another terminal (needs `curl` and `nc`):
```bash
bash tests/run_tests.sh      # 36 checks: MIME types, traversal, bad input, chunking, concurrency
```
Note: the test site includes a symlink `www/escape_link -> /etc` to prove symlink escapes are blocked.
Recreate it with `ln -s /etc www/escape_link` if your zip tool drops it (Windows can't do this; that test will just 404).

## Config (`server.properties`)
| key | default | meaning |
|---|---|---|
| `port` | 8080 | listening port |
| `document_root` | ./www | folder to serve |
| `chunked_threshold_bytes` | -1 (off) | files larger than this are sent chunked |

## Files
| File | What it does |
|---|---|
| `HttpServer` | main(), ServerSocket accept loop, hands each socket to an ExecutorService |
| `ServerConfig` | loads and validates `server.properties` |
| `ConnectionHandler` | per-connection loop: parse → handle → write, error handling, request log with timing |
| `HttpRequestParser` | HTTP/1.1 parser: request line, headers, Content-Length & chunked bodies, size limits |
| `HttpRequest` / `HttpResponse` | message objects; response streams bodies, supports chunked output |
| `StaticFileHandler` | GET/HEAD/OPTIONS, MIME types, directory index/listing, path traversal defence |
| `MimeTypes` | extension → Content-Type |
| `RequestHandler` | interface so features can wrap the file handler |
| `CachingHandler` | caching layer around `StaticFileHandler`: ETag/Last-Modified/Cache-Control, 304s, gzip, `/__cache_stats` |
| `FileCache` / `CachedFile` | in-memory LRU file cache with a byte limit, invalidated when a file changes; hit/miss counters |
| `CacheConfig` | caching settings from `server.properties` |

## Caching (Person 4)
Config keys in `server.properties`:

| key | default | meaning |
|---|---|---|
| `cache_enabled` | true | in-memory LRU cache on/off (for the cache on vs. off experiment) |
| `cache_max_bytes` | 52428800 | total memory the cache may use |
| `cache_max_entry_bytes` | 2097152 | bigger files (videos) are streamed, never cached (they still get ETag/304) |
| `cache_max_age_seconds` | 60 | `Cache-Control: max-age`; 0 sends `no-cache`, so the browser revalidates every time and you see 304s |
| `conditional_enabled` | true | 304 Not Modified support |
| `gzip_enabled` | true | gzip text files (over 256 bytes) when the client sends `Accept-Encoding: gzip` |

**Stats for performance tests:** `curl localhost:8080/__cache_stats` shows hits, misses, hit rate, evictions.
`curl "localhost:8080/__cache_stats?reset"` zeroes the counters before a test run. Final stats are printed on Ctrl+C.

**Tests:** `bash tests/cache_tests.sh` (server running) and
`javac -d out src/server/*.java tests/FileCacheTest.java && java -cp out server.FileCacheTest` (LRU + threads, no server needed).

**Range requests:** requests with a `Range` header skip the cache and go to the normal handler, so 206 support can be added there.

## Hooks for the rest of the team
- **Persistent connections:** `ConnectionHandler.shouldKeepAlive()` currently returns `false`.
  Change it to `return req.wantsKeepAlive() && !res.forcesClose();` and add an idle timeout
  and a max-requests-per-connection limit. The parser already stops exactly at the end of each request,
  so pipelined/sequential requests on one socket work.
- **Threading:** `HttpServer.main` passes an `ExecutorService` (currently `newCachedThreadPool`,
  i.e. one thread per connection). Swap in `newFixedThreadPool(n)` or virtual threads to compare.
- **Caching:** write `class CachingHandler implements RequestHandler` that wraps
  `StaticFileHandler`. Responses already carry `Last-Modified` (useful for 304 / If-Modified-Since).
- **Performance testing:** every request is logged with its server-side time in ms.

## Website and API
`www/` now holds a small car-service website so the server has a realistic workload
(about 25 files per page, images, two videos, an MP3, and form submissions).

The front end (HTML layout, `css/global.css`, `js/main.js`, images) is reused from
**AutoCare Pro**, a portfolio project by Chinwike Nwokeabia. Its PHP backend was replaced
by `ApiHandler.java`, so the whole site runs on our server with no PHP.

| Endpoint | Method | Result |
|---|---|---|
| `/api/services` | GET | 200, JSON list of services (fills the booking form) |
| `/api/bookings` | POST (form-urlencoded) | 201 + `Location` + tracking code; 400 missing field; 415 wrong body type |
| `/api/track?code=AC100001` | GET | 200 booking, 404 unknown code, 400 no code |
| `/api/stats` | GET | number of bookings |

Other methods get 405 with an `Allow` header; unknown `/api/...` paths get a JSON 404.
API responses are `Cache-Control: no-store` and never go through `CachingHandler`.

Bookings are kept in memory in a `ConcurrentHashMap` (they reset when the server restarts).
Sample data comes from `data/services.tsv` and `data/bookings_seed.tsv`, which live outside
`www/` so they can't be downloaded. Run the server from this folder so `./data` is found.

Pages: `/` home, `/services.html`, `/about.html` (video), `/book.html` (book + track).
Try tracking code `AC100001`.
The original test files (`css/style.css`, `js/app.js`, `img/logo.png`, `media/big.mp4`, `docs/`,
`.env`, `escape_link`) are still there for `tests/run_tests.sh` and `tests/cache_tests.sh`.
