#!/usr/bin/env bash
# Integration tests for the core server + parser.
# Start the server first:   java -cp out server.HttpServer server.properties
# Then run:                 bash tests/run_tests.sh
# Needs curl and nc (netcat).

HOST=${HOST:-localhost}
PORT=${PORT:-8080}
BASE="http://$HOST:$PORT"
pass=0; fail=0

check() { # name expected actual
  if [[ "$3" == "$2" ]]; then echo "PASS  $1"; pass=$((pass+1));
  else echo "FAIL  $1  (expected '$2', got '$3')"; fail=$((fail+1)); fi
}
status()  { curl -s -o /dev/null -w '%{http_code}' --path-as-is "$@"; }
ctype()   { curl -s -o /dev/null -w '%{content_type}' "$@"; }
# Send raw bytes over TCP and return the status code from the first response line
raw() { printf "%b" "$1" | nc -q 2 "$HOST" "$PORT" 2>/dev/null | head -1 | awk '{print $2}'; }

echo "== Static files & MIME types =="
check "GET / serves index.html"     200 "$(status $BASE/)"
check "html type"  "text/html; charset=utf-8"       "$(ctype $BASE/index.html)"
check "css type"   "text/css; charset=utf-8"        "$(ctype $BASE/css/style.css)"
check "js type"    "text/javascript; charset=utf-8" "$(ctype $BASE/js/app.js)"
check "png type"   "image/png"                      "$(ctype $BASE/img/logo.png)"
check "mp4 type"   "video/mp4"                      "$(ctype $BASE/media/big.mp4)"
check "missing file -> 404"         404 "$(status $BASE/nope.html)"
check "dir without slash -> 301"    301 "$(status $BASE/docs)"
check "dir listing (chunked)"       "chunked" "$(curl -sI -X GET $BASE/docs/ -o /dev/null -D - | grep -i '^transfer-encoding' | awk '{print $2}' | tr -d '\r')"
check "percent-encoded filename"    200 "$(status "$BASE/docs/notes%20file.txt")"
check "HEAD has no body"            0   "$(curl -s -I $BASE/index.html -o /dev/null -w '%{size_download}')"
check "dotfile hidden"              404 "$(status $BASE/.env)"

echo "== Path traversal =="
check "/../../etc/passwd"           403 "$(status $BASE/../../etc/passwd)"
check "encoded %2e%2e"              403 "$(status $BASE/%2e%2e/%2e%2e/etc/passwd)"
check "double-dot mid path"         403 "$(status $BASE/css/../../etc/passwd)"
check "backslash"                   403 "$(status "$BASE/..%5c..%5cetc%5cpasswd")"
check "symlink pointing outside"    403 "$(status $BASE/escape_link/passwd)"
check "raw socket traversal"        403 "$(raw 'GET /../../../etc/passwd HTTP/1.1\r\nHost: x\r\n\r\n')"

echo "== Bad input =="
check "garbage request line"        400 "$(raw 'HELLO\r\n\r\n')"
check "missing Host (HTTP/1.1)"     400 "$(raw 'GET / HTTP/1.1\r\n\r\n')"
check "HTTP/1.0 without Host ok"    200 "$(raw 'GET / HTTP/1.0\r\n\r\n')"
check "unsupported version"         505 "$(raw 'GET / HTTP/2.0\r\nHost: x\r\n\r\n')"
check "header without colon"        400 "$(raw 'GET / HTTP/1.1\r\nHost: x\r\nBadHeader\r\n\r\n')"
check "space before colon"          400 "$(raw 'GET / HTTP/1.1\r\nHost : x\r\n\r\n')"
check "CL + TE (smuggling)"         400 "$(raw 'POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 3\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n')"
check "bad Content-Length"          400 "$(raw 'POST / HTTP/1.1\r\nHost: x\r\nContent-Length: -5\r\n\r\n')"
check "bad percent encoding"        400 "$(raw 'GET /%zz HTTP/1.1\r\nHost: x\r\n\r\n')"
check "POST -> 405"                 405 "$(raw 'POST /index.html HTTP/1.1\r\nHost: x\r\nContent-Length: 5\r\n\r\nhello')"
check "chunked request body parsed" 405 "$(raw 'POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n0\r\n\r\n')"
check "unknown method -> 501"       501 "$(raw 'BREW / HTTP/1.1\r\nHost: x\r\n\r\n')"
check "URI too long -> 414"         414 "$(raw "GET /$(head -c 9000 /dev/zero | tr '\0' a) HTTP/1.1\r\nHost: x\r\n\r\n")"
check "too many headers -> 431"     431 "$(raw "GET / HTTP/1.1\r\nHost: x\r\n$(for i in $(seq 1 120); do printf 'X-%d: y\\r\\n' $i; done)\r\n")"
check "body too large -> 413"       413 "$(raw 'POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 99999999999\r\n\r\n')"

echo "== Chunked responses =="
check "big file sent chunked" "chunked" "$(curl -s -D - -o /dev/null $BASE/media/big.mp4 | grep -i '^transfer-encoding' | awk '{print $2}' | tr -d '\r')"
curl -s $BASE/media/big.mp4 -o /tmp/big_download.mp4
check "chunked file arrives intact" "$(sha256sum < www/media/big.mp4)" "$(sha256sum < /tmp/big_download.mp4)"

echo "== Concurrency (server still responsive after all of the above) =="
for i in $(seq 1 20); do { status $BASE/; echo; } > /tmp/conc_$i & done; wait
ok=$(cat /tmp/conc_* | grep -c 200); rm -f /tmp/conc_*
check "20 parallel requests all 200" 20 "$ok"

echo; echo "$pass passed, $fail failed"
[[ $fail -eq 0 ]]
