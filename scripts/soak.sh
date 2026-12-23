#!/usr/bin/env bash
# A soak test of a server: rounds of load of every kind, HTTP/1.1 (pipelined) and HTTP/2, cleartext and TLS, small
# responses, timers (/sleep and /timeout), uploads echoed back, a thousand connections at once and connections that
# end after one request, with h2load and oha. Each run of a load stops with requests in flight, so each round also ends
# connections abruptly. After each round the server is left alone past its linger, and its resident memory, file
# descriptors and threads are sampled.
#
# It fails when a request fails or gets an unexpected status, when the server writes an exception or a memory check
# to its output or exits, when the file descriptors at rest differ from those after the first round, or when the
# resident memory grows by more than RSS_GROWTH_MIB (default 32) from the end of the second round to the end of the
# last. The JVM servers get a heap of 1 GiB, all of it touched at start, so that what grows is not the heap; JVM_OPTS
# adds to that.
#
#   scripts/soak.sh                     # uring-native and uring-jvm, 10 rounds of 10 s a load
#   SOAK=uring-jvm ROUNDS=30 SECONDS_EACH=20 scripts/soak.sh
#   SOAK=uring-jvm JVM_OPTS=-During.checkMemory=true scripts/soak.sh
#
# The server runs with THREADS=4 on SERVER_CPUS (default 0-3) and the load on CLIENT_CPUS (default 4-7), in one
# container of the uring-bench image.
set -uo pipefail
cd "$(dirname "$0")/.."

