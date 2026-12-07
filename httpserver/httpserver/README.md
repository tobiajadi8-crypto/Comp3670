# Java HTTP Server

A Java 11+ HTTP server using sockets. No external libraries are needed.

## Run

```bash
javac -d out src/server/*.java
java -cp out server.HttpServer server.properties
```

Open http://localhost:8080 in a browser.

## Tests

With the server running, use `bash tests/run_tests.sh` to test the server. This needs `curl` and `nc`.

Run `bash tests/cache_tests.sh` to test caching with the server running. To test the cache without the server, run:

```bash
javac -d out src/server/*.java tests/FileCacheTest.java
java -cp out server.FileCacheTest
```

After compiling, run `node tests/methods_test.js` to test methods, caching, ranges, uploads, and access logs.

The test site uses `www/escape_link -> /etc` to check that links cannot escape the document root. If the link is missing, recreate it with `ln -s /etc www/escape_link`. On Windows, that test may return 404 instead.

## Configuration

Settings are in `server.properties`. These are the defaults if a setting is missing:

- `port`: 8080.
- `document_root`: `./www`.
- `chunked_threshold_bytes`: -1 (disabled). Files larger than this are sent in chunks.
- `cache_enabled`: true.
- `cache_max_bytes`: 52428800 bytes.
- `cache_max_entry_bytes`: 2097152 bytes. Larger files are streamed instead of cached.
- `cache_max_age_seconds`: 60. Set to 0 to make browsers check cached files each time.
- `conditional_enabled`: true. Allows 304 responses.
- `gzip_enabled`: true. Compresses supported text files when requested.

Open `/__cache_stats` to see cache hits and misses. Use `/__cache_stats?reset` to reset the counters. The server also prints the final stats on shutdown.

## Main files

- `HttpServer`: starts the server and accepts connections.
- `ServerConfig` and `CacheConfig`: load settings.
- `ConnectionHandler` and `ConnectionExecutors`: handle connections and workers.
- `HttpRequestParser`, `HttpRequest`, and `HttpResponse`: read requests and write responses.
- `StaticFileHandler`: serves files and handles uploads and ranges.
- `CachingHandler`, `FileCache`, and `CachedFile`: cache files and handle conditional requests.
- `MimeTypes`: maps file extensions to content types.
- `RequestHandler`: interface for request handlers.

## Protocol behaviour

The server supports HTTP/1.0 and HTTP/1.1. GET returns a file or directory listing. HEAD sends the same headers without the body. Directory URLs without a trailing slash are redirected.

`POST /uploads` accepts form data and saves the raw bytes in a new file under `document_root/uploads`. Request bodies are limited to 10 MiB.

```bash
curl -d 'name=Alice&message=Hello' http://localhost:8080/uploads
curl -i -H 'Range: bytes=0-99' http://localhost:8080/media/big.mp4
```

GET supports a single byte range, including open-ended and suffix ranges. Invalid or multiple ranges are ignored; a range outside the file returns 416. Requests with `If-Range` receive the full file. Range requests bypass the cache.

The server uses ETag and Last-Modified headers for conditional GET and HEAD requests. A 304 response has no body. A request that takes too long returns 408. An idle connection after a completed request is closed.

Access records appear on standard output in Common Log Format:

```text
IP - - [date:time zone] "request" status bytes
```

The byte count is the response body sent, without headers or chunk framing. HEAD and 304 responses report zero. If a request cannot be parsed or times out, its request field is `-`. Startup, security, and shutdown messages also appear on standard output.

## Status codes

- 200 OK: the request succeeded.
- 206 Partial Content: a requested byte range was returned.
- 301 Moved Permanently: a directory URL needs a trailing slash.
- 304 Not Modified: the cached file is still valid; there is no body.
- 400 Bad Request: the request or form content type is invalid.
- 403 Forbidden: the path is outside the document root or the file cannot be read.
- 404 Not Found: the resource does not exist.
- 405 Method Not Allowed: the method is not allowed for the resource.
- 408 Request Timeout: the request took too long.
- 413 Content Too Large: the request body exceeds 10 MiB.
- 416 Range Not Satisfiable: the requested range is outside the file.
- 500 Internal Server Error: a handler or file operation failed.
- 501 Not Implemented: the method or transfer encoding is not supported.
- 505 HTTP Version Not Supported: the HTTP version is not supported.

Errors have HTML pages with a status and description. A 301 response also has a page and a Location header. The server can also return 204 for OPTIONS, 414 for a long request line, 431 for large headers, and 503 when the worker queue is full.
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

## Performance testing

[`perf/`](perf/) contains the Java load generator, the benchmark runner, and the scripts for plotting and packet capture. Each simulated client sends a request, reads the full response body, and then sends its next request.

| Experiment | What varies | Concurrent clients |
| --- | --- | --- |
| Concurrency | Client count with a 50-worker pool, cache enabled, and a new TCP connection per request | 10, 50, 100, 500 |
| File cache | Cache enabled or disabled with the same 50-worker pool and a new connection per request | 10, 50, 100, 500 |
| Keep-alive | Connection reuse or a new TCP connection per request, with the cache enabled and a 50-worker pool | 10, 50 |
| Threading | Fixed pools of 10, 50, and 100 workers compared with thread-per-connection, using a new connection per request | 10, 50, 100, 500 |

The runner starts a local server for each trial. It serves the same 64 KiB file over HTTP/1.1, warms up for two seconds, and measures for four seconds. The full matrix runs 22 configurations three times each. The fixed-pool trials use 500 waiting slots. The shipped server settings use 50 workers and 100 waiting slots.

Run these commands from this directory with Java 11 or newer and Python 3. The report's full benchmark matrix ran on Linux loopback. The plotting script requires Matplotlib.

```bash
python3 perf/run_benchmarks.py --out results/benchmark-trials.csv
python3 perf/plot_benchmarks.py results/benchmark-trials.csv --out results/graphs
```

The CSV records successful responses per second, client-side latency percentiles, and failures. The graphs show the median and range across trials. At 500 clients, the 10-worker pool delivered a median of about 14,988 successful responses per second in the report's one-connection-per-request test. Thread-per-connection delivered about 2,862 under the same workload.

### Wireshark demo

Use `dumpcap -D` to find the loopback interface and replace `lo` below if your interface has a different name. The script starts a local server and captures only the demo port on that interface.

```bash
python3 perf/capture_demo.py --interface lo --out results/live-demo.pcapng
```

Open the capture in Wireshark. If needed, use **Analyze → Decode As** to decode TCP port `18080` as HTTP. The first two GETs share one TCP stream. The first returns `200 OK` with an `ETag`. The second sends that tag in `If-None-Match` and receives a bodyless `304 Not Modified`. The two `Connection: close` requests appear on separate TCP streams.
