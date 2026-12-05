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
| `bind_address` | all interfaces | optional listen address, for example `127.0.0.1` for a local demo |
| `document_root` | ./www | folder to serve |
| `chunked_threshold_bytes` | -1 (off) | files larger than this are sent chunked |
| `tls_keystore` | unset | optional PKCS#12 file for HTTPS (`COMP3670_TLS_PASSWORD` supplies its password) |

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

## Concurrency and persistent connections

Set `threading_model=pool` to use `thread_pool_size` workers and `queue_size` waiting connections.
The server returns HTTP 503 when the HTTP queue is full. Set `threading_model=per_connection`
to start a new thread for each accepted connection. A worker owns its socket until the connection closes.

Set `keep_alive=true` to accept multiple requests on a socket. The server enforces
`keep_alive_timeout_ms` between requests and caps reuse at `keep_alive_max_requests` per connection.

## Performance tests and demo

The [performance guide](perf/README.md) includes the Java load client, benchmark and graph commands,
the Wireshark capture walkthrough, and the self-signed HTTPS demo.
