"""Capture two HTTP/1.1 exchanges on one socket, then two on separate sockets."""

import argparse
import http.client
import shutil
import subprocess
import tempfile
import time
from pathlib import Path

from run_benchmarks import HOST, ROOT, compile_java, get, running_server


def exchanges(port):
    persistent = http.client.HTTPConnection(HOST, port, timeout=3)
    try:
        persistent.request("GET", "/index.html", headers={"Connection": "keep-alive"})
        response = persistent.getresponse()
        etag = response.getheader("ETag")
        if response.status != 200 or not etag or not response.read():
            raise RuntimeError("Expected the first request to return an ETag and body with HTTP 200")
        first_socket = persistent.sock

        persistent.request("GET", "/index.html", headers={"Connection": "keep-alive", "If-None-Match": etag})
        response = persistent.getresponse()
        if response.status != 304 or response.read() or persistent.sock is not first_socket:
            raise RuntimeError("Expected a bodyless HTTP 304 on the same connection")
    finally:
        persistent.close()

    for _ in range(2):
        status, body = get(port, "/index.html")
        if status != 200 or not body:
            raise RuntimeError("Expected two HTTP 200 responses on separately opened sockets")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--interface", required=True, help="capture interface from dumpcap -D")
    parser.add_argument("--dumpcap", default="dumpcap")
    parser.add_argument("--port", type=int, default=18080)
    parser.add_argument("--out", required=True, type=Path, help="new .pcapng file")
    args = parser.parse_args()
    out = args.out.resolve()
    if out.exists() or out.suffix.lower() != ".pcapng":
        parser.error("Choose a new .pcapng file")
    out.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="comp3670-demo-") as temp:
        directory = Path(temp)
        build = directory / "classes"
        compile_java(build)
        (directory / "www").mkdir()
        shutil.copyfile(ROOT / "www" / "index.html", directory / "www" / "index.html")
        settings = {"port": args.port, "keep_alive": "true", "conditional_enabled": "true",
                    "cache_enabled": "true", "cache_max_age_seconds": 0, "gzip_enabled": "false"}
        with running_server(build, directory, settings, probe_path="/index.html") as port:
            command = [args.dumpcap, "-i", args.interface, "-f", f"tcp port {port}",
                       "-q", "-a", "duration:6", "-w", str(out)]
            with subprocess.Popen(command, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, text=True) as capture:
                try:
                    deadline = time.monotonic() + 5
                    while not out.exists():
                        if capture.poll() is not None or time.monotonic() >= deadline:
                            raise RuntimeError("Capture did not start. Check dumpcap permissions and interface.")
                        time.sleep(0.05)
                    # Allow dumpcap to begin reading from the selected interface.
                    time.sleep(0.35)
                    exchanges(port)
                    _, err = capture.communicate(timeout=10)
                    if capture.returncode:
                        raise RuntimeError(err)
                finally:
                    if capture.poll() is None:
                        capture.terminate()
                        capture.wait(timeout=5)
    print(f"Captured on TCP {args.port}: {out}")
    print(f"In Wireshark select Decode As HTTP for port {args.port} if needed, then display-filter on http.")


if __name__ == "__main__":
    main()
