#!/usr/bin/env bash
# A slow request on every target, then "sent": interop.sh stops the server meanwhile. Each request in flight must be
# answered, straight from the server or through a proxy, over HTTP/1.1 and HTTP/2.
set -u
targets=(
  "http://uring:8080 --http1.1"
  "http://uring:8080 --http2-prior-knowledge"
  "https://uring:8443 --http1.1"
  "https://uring:8443 --http2"
)
for proxy in nginx envoy haproxy caddy; do
  for port in 9001 9002 9003; do
    [ "$proxy:$port" = nginx:9002 ] && continue
    for client in --http1.1 --http2-prior-knowledge; do targets+=("http://$proxy:$port $client"); done
  done
done
i=0
for t in "${targets[@]}"; do
  read -r url flag <<< "$t"
  curl -sk "$flag" --max-time 10 -o /dev/null -w "$url $flag %{http_code}\n" "$url/slow" > "/tmp/slow.$i" &
  i=$((i + 1))
done
# The server holds each for 2 s: in half of that each reaches it, through any proxy.
sleep 1
echo sent
wait
for f in /tmp/slow.*; do
  read -r url flag code < "$f"
  if [ "$code" = 200 ]; then echo "ok   $url $flag answered amid a stop"; else echo "FAIL $url $flag amid a stop: $code"; fi
done
