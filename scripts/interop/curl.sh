#!/usr/bin/env bash
# curl and oha in front of the server: straight to it, and through each proxy, as HTTP/1.1 and as HTTP/2. One line a
# check, "ok" or "FAIL", and the trailers a target dropped. Runs in the bench image, on the network of interop.sh.
set -u
seq -f %08.0f 0 524287 > /tmp/large
head -c 1048576 /dev/urandom > /tmp/body
head -c 2097152 /dev/zero > /tmp/big
# Where the trailers do not come: nginx sends a proxied server's HTTP/1.1 trailers on to no client.
DROPS_TRAILERS='nginx:*'

targets=(
  "uring http://uring:8080 --http1.1"
  "uring http://uring:8080 --http2-prior-knowledge"
  "uring https://uring:8443 --http1.1"
  "uring https://uring:8443 --http2"
)
for proxy in nginx envoy haproxy caddy; do
  for port in 9001 9002 9003; do
    # nginx sends HTTP/1.1 alone to the server.
    [ "$proxy:$port" = nginx:9002 ] && continue
    for client in --http1.1 --http2-prior-knowledge; do targets+=("$proxy:$port http://$proxy:$port $client"); done
  done
done

# check NAME GOT WANTED
check() {
  if [ "$2" = "$3" ]; then echo "ok   $1"; else echo "FAIL $1: '$2', not '$3'"; fi
}

run() {
  local via=$1 url=$2 flag=$3
  local name="$via $url $flag" version=2 c="curl -sk $flag --max-time 30"
  [ "$flag" = --http1.1 ] && version=1.1
  check "$name GET" "$($c -o /tmp/$$.o -w '%{http_code} %{http_version} ' "$url/plaintext"; cat /tmp/$$.o)" "200 $version Hello, World!"
  check "$name HEAD" "$($c -I -o /dev/null -w '%{http_code} %{size_download}' "$url/plaintext")" "200 0"
  check "$name kept" "$($c -o /dev/null -o /dev/null -o /dev/null -w '%{num_connects} ' "$url/plaintext" "$url/plaintext" "$url/plaintext")" "1 0 0 "
  check "$name upload" "$($c --data-binary @/tmp/body -o /tmp/$$.e -w '%{http_code}' "$url/echo"; cmp -s /tmp/body /tmp/$$.e && echo ' same')" "200 same"
  # From stdin: chunked over HTTP/1.1, without a length over HTTP/2.
  check "$name upload without length" "$($c -X POST -T - -o /tmp/$$.e -w '%{http_code}' "$url/echo" < /tmp/body; cmp -s /tmp/body /tmp/$$.e && echo ' same')" "200 same"
  check "$name 100-continue" "$($c -H 'Expect: 100-continue' --data-binary @/tmp/body -o /tmp/$$.e -w '%{http_code}' "$url/echo"; cmp -s /tmp/body /tmp/$$.e && echo ' same')" "200 same"
  check "$name too large" "$($c --data-binary @/tmp/big -o /dev/null -w '%{http_code}' "$url/echo")" "413"
  check "$name streamed" "$($c -D /tmp/$$.h -o /tmp/$$.s -w '%{http_code} ' "$url/stream"; tr '\n' ' ' < /tmp/$$.s)" "200 part part part "
  # shellcheck disable=SC2053
  if ! grep -qi '^x-parts: 3' /tmp/$$.h; then
    if [[ $via == $DROPS_TRAILERS ]]; then echo "ok   $name trailers dropped, as this proxy does"; else echo "FAIL $name trailers: none came"; fi
  else
    check "$name trailers" "came" "came"
  fi
  check "$name large" "$($c -o /tmp/$$.l -w '%{http_code}' "$url/large"; cmp -s /tmp/large /tmp/$$.l && echo ' same')" "200 same"
  local load="oha --no-tui --json --insecure -n 2000 -c 50"
  [ $version = 2 ] && load="oha --no-tui --json --insecure --http2 -n 2000 -c 5 -p 10"
  check "$name 50 at once" "$($load "$url/users/42" | jq -c '[.statusCodeDistribution, .errorDistribution]')" '[{"200":2000},{}]'
  rm -f /tmp/$$.*
}

# Each target's idle check: a request after the server's IDLE_SECONDS (2), twice, so that a proxy's kept connection
# has been closed by the server under it.
idle() {
  local via=$1 url=$2 flag=$3 got=""
  for i in 1 2 3; do
    got+="$(curl -sk "$flag" --max-time 10 -o /dev/null -w '%{http_code}' "$url/plaintext") "
    [ $i -lt 3 ] && sleep 3
  done
  check "$via $url $flag after idle" "$got" "200 200 200 "
}

for t in "${targets[@]}"; do
  # shellcheck disable=SC2086
  idle $t > "/tmp/idle.$(echo "$t" | tr -c 'a-z0-9' _)" &
done
for t in "${targets[@]}"; do
  # shellcheck disable=SC2086
  run $t
done
wait
cat /tmp/idle.*