if [ "${1:-}" = inside ]; then
  name=$2 command=$3 rounds=$4 each=$5 growth=$6 server_cpus=$7 client_cpus=$8
  openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -keyout /tmp/key.pem -out /tmp/cert.pem -days 2 \
    -subj /CN=localhost -addext subjectAltName=DNS:localhost,IP:127.0.0.1 2>/dev/null
  head -c 262144 /dev/urandom > /tmp/body
  # exec, so that $! is the server's own process.
  THREADS=4 TLS_CERT=/tmp/cert.pem TLS_KEY=/tmp/key.pem bash -c "exec taskset -c $server_cpus $command" > /tmp/server.log 2>&1 &
  pid=$!
  for _ in $(seq 100); do curl -s -o /dev/null localhost:8080/ && break; sleep 0.2; done
  failures=0
  fail() { echo "FAIL: $*"; failures=$((failures + 1)); }

  # h2load: every request that finished succeeded, some finished, and no status was other than 2xx. A response whose
  # head came before the run stopped but not its whole body counts in the statuses only.
  h2() {
    local label=$1; shift
    local out; out=$(taskset -c "$client_cpus" h2load -t 4 -D "$each" "$@" 2>&1)
    local requests; requests=$(grep '^requests:' <<< "$out")
    local done failed errored timeout others
    done=$(sed -E 's/.* ([0-9]+) done.*/\1/' <<< "$requests")
    failed=$(sed -E 's/.* ([0-9]+) failed.*/\1/' <<< "$requests")
    errored=$(sed -E 's/.* ([0-9]+) errored.*/\1/' <<< "$requests")
    timeout=$(sed -E 's/.* ([0-9]+) timeout.*/\1/' <<< "$requests")
    others=$(grep '^status codes:' <<< "$out" | sed -E 's/.* ([0-9]+) 3xx, ([0-9]+) 4xx, ([0-9]+) 5xx.*/\1\2\3/')
    printf '  %-26s %9s requests\n' "$label" "${done:-?}"
    if [ -z "$requests" ] || [ "${done:-0}" = 0 ] || [ "$failed$errored$timeout" != 000 ] || [ "$others" != 000 ]; then
      fail "$label: $(grep -E '^(requests|status codes):' <<< "$out" | tr '\n' ' ')"
      grep -iE 'error|fail|refused|reset' <<< "$out" | head -3 | sed 's/^/    /'
    fi
  }
  # oha, with connections that end after each request: no errors, every status 200.
  churn() {
    local label=$1; shift
    local out; out=$(taskset -c "$client_cpus" oha --no-tui --json --disable-keepalive -z "${each}s" \
      --wait-ongoing-requests-after-deadline -c 64 "$@" 2>&1)
    local codes errors count
    codes=$(jq -c '.statusCodeDistribution' <<< "$out" 2>/dev/null)
    errors=$(jq -c '.errorDistribution' <<< "$out" 2>/dev/null)
    count=$(jq '[.statusCodeDistribution[]] | add // 0' <<< "$out" 2>/dev/null)
    printf '  %-26s %9s requests\n' "$label" "${count:-?}"
    if [ "$errors" != '{}' ] || [ "$(jq -c 'keys' <<< "$codes" 2>/dev/null)" != '["200"]' ]; then
      fail "$label: status $codes, errors $errors"
    fi
  }
  sample() {
    if ! kill -0 "$pid" 2>/dev/null; then fail "the server exited"; return 1; fi
    rss=$(awk '/^VmRSS/ { print int($2 / 1024) }' "/proc/$pid/status")
    threads=$(awk '/^Threads/ { print $2 }' "/proc/$pid/status")
    fds=$(ls "/proc/$pid/fd" | wc -l)
  }

  sample
  echo "$name at rest: $rss MiB, $fds file descriptors, $threads threads"
  for round in $(seq "$rounds"); do
    echo "round $round"
    h2 'HTTP/1.1 pipelined'      --h1 -c 128 -m 8 http://127.0.0.1:8080/plaintext
    h2 'HTTP/2'                  -c 32 -m 100 http://127.0.0.1:8080/users/42
    h2 'HTTP/2 1000 connections' -c 1000 -m 4 http://127.0.0.1:8080/plaintext
    h2 'HTTP/2 timers'           -c 32 -m 100 http://127.0.0.1:8080/sleep http://127.0.0.1:8080/timeout
    h2 'HTTP/1.1 upload'         --h1 -c 32 -d /tmp/body http://127.0.0.1:8080/echo
    h2 'HTTP/2 upload'           -c 8 -m 8 -d /tmp/body http://127.0.0.1:8080/echo
    h2 'HTTPS HTTP/1.1'          --h1 -c 64 https://127.0.0.1:8443/plaintext
    h2 'HTTPS HTTP/2'            -c 32 -m 100 https://127.0.0.1:8443/users/42
    h2 'HTTPS HTTP/2 upload'     -c 8 -m 8 -d /tmp/body https://127.0.0.1:8443/echo
    churn 'connection per request' http://127.0.0.1:8080/plaintext
    churn 'TLS handshake per request' --insecure https://127.0.0.1:8443/plaintext
    sleep 4
    sample || break
    echo "  at rest: $rss MiB, $fds file descriptors, $threads threads"
    [ "$round" = 1 ] && first_fds=$fds
    [ "$round" = 2 ] && second_rss=$rss
    if [ "$fds" != "$first_fds" ]; then fail "round $round: $fds file descriptors at rest, $first_fds after round 1"; fi
  done
  if [ -n "${second_rss:-}" ] && [ -n "${rss:-}" ] && [ $((rss - second_rss)) -gt "$growth" ]; then
    fail "resident memory grew from $second_rss MiB after round 2 to $rss MiB, more than $growth MiB"
  fi
  if grep -E 'Exception|^uring memory check|Error' /tmp/server.log > /tmp/problems; then
    fail "the server wrote:"; head -20 /tmp/problems | sed 's/^/    /'
  fi
  kill "$pid" 2>/dev/null
  [ "$failures" = 0 ] && echo "$name: soak passed" || echo "$name: $failures failures"
  exit $(( failures > 0 ))
fi

JVM_OPTS="-Xms1g -Xmx1g -XX:+AlwaysPreTouch ${JVM_OPTS:-}"
. scripts/servers.sh
status=0
for name in ${SOAK:-uring-native uring-jvm}; do
  docker run --rm --security-opt seccomp=unconfined --ulimit nofile=65536:65536 -v "$PWD:/app:ro" uring-bench \
    bash /app/scripts/soak.sh inside "$name" "$(server_cmd "$name")" "${ROUNDS:-10}" "${SECONDS_EACH:-10}" \
      "${RSS_GROWTH_MIB:-32}" "${SERVER_CPUS:-0-3}" "${CLIENT_CPUS:-4-7}" || status=1
done
exit $status
