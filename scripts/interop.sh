#!/usr/bin/env bash
# Real proxies and clients in front of the server. nginx, Envoy, HAProxy and Caddy each reach it as HTTP/1.1, as h2c
# (all but nginx) and over TLS with ALPN, and curl and oha speak HTTP/1.1 and h2c to them (scripts/interop/curl.sh):
# GET, HEAD, kept connections, uploads with a length, without and after 100 Continue, 413, a streamed response with
# its trailers, 4.5 MiB down, 50 requests at once, and requests after the server closed an idle connection under the
# proxy. Go's net/http and Node's http, https, http2 and fetch do much the same straight to the server. Last, SIGTERM
# amid slow requests on every path: each is answered. INTEROP picks the servers.
set -uo pipefail
cd "$(dirname "$0")/.."
. scripts/servers.sh
NGINX=nginx:1.31-alpine
ENVOY=envoyproxy/envoy:v1.38-latest
HAPROXY=haproxy:3.3-alpine
CADDY=caddy:2.11-alpine
GO=golang:1.26-alpine
NODE=node:24-alpine
dir=$PWD/scripts/interop
net=uring-interop
proxies="nginx envoy haproxy caddy"

remove() {
  docker rm -f uring-interop-server $(for p in $proxies; do echo "uring-interop-$p"; done) > /dev/null 2>&1
}
trap 'remove; docker network rm $net > /dev/null 2>&1' EXIT
remove
docker network rm $net > /dev/null 2>&1
docker network create $net > /dev/null

# What a check printed: lines that start with FAIL fail the run.
status=0
report() {
  sed "s/^/[$name] /" "$1"
  grep -q '^FAIL' "$1" && status=1
  return 0
}

client() { docker run --rm --network $net -v "$dir:/interop:ro" "$@"; }

for name in ${INTEROP:-uring-native uring-jvm}; do
  docker run -d --name uring-interop-server --network $net --network-alias uring --security-opt seccomp=unconfined \
    -v "$PWD:/app:ro" -e IDLE_SECONDS=2 -e TLS_CERT=/tmp/cert.pem -e TLS_KEY=/tmp/key.pem uring-bench bash -c "
    openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -keyout /tmp/key.pem -out /tmp/cert.pem \
      -days 2 -subj /CN=localhost -addext subjectAltName=DNS:localhost 2>/dev/null
    exec $(server_cmd "$name")" > /dev/null
  for _ in $(seq 100); do
    docker logs uring-interop-server 2>&1 | grep -q 'with TLS' && break
    sleep 0.1
  done
  # After the server: nginx and HAProxy look its name up as they start.
  proxy() { docker run -d --name "uring-interop-$1" --network $net --network-alias "$1" -v "$dir/$2:$3:ro" "$4" > /dev/null; }
  proxy nginx nginx.conf /etc/nginx/nginx.conf $NGINX
  proxy envoy envoy.yaml /etc/envoy/envoy.yaml $ENVOY
  proxy haproxy haproxy.cfg /usr/local/etc/haproxy/haproxy.cfg $HAPROXY
  proxy caddy Caddyfile /etc/caddy/Caddyfile $CADDY
  client uring-bench bash -c '
    for p in nginx:9001 nginx:9003 envoy:9001 envoy:9002 envoy:9003 haproxy:9001 haproxy:9002 haproxy:9003 \
        caddy:9001 caddy:9002 caddy:9003; do
      for _ in $(seq 100); do curl -s -o /dev/null "http://$p/plaintext" && break; sleep 0.1; done
    done'

  log=$(mktemp)
  client uring-bench bash /interop/curl.sh > "$log" 2>&1; report "$log"
  client $GO go run /interop/client.go > "$log" 2>&1 || echo "FAIL go exited with $?" >> "$log"; report "$log"
  client -e NODE_TLS_REJECT_UNAUTHORIZED=0 $NODE node --no-warnings /interop/client.mjs > "$log" 2>&1 ||
    echo "FAIL node exited with $?" >> "$log"
  report "$log"

  client uring-bench bash /interop/stop.sh > "$log" 2>&1 &
  stopper=$!
  for _ in $(seq 300); do grep -q '^sent' "$log" && break; sleep 0.05; done
  docker kill -s TERM uring-interop-server > /dev/null
  wait $stopper
  code=$(docker wait uring-interop-server)
  { grep -v '^sent' "$log"; [ "$code" = 0 ] && echo "ok   stopped with 0" || echo "FAIL stopped with $code"; } > "$log.stop"
  report "$log.stop"
  rm -f "$log" "$log.stop"
  if [ $status != 0 ]; then
    for c in server $proxies; do
      echo "== $c"
      docker logs --tail 20 "uring-interop-$c" 2>&1
    done | sed "s/^/[$name] /"
  fi
  remove
done
exit $status
