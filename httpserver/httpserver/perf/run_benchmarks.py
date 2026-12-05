"""Run the local HTTP benchmark matrix and write one CSV row per trial."""

import argparse
import csv
import hashlib
import http.client
import io
import os
import platform
import random
import shutil
import socket
import subprocess
import tempfile
import time
from contextlib import contextmanager
from datetime import datetime, timezone
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
HOST = "127.0.0.1"
FIXTURE = bytes(range(256)) * 256
LEVELS = (10, 50, 100, 500)
JVM_OPTIONS = ["-Xms128m", "-Xmx512m"]
PROFILES = {
    # name: (threading model, pool size, cache on, keep-alive, client levels)
    "pool50_close": ("pool", 50, True, False, LEVELS),
    "pool50_cache_off": ("pool", 50, False, False, LEVELS),
    "pool50_keep_alive": ("pool", 50, True, True, (10, 50)),
    "pool10_close": ("pool", 10, True, False, LEVELS),
    "pool100_close": ("pool", 100, True, False, LEVELS),
    "per_connection_close": ("per_connection", 0, True, False, LEVELS),
}


def compile_java(build):
    sources = sorted((ROOT / "src" / "server").glob("*.java"))
    sources.append(ROOT / "perf" / "LoadGenerator.java")
    subprocess.run(["javac", "--release", "11", "-d", str(build), *map(str, sources)], check=True)


def get(port, path, timeout=3):
    connection = http.client.HTTPConnection(HOST, port, timeout=timeout)
    try:
        connection.request("GET", path, headers={"Connection": "close"})
        response = connection.getresponse()
        return response.status, response.read()
    finally:
        connection.close()


@contextmanager
def running_server(build, directory, settings, probe_path="/fixture.bin"):
    port = int(settings["port"])
    settings = {"document_root": "www", **settings}
    api_data = ROOT / "data"
    if api_data.is_dir() and not (directory / "data").exists():
        shutil.copytree(api_data, directory / "data")
    config = directory / "benchmark.properties"
    config.write_text("".join(f"{key}={value}\n" for key, value in settings.items()), encoding="ascii")
    with tempfile.TemporaryFile() as errors:
        with subprocess.Popen(
            ["java", *JVM_OPTIONS, "-cp", str(build), "server.HttpServer", config.name],
            cwd=directory, stdout=subprocess.DEVNULL, stderr=errors,
        ) as process:
            try:
                deadline = time.monotonic() + 15
                while process.poll() is None and time.monotonic() < deadline:
                    try:
                        status, body = get(port, probe_path, timeout=0.25)
                    except (ConnectionRefusedError, TimeoutError):
                        time.sleep(0.05)
                        continue
                    if status != 200:
                        raise RuntimeError(f"Server probe answered HTTP {status}")
                    if probe_path == "/fixture.bin" and body != FIXTURE:
                        raise RuntimeError("Server probe received the wrong fixture bytes")
                    break
                else:
                    errors.seek(0)
                    raise RuntimeError(f"Server failed to start: {errors.read().decode(errors='replace')}")
                yield port
                if process.poll() is not None:
                    errors.seek(0)
                    raise RuntimeError(f"Server exited early: {errors.read().decode(errors='replace')}")
            finally:
                if process.poll() is None:
                    process.terminate()
                    try:
                        process.wait(timeout=8)
                    except subprocess.TimeoutExpired:
                        process.kill()
                        process.wait()


def stats(port, *, reset=False):
    path = "/__cache_stats?reset" if reset else "/__cache_stats"
    status, body = get(port, path)
    if status != 200:
        raise RuntimeError(f"{path} answered HTTP {status}")
    return dict(line.split("=", 1) for line in body.decode("ascii").splitlines() if "=" in line)


