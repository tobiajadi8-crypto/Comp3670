# Performance testing and demo

Run these commands from `httpserver/httpserver`. The server and load generator require JDK 11 or newer. The run and capture scripts require Python 3.9 or newer. Graph generation also requires Matplotlib.

## Reproduce the benchmarks

Use Linux loopback for the full matrix. Run both JVMs inside the same container when working from Windows. A series of high-churn Windows runs can exhaust the system's dynamic TCP ports and distort later trials. The container below publishes no ports and disables external networking for the benchmark.

```bash
docker build -t comp3670-perf -f perf/Dockerfile perf
mkdir -p results
docker run --rm --network none --pids-limit 2048 -v "$PWD:/src:ro" -v "$PWD/results:/results" comp3670-perf python -B /src/perf/run_benchmarks.py --out /results/trials.csv
python -m pip install matplotlib
python -B perf/plot_benchmarks.py results/trials.csv --out results/graphs
```

In PowerShell, use `New-Item -ItemType Directory -Force results` to create the output directory and `${PWD}` in place of `$PWD` in the two `-v` arguments. With a local Linux JDK and Python installation, run `python3 -B perf/run_benchmarks.py --out results/trials.csv` directly.

The runner creates a temporary document root, generates a deterministic 64 KiB binary fixture, and restarts the server for each trial. It randomizes case order within each of three repeats. Each trial warms up for two seconds, including the first 500 ms of client ramp-up, then measures for four seconds. The server preloads the fixture and resets cache counters before warm-up. It uses a 500-connection pool queue, identity encoding and ordinary full-body GETs. The `/__cache_stats` counters cover warm-up, measurement, and drain.

| Experiment | Clients | Compared settings |
| --- | --- | --- |
| Concurrency | 10, 50, 100, 500 | 50-worker fixed pool, cache on, one request per connection |
| Cache | 10, 50, 100, 500 | In-memory cache on or off with the same 50-worker pool and one request per connection |
| Connection reuse | 10, 50 | Keep-alive or one request per connection with the same 50-worker pool and cache on |
| Threading | 10, 50, 100, 500 | 10, 50, and 100 workers versus thread-per-connection, cache on, one request per connection |

The keep-alive test stops at 50 clients because each persistent socket occupies a worker in this server. Above that level, clients would also be competing for workers held by existing connections. Use `--profile pool50_close --clients 10 --trials 1` with a fresh CSV path for a quick check. Use `--port` if TCP 18081 is taken.

The client runs one outstanding request per simulated client. Latency starts before opening a TCP connection if needed and ends after the response body arrives. It reports p50, p95, and p99 for full-length HTTP 200 responses to requests that began inside the measurement window, including those that finish during drain. The goodput denominator is the length of the measurement window. Its numerator counts only those successful requests that also finished in that window. Other HTTP codes and transport failures are counted separately. After a transport error, that client waits 10 ms before its next attempt. Each connect or blocking read has a three-second timeout. The plots show the median and range of trial metrics. A missing latency value means there was no successful response in that trial.

## Use the Java client by itself

With a local server already listening, compile the client and choose an HTTP URL, number of clients, warm-up seconds, measured seconds, connection mode, and optional expected number of response-body bytes.

```bash
javac --release 11 -d out perf/LoadGenerator.java
java -cp out perf.LoadGenerator http://127.0.0.1:8080/index.html 50 2 4 keep-alive
java -cp out perf.LoadGenerator http://127.0.0.1:8080/index.html 50 2 4 close
```

The server must allow keep-alive for reuse to occur. The client reconnects when it sees `Connection: close`, including when the server reaches its request limit per socket.

## Wireshark demo

Open `http-demo.pcapng` in Wireshark. If HTTP frames do not appear, select **Analyze → Decode As**, choose HTTP for TCP port 18080, and use the display filter `http`.

1. Apply `http && tcp.stream == 0`. The GET in frame 4 returns `200 OK` with an `ETag` and 308-byte body in frame 6.
2. In frame 8, expand HTTP and show `If-None-Match`. Frame 10 returns `304 Not Modified` with the matching `ETag` and no body. Both GETs use TCP stream 0 and the same client port.
3. Apply `http && (tcp.stream == 1 || tcp.stream == 2)`. The two `Connection: close` requests appear on different TCP streams, with separate handshakes visible after clearing the `http` filter.

To capture a new trace, find the loopback interface using `dumpcap -D`, then run the following command with its name or index. On Windows use the Npcap loopback interface and pass the executable path with `--dumpcap` if it is outside `PATH`. Frame numbers may vary in a fresh capture.

```bash
python -B perf/capture_demo.py --interface lo --out results/http-demo.pcapng
```

## Optional HTTPS demo

The HTTPS listener serves the same HTTP/1.1 routes and settings. Set `tls_keystore` to enable TLS for that server process. Plain HTTP remains the default when the property is absent. Overloaded HTTPS connections can close during handshake because the accept loop rejects excess connections before creating a TLS session.

The following POSIX shell commands generate a local self-signed certificate with a `localhost` subject alternative name. Choose a demo password when setting the environment variable. Keep the private keystore local.

```bash
export COMP3670_TLS_PASSWORD='replace-with-your-local-demo-password'
keytool -genkeypair -alias comp3670 -keyalg RSA -keysize 2048 -validity 30 \
  -dname 'CN=localhost' -ext 'SAN=dns:localhost,ip:127.0.0.1' -storetype PKCS12 \
  -keystore demo.p12 -storepass:env COMP3670_TLS_PASSWORD
keytool -exportcert -rfc -alias comp3670 -keystore demo.p12 \
  -storepass:env COMP3670_TLS_PASSWORD -file demo.pem
javac --release 11 -d out src/server/*.java
printf 'port=8443\nbind_address=127.0.0.1\ndocument_root=www\ntls_keystore=demo.p12\n' > https-demo.properties
java -cp out server.HttpServer https-demo.properties
```

From another terminal, trust the exported certificate specifically for this request.

```bash
curl --http1.1 --cacert demo.pem -i https://localhost:8443/index.html
```
