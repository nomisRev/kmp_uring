#!/usr/bin/env bash
# Benchmarks the servers selected by SERVERS_TO_RUN inside Docker's Linux VM.
#
# The server runs alone on SERVER_CPUS with THREADS event loops/proactors; wrk and oha run on CLIENT_CPUS and reach it
# over the server container's loopback. Per server: start, measure startup and idle memory, warm up, then ROUNDS
# rounds of every scenario, then peak memory and the CPU time the server spent.
#
#   bench/run.sh                         # everything, results in results/<UTC time>/
#   SERVERS_TO_RUN="kronos-native netty-epoll" ROUNDS=1 DURATION=5 bench/run.sh
set -euo pipefail
cd "$(dirname "$0")/.."
. scripts/servers.sh
SERVERS=${SERVERS_TO_RUN:-$SERVERS}
SERVER_CPUS=${SERVER_CPUS:-0-3}
CLIENT_CPUS=${CLIENT_CPUS:-4-15}
THREADS=${THREADS:-4}
ROUNDS=${ROUNDS:-3}
DURATION=${DURATION:-15}
WARMUP=${WARMUP:-20}
CONNECTIONS=${CONNECTIONS:-256}
WRK_THREADS=${WRK_THREADS:-12}
RATE=${RATE:-60000}            # fixed rate of the latency scenario, requests/s
JVM_OPTS=${JVM_OPTS:--Xmx512m}
export JVM_OPTS
OUT=results/$(date -u +%Y%m%dT%H%M%SZ)
mkdir -p "$OUT"
CSV=$OUT/results.csv
echo "server,scenario,round,rps,p50_us,p90_us,p99_us,p999_us,max_us,errors,non2xx" > "$CSV"
echo "server,startup_ms,idle_rss_kb,peak_rss_kb,cpu_s,requests" > "$OUT/resources.csv"

{
  echo "date: $(date -u)"; echo "git: $(git rev-parse HEAD 2>/dev/null || echo none)"
  echo "kron: $(git -C vendor/kron rev-parse HEAD)"
  echo "docker: $(docker info --format '{{.ServerVersion}} kernel {{.KernelVersion}} {{.NCPU}} cpus {{.MemTotal}} bytes')"
  echo "host: $(sysctl -n machdep.cpu.brand_string 2>/dev/null || uname -a)"
  echo "server cpus $SERVER_CPUS, threads $THREADS; client cpus $CLIENT_CPUS, wrk -t$WRK_THREADS -c$CONNECTIONS"
  echo "rounds $ROUNDS x ${DURATION}s, warmup ${WARMUP}s, fixed rate $RATE/s (oha -w); JVM_OPTS $JVM_OPTS"
  docker run --rm uring-bench java -version 2>&1 | head -1
} > "$OUT/environment.txt"

client() { docker run --rm --network "container:$server_id" --cpuset-cpus "$CLIENT_CPUS" -v "$PWD/bench:/bench:ro" "$@"; }

wrk_run() { # name scenario round path depth
  local line
  line=$(client -e DEPTH="$5" uring-bench wrk -t"$WRK_THREADS" -c"$CONNECTIONS" -d"${DURATION}s" -s /bench/wrk.lua "http://127.0.0.1:8080$4" | grep '^RESULT' | cut -d' ' -f2-)
  echo "$line" | jq -r --arg s "$1" --arg sc "$2" --arg r "$3" '[$s,$sc,$r,.rps,.p50_us,.p90_us,.p99_us,.p999_us,.max_us,.errors,.non2xx]|@csv' | tr -d '"' >> "$CSV"
  requests=$((requests + $(echo "$line" | jq .requests)))
  printf '  %-16s round %s  %10.0f req/s  p99 %9s\n' "$2" "$3" "$(echo "$line" | jq .rps)" "$(echo "$line" | jq -r 'if .p99_us > 0 then "\(.p99_us) us" else "n/a" end')"
}