def run_trial(build, directory, profile, clients, trial, args):
    model, size, cache, keep_alive, _ = PROFILES[profile]
    settings = {
        "port": args.port,
        "threading_model": model,
        "thread_pool_size": size or 50,
        "queue_size": 500,
        "cache_enabled": str(cache).lower(),
        "conditional_enabled": "true",
        "gzip_enabled": "false",
        "chunked_threshold_bytes": -1,
        "keep_alive": str(keep_alive).lower(),
        "keep_alive_timeout_ms": 5000,
        "keep_alive_max_requests": 100,
    }
    mode = "keep-alive" if keep_alive else "close"
    with running_server(build, directory, settings) as port:
        stats(port, reset=True)
        command = [
            "java", *JVM_OPTIONS, "-cp", str(build), "perf.LoadGenerator",
            f"http://{HOST}:{port}/fixture.bin", str(clients), str(args.warmup),
            str(args.seconds), mode, str(len(FIXTURE)),
        ]
        result = subprocess.run(command, capture_output=True, text=True,
                                timeout=args.warmup + args.seconds + 35)
        if result.returncode != 0:
            raise RuntimeError(f"Java load generator exited {result.returncode}: {result.stderr}\n{result.stdout}")
        [metrics] = csv.DictReader(io.StringIO(result.stdout))
        cache_stats = stats(port)
        if cache_stats["cache_enabled"] != settings["cache_enabled"]:
            raise RuntimeError("Server cache state differs from the experiment profile")
    return {
        "profile": profile, "clients": clients, "trial": trial, "threading_model": model,
        "pool_size": size or "", "queue_size": settings["queue_size"] if size else "",
        "cache_enabled": settings["cache_enabled"], "connection_mode": mode,
        "warmup_seconds": args.warmup, "measure_seconds": args.seconds, "fixture_bytes": len(FIXTURE),
        **metrics, "cache_hits": cache_stats["hits"], "cache_misses": cache_stats["misses"],
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", required=True, type=Path, help="new CSV path")
    parser.add_argument("--warmup", default=2, type=int, help="warmup seconds per trial")
    parser.add_argument("--seconds", default=4, type=int, help="measurement seconds per trial")
    parser.add_argument("--trials", default=3, type=int)
    parser.add_argument("--seed", default=3670, type=int)
    parser.add_argument("--port", default=18081, type=int, help="available local server port")
    parser.add_argument("--profile", choices=PROFILES, action="append")
    parser.add_argument("--clients", choices=LEVELS, type=int, action="append")
    args = parser.parse_args()
    if args.trials < 1 or args.warmup < 0 or args.seconds < 1:
        parser.error("Trials and seconds must be positive and warmup must be nonnegative")
    if not 1 <= args.port <= 65535:
        parser.error("Port must be between 1 and 65535")

    cases = [(profile, clients) for profile in (args.profile or PROFILES)
             for clients in PROFILES[profile][4] if not args.clients or clients in args.clients]
    if not cases:
        parser.error("No trials match the selected clients and profiles")
    args.out.parent.mkdir(parents=True, exist_ok=True)
    metadata = args.out.with_suffix(".environment.txt")
    if args.out.exists() or metadata.exists():
        parser.error("Choose a new output name to preserve previous results")
    with socket.socket() as probe:
        probe.bind((HOST, args.port))

    java_version = subprocess.run(["java", "-version"], capture_output=True, text=True, check=True).stderr.strip()
    logical_cpus = len(os.sched_getaffinity(0)) if hasattr(os, "sched_getaffinity") else os.cpu_count()
    metadata.write_text(
        f"Started UTC: {datetime.now(timezone.utc).isoformat()}\nOS: {platform.platform()}\n"
        f"Logical CPUs visible: {logical_cpus}\nPython: {platform.python_version()}\n"
        f"{java_version}\nJVM options: {' '.join(JVM_OPTIONS)}\n"
        f"Fixture SHA-256: {hashlib.sha256(FIXTURE).hexdigest()}\nRandom seed: {args.seed}\n"
        f"Listening endpoint: {HOST}:{args.port}\nPlanned rows: {len(cases) * args.trials}\n",
        encoding="utf-8",
    )
    rng = random.Random(args.seed)
    with tempfile.TemporaryDirectory(prefix="comp3670-perf-") as temp, args.out.open("x", newline="") as out:
        directory = Path(temp)
        build = directory / "classes"
        compile_java(build)
        (directory / "www").mkdir()
        (directory / "www" / "fixture.bin").write_bytes(FIXTURE)
        writer = None
        for trial in range(1, args.trials + 1):
            order = cases.copy()
            rng.shuffle(order)
            for profile, clients in order:
                row = run_trial(build, directory, profile, clients, trial, args)
                if writer is None:
                    writer = csv.DictWriter(out, fieldnames=list(row))
                    writer.writeheader()
                writer.writerow(row)
                out.flush()
                print(f"{trial}/{args.trials} {profile:24} {clients:3} clients  "
                      f"{row['goodput_rps']:>9} req/s  p95 {row['p95_ms']} ms  {row['failed']} failed", flush=True)


if __name__ == "__main__":
    main()
