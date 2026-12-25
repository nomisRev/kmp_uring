#!/usr/bin/env bash
# Compares builds of uring-app on one machine, the JVM server or the Native one. Each round starts every build afresh,
# in an order that rotates from round to round, warms it up, and measures plaintext, json and pipelined plaintext at
# full load, and json at a fixed rate for its latency, each with the server's CPU time. A build is a directory
# with uring-app-all.jar and uring-app.kexe, the machine's architecture. Runs in the uring-bench image; the results go
# to OUT (default results/<UTC time>-ab), and bench/ab-summary.py compares them, also across machines.
#
#   bench/ab.sh jvm before=/tmp/before after=/tmp/after
#   SERVER_CPUS=0-1 CLIENT_CPUS=2-3 THREADS=2 WRK_THREADS=2 bench/ab.sh native before=b after=a    # four CPUs
#
# A ratio between builds on one machine is what to trust: machines, even runners of one kind, differ from each other.
set -euo pipefail
kind=${1:?Pass jvm or native, then two or more name=directory builds}
shift
[[ $kind == jvm || $kind == native ]] || { echo "Pass jvm or native, not $kind" >&2; exit 2; }
(($# >= 2)) || { echo "Pass two or more name=directory builds" >&2; exit 2; }
names=()
mounts=()
for build in "$@"; do
  name=${build%%=*}
  dir=$(cd "${build#*=}" && pwd)
  [[ $name =~ ^[a-z0-9-]+$ ]] || { echo "A build's name is lower case letters, digits and dashes: $name" >&2; exit 2; }
  test -f "$dir/uring-app-all.jar" -a -x "$dir/uring-app.kexe" || { echo "$dir lacks uring-app-all.jar or uring-app.kexe" >&2; exit 2; }
  names+=("$name")
  mounts+=(-v "$dir:/builds/$name:ro")
done
cd "$(dirname "$0")/.."
OUT=${OUT:-results/$(date -u +%Y%m%dT%H%M%SZ)-ab}
mkdir -p "$OUT"
OUT=$(cd "$OUT" && pwd)
{
  echo "kind: $kind"
  echo "builds: ${names[*]}"
  for build in "$@"; do
    dir=${build#*=}
    echo "${build%%=*}: $(cat "$dir/commit" 2>/dev/null || echo unknown) $(shasum -a 256 "$dir/uring-app-all.jar" "$dir/uring-app.kexe" | awk '{printf "%s ", substr($1, 1, 12)}')"
  done
  echo "setup: server cpus ${SERVER_CPUS:-0-3}, threads ${THREADS:-4}; client cpus ${CLIENT_CPUS:-4-15}, wrk -t${WRK_THREADS:-12} -c${CONNECTIONS:-256}"
  echo "rounds: ${ROUNDS:-3} x ${DURATION:-10}s a scenario, warm-up ${WARMUP:-10}s json + $((${WARMUP:-10} / 2))s plaintext, fixed rate ${RATE:-60000}/s"
  cpu=$(lscpu 2>/dev/null | sed -n 's/^Model name: *//p' | head -1 || true)
  echo "cpu: ${cpu:-$(sysctl -n machdep.cpu.brand_string 2>/dev/null)}, $(docker info --format '{{.NCPU}} cpus, kernel {{.KernelVersion}}')"
  echo "java: $(docker run --rm uring-bench java -version 2>&1 | head -1)"
} | tee "$OUT/environment.txt"
echo 'kind,build,scenario,round,rps,p50_us,p90_us,p99_us,p999_us,max_us,errors,non2xx,requests,cpu_s,wall_s' > "$OUT/results.csv"

docker run -i --rm --network none --security-opt seccomp=unconfined --ulimit nofile=65536:65536 \
  "${mounts[@]}" -v "$PWD/bench/wrk.lua:/wrk.lua:ro" -v "$OUT:/out" \
  -e KIND="$kind" -e NAMES="${names[*]}" -e SERVER_CPUS="${SERVER_CPUS:-0-3}" -e CLIENT_CPUS="${CLIENT_CPUS:-4-15}" \
  -e THREADS="${THREADS:-4}" -e PIN=1 -e WRK_THREADS="${WRK_THREADS:-12}" -e CONNECTIONS="${CONNECTIONS:-256}" \
  -e ROUNDS="${ROUNDS:-3}" -e DURATION="${DURATION:-10}" -e WARMUP="${WARMUP:-10}" -e RATE="${RATE:-60000}" \
  uring-bench bash -seu <<'RUN' 2> >(tee "$OUT/diagnostics.log" >&2)
set -o pipefail
url=http://127.0.0.1:8080
read -ra names <<< "$NAMES"
hz=$(getconf CLK_TCK)
client() { taskset -c "$CLIENT_CPUS" "$@"; }
ticks() { awk '{print $14 + $15}' "/proc/$pid/stat"; }
# The server's CPU time and the wall time over a scenario: a server that kept fewer CPUs busy than it had was not what
# limited the rate.
measure() { ticks0=$(ticks); start=$(date +%s%N); }
record() { # scenario values requests
  local cpu wall
  cpu=$(awk -v a="$ticks0" -v b="$(ticks)" -v hz="$hz" 'BEGIN {printf "%.2f", (b - a) / hz}')
  wall=$(awk -v a="$start" -v b="$(date +%s%N)" 'BEGIN {printf "%.2f", (b - a) / 1e9}')
  echo "$KIND,$name,$1,$round,$2,$3,$cpu,$wall" >> /out/results.csv
  printf '  %-10s %-10s %s, %s s of server CPU in %s s\n' "$name" "$1" "$4" "$cpu" "$wall" >&2
}
throughput() { # scenario path depth
  local line
  measure
  line=$(DEPTH="$3" client wrk -t"$WRK_THREADS" -c"$CONNECTIONS" -d"${DURATION}s" -s /wrk.lua "$url$2" | sed -n 's/^RESULT //p')
  record "$1" "$(jq -er '[.rps,.p50_us,.p90_us,.p99_us,.p999_us,.max_us,.errors,.non2xx]|join(",")' <<< "$line")" \
    "$(jq .requests <<< "$line")" "$(jq '.rps|floor' <<< "$line") req/s"
}
fixed() {
  local json
  measure
  # -w lets the requests in flight finish, not count as errors when the time is up.
  json=$(client oha --no-tui --json -z "${DURATION}s" -w -c 64 -q "$RATE" --latency-correction "$url/users/42")
  record fixed-json "$(jq -er '[.summary.requestsPerSec,(.latencyPercentiles|(.p50,.p90,.p99,."p99.9")*1e6|round),
    (.summary.slowest*1e6|round),(.errorDistribution|map(.)|add//0),
    (.statusCodeDistribution|to_entries|map(select(.key|startswith("2")|not).value)|add//0)]|join(",")' <<< "$json")" \
    "$(jq '.statusCodeDistribution|map(.)|add//0' <<< "$json")" "$(jq '.latencyPercentiles.p99*1e6|floor' <<< "$json") us p99"
}
for round in $(seq "$ROUNDS"); do
  for i in "${!names[@]}"; do
    name=${names[$(((round - 1 + i) % ${#names[@]}))]}
    echo "round $round: $name" >&2
    if [[ $KIND == jvm ]]; then
      taskset -c "$SERVER_CPUS" java -Xmx512m --enable-native-access=ALL-UNNAMED -jar "/builds/$name/uring-app-all.jar" >/tmp/server.log 2>&1 &
    else
      taskset -c "$SERVER_CPUS" "/builds/$name/uring-app.kexe" >/tmp/server.log 2>&1 &
    fi
    pid=$!
    for attempt in $(seq 200); do
      curl -sf -o /dev/null "$url/plaintext" && break
      sleep 0.05
    done
    [[ $(curl -sf "$url/users/42") == '{"id":42,"name":"Ada"}' ]] || { cat /tmp/server.log >&2; exit 1; }
    client wrk -t"$WRK_THREADS" -c"$CONNECTIONS" -d"${WARMUP}s" "$url/users/42" >/dev/null
    client wrk -t"$WRK_THREADS" -c"$CONNECTIONS" -d"$((WARMUP / 2))s" "$url/plaintext" >/dev/null
    throughput plaintext /plaintext 1
    throughput json /users/42 1
    throughput pipeline16 /plaintext 16
    fixed
    kill "$pid"
    wait "$pid" || true
    { grep -E 'Exception|Error' /tmp/server.log || true; } | sort | uniq -c | sed "s/^/  $name round $round: /" >&2
  done
done
RUN
rows=$(($(wc -l < "$OUT/results.csv") - 1))
test "$rows" -eq $((4 * ${ROUNDS:-3} * $#)) || { echo "expected $((4 * ${ROUNDS:-3} * $#)) results, got $rows" >&2; exit 1; }
python3 bench/ab-summary.py "$OUT" | tee "$OUT/summary.md"