oha_run() { # name round
  local json
  # Let in-flight HTTP/1 requests finish instead of counting deadline aborts as errors.
  json=$(client uring-bench oha --no-tui --json -z "${DURATION}s" -w -c 64 -q "$RATE" --latency-correction "http://127.0.0.1:8080/users/42")
  echo "$json" | jq -c '{errorDistribution,statusCodeDistribution}' >> "$OUT/$1-oha.jsonl"
  echo "$json" | jq -r --arg s "$1" --arg r "$2" '[$s,"fixed-rate-json",$r,.summary.requestsPerSec,
    (.latencyPercentiles.p50*1e6|floor),(.latencyPercentiles.p90*1e6|floor),(.latencyPercentiles.p99*1e6|floor),(.latencyPercentiles["p99.9"]*1e6|floor),
    (.summary.slowest*1e6|floor),(.errorDistribution|map(.)|add//0),
    (.statusCodeDistribution|to_entries|map(select(.key|startswith("2")|not).value)|add//0)]|@csv' | tr -d '"' >> "$CSV"
  requests=$((requests + $(echo "$json" | jq '.statusCodeDistribution|map(.)|add//0')))
  printf '  %-16s round %s  %10.0f req/s  p99 %6s us\n' "fixed-rate-json" "$2" "$(echo "$json" | jq .summary.requestsPerSec)" "$(echo "$json" | jq '.latencyPercentiles.p99*1e6|floor')"
}

proc() { docker exec "$server_id" bash -c "$1"; }
cleanup_server() {
  if [[ -n ${server_id:-} ]]; then
    docker rm -f "$server_id" >/dev/null 2>&1 || true
    server_id=
  fi
}
server_id=
trap cleanup_server EXIT

for name in $SERVERS; do
  echo "== $name"
  command=$(server_cmd "$name")
  server_id=$(docker run -d --cpuset-cpus "$SERVER_CPUS" --security-opt seccomp=unconfined --ulimit nofile=65536:65536 \
    -e THREADS="$THREADS" -e PIN=1 -v "$PWD:/app:ro" uring-bench sleep infinity)
  start=$(proc 'date +%s%N')
  pid=$(proc "nohup $command >/tmp/server.log 2>&1 & echo \$!")
  proc 'for i in $(seq 1000); do curl -sf -o /dev/null localhost:8080/plaintext && exit 0; sleep 0.01; done; cat /tmp/server.log >&2; exit 1'
  ready=$(proc 'date +%s%N')
  startup_ms=$(( (ready - start) / 1000000 ))
  sleep 1
  idle_rss=$(proc "awk '/VmRSS/{print \$2}' /proc/$pid/status")
  echo "  started in ${startup_ms} ms, idle RSS ${idle_rss} kB"

  client uring-bench wrk -t"$WRK_THREADS" -c"$CONNECTIONS" -d"${WARMUP}s" http://127.0.0.1:8080/users/42 >/dev/null
  client uring-bench wrk -t"$WRK_THREADS" -c"$CONNECTIONS" -d"$((WARMUP / 2))s" http://127.0.0.1:8080/plaintext >/dev/null
  cpu0=$(proc "awk '{print \$14+\$15}' /proc/$pid/stat")
  requests=0

  for round in $(seq "$ROUNDS"); do
    wrk_run "$name" plaintext "$round" /plaintext 1
    wrk_run "$name" json "$round" /users/42 1
    wrk_run "$name" plaintext-pipelined-16 "$round" /plaintext 16
    oha_run "$name" "$round"
  done

  cpu1=$(proc "awk '{print \$14+\$15}' /proc/$pid/stat")
  hz=$(proc 'getconf CLK_TCK')
  peak_rss=$(proc "awk '/VmHWM/{print \$2}' /proc/$pid/status")
  cpu_s=$(awk -v a="$cpu0" -v b="$cpu1" -v hz="$hz" 'BEGIN {printf "%.1f", (b - a) / hz}')
  echo "$name,$startup_ms,$idle_rss,$peak_rss,$cpu_s,$requests" >> "$OUT/resources.csv"
  echo "  peak RSS ${peak_rss} kB, ${cpu_s} CPU s for ${requests} requests"
  proc 'cat /tmp/server.log' > "$OUT/$name.log" 2>&1 || true
  cleanup_server
done

python3 bench/summarize.py "$OUT" | tee "$OUT/summary.md"
