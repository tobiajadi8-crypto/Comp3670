#!/usr/bin/env bash
# Tests for the caching layer (Person 4).
# Start the server first:   java -cp out server.HttpServer server.properties
# Then run:                 bash tests/cache_tests.sh
# (Expects the default settings: cache, 304 and gzip all enabled.)

HOST=${HOST:-localhost}
PORT=${PORT:-8080}
BASE="http://$HOST:$PORT"
WWW=${WWW:-./www}
pass=0; fail=0

check() { # name expected actual
  if [[ "$3" == "$2" ]]; then echo "PASS  $1"; pass=$((pass+1));
  else echo "FAIL  $1  (expected '$2', got '$3')"; fail=$((fail+1)); fi
}
status() { curl -s -o /dev/null -w '%{http_code}' "$@"; }
# Value of one response header (from a GET)
hdr() { local name=$1; shift; curl -s -o /dev/null -D - "$@" | grep -i "^$name:" | head -1 | cut -d' ' -f2- | tr -d '\r'; }
stat() { curl -s "$BASE/__cache_stats" | grep "^$1=" | cut -d= -f2; }

echo "== Validators on a normal 200 =="
ETAG=$(hdr ETag $BASE/index.html)
LM=$(hdr Last-Modified $BASE/index.html)
check "200 has ETag"               yes "$([[ -n $ETAG ]] && echo yes)"
check "200 has Last-Modified"      yes "$([[ -n $LM ]] && echo yes)"
check "200 has Cache-Control"      "public, max-age=60" "$(hdr Cache-Control $BASE/index.html)"

echo "== Conditional requests (304) =="
check "If-None-Match same ETag -> 304"   304 "$(status -H "If-None-Match: $ETAG" $BASE/index.html)"
check "304 has no body"                  0   "$(curl -s -o /dev/null -w '%{size_download}' -H "If-None-Match: $ETAG" $BASE/index.html)"
check "304 has no Content-Length"        ""  "$(hdr Content-Length -H "If-None-Match: $ETAG" $BASE/index.html)"
check "304 still sends ETag"             "$ETAG" "$(hdr ETag -H "If-None-Match: $ETAG" $BASE/index.html)"
check "weak W/ ETag also matches"        304 "$(status -H "If-None-Match: W/$ETAG" $BASE/index.html)"
check "ETag in a list matches"           304 "$(status -H "If-None-Match: \"abc\", $ETAG" $BASE/index.html)"
check "If-None-Match: * -> 304"          304 "$(status -H 'If-None-Match: *' $BASE/index.html)"
check "wrong ETag -> 200"                200 "$(status -H 'If-None-Match: "nope"' $BASE/index.html)"
check "If-Modified-Since = LM -> 304"    304 "$(status -H "If-Modified-Since: $LM" $BASE/index.html)"
check "If-Modified-Since old -> 200"     200 "$(status -H 'If-Modified-Since: Mon, 01 Jan 2001 00:00:00 GMT' $BASE/index.html)"
check "bad date is ignored -> 200"       200 "$(status -H 'If-Modified-Since: yesterday' $BASE/index.html)"
check "If-None-Match wins over IMS"      200 "$(status -H 'If-None-Match: "nope"' -H "If-Modified-Since: $LM" $BASE/index.html)"
check "HEAD conditional -> 304"          304 "$(status -I -H "If-None-Match: $ETAG" $BASE/index.html)"

echo "== Big file (streamed, not cached) =="
VETAG=$(hdr ETag $BASE/media/big.mp4)
check "mp4 has ETag"                     yes "$([[ -n $VETAG ]] && echo yes)"
check "mp4 conditional -> 304"           304 "$(status -H "If-None-Match: $VETAG" $BASE/media/big.mp4)"
check "mp4 full download size"           3000000 "$(curl -s -o /dev/null -w '%{size_download}' $BASE/media/big.mp4)"

echo "== gzip =="
# Tiny files (<256 bytes) are not worth compressing, so test with a bigger CSS file
GZ=$WWW/gztest.css
for i in $(seq 1 200); do echo ".rule$i { color: #333; margin: 0 auto; padding: 4px; }"; done > "$GZ"
check "css gzipped when asked"           gzip "$(hdr Content-Encoding -H 'Accept-Encoding: gzip' $BASE/gztest.css)"
check "gzip body decodes to original"    same "$(cmp -s <(curl -s --compressed $BASE/gztest.css) "$GZ" && echo same)"
check "no gzip when not asked"           ""   "$(hdr Content-Encoding $BASE/gztest.css)"
check "gzip;q=0 means no gzip"           ""   "$(hdr Content-Encoding -H 'Accept-Encoding: gzip;q=0' $BASE/gztest.css)"
check "png never gzipped"                ""   "$(hdr Content-Encoding -H 'Accept-Encoding: gzip' $BASE/img/logo.png)"
check "tiny file not gzipped"           ""   "$(hdr Content-Encoding -H 'Accept-Encoding: gzip' $BASE/css/style.css)"
GZSIZE=$(curl -s -o /dev/null -w '%{size_download}' -H 'Accept-Encoding: gzip' $BASE/gztest.css)
echo "      (gztest.css: $(wc -c < "$GZ") bytes on disk, $GZSIZE bytes sent gzipped)"
check "Vary: Accept-Encoding"            Accept-Encoding "$(hdr Vary $BASE/gztest.css)"
GZETAG=$(hdr ETag -H 'Accept-Encoding: gzip' $BASE/gztest.css)
check "gzip copy has its own ETag"       yes "$([[ $GZETAG == *-gz\" ]] && echo yes)"
check "gzip ETag revalidates -> 304"     304 "$(status -H 'Accept-Encoding: gzip' -H "If-None-Match: $GZETAG" $BASE/gztest.css)"
rm -f "$GZ"

echo "== Server-side cache: hits, misses, invalidation =="
F=$WWW/cachetest.txt
echo "version one" > "$F"
curl -s "$BASE/__cache_stats?reset" > /dev/null
curl -s $BASE/cachetest.txt > /dev/null           # miss (first time)
curl -s $BASE/cachetest.txt > /dev/null           # hit
curl -s $BASE/cachetest.txt > /dev/null           # hit
check "1 miss after 3 requests"          1 "$(stat misses)"
check "2 hits after 3 requests"          2 "$(stat hits)"
OLD=$(hdr ETag $BASE/cachetest.txt)
sleep 1.1; echo "version two, longer" > "$F"       # change the file on disk
check "changed file served fresh"        "version two, longer" "$(curl -s $BASE/cachetest.txt)"
check "old ETag no longer matches -> 200" 200 "$(status -H "If-None-Match: $OLD" $BASE/cachetest.txt)"
check "stale entry was invalidated"      1 "$(stat invalidations)"
rm -f "$F"
check "deleted file -> 404"              404 "$(status $BASE/cachetest.txt)"

echo "== Other features still work through the cache =="
check "missing file -> 404"              404 "$(status $BASE/nope.html)"
check "traversal -> 403"                 403 "$(curl -s -o /dev/null -w '%{http_code}' --path-as-is $BASE/../../etc/passwd)"
check "dir without slash -> 301"         301 "$(status $BASE/docs)"
check "POST passed through -> 405"       405 "$(status -X POST $BASE/index.html)"
check "/ serves index.html with ETag"    "$ETAG" "$(hdr ETag $BASE/)"

echo
echo "$pass passed, $fail failed"
[[ $fail -eq 0 ]]
