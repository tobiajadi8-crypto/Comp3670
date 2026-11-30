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
