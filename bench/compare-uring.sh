#!/usr/bin/env bash
# Compare two frozen app fat JARs. Run on a 16-CPU engine with the uring-bench image.
set -euo pipefail
absolute() { echo "$(cd "$(dirname "$1")" && pwd)/$(basename "$1")"; }
before=$(absolute "${1:?Pass the original fat JAR}")
after=$(absolute "${2:-$(dirname "$0")/../uring-app/build/libs/uring-app-all.jar}")
test -f "$before" && test -f "$after"
cd "$(dirname "$0")/.."
out=results/$(date -u +%Y%m%dT%H%M%SZ)-uring-ab
mkdir "$out"
echo "$out"
{
  echo 'Order rotates across rounds. Fresh JVM each time. Server CPUs 0-3, client CPUs 4-15.'
  echo 'Java -Xmx512m, 4 pinned proactors. Warm-up 10s JSON + 5s plaintext.'
  echo '6s per wrk scenario. wrk -t12 -c256. oha -n360000 -c64 -q60000 --latency-correction.'
  echo 'SHA-256 before, after'
  shasum -a 256 "$before" "$after" | awk '{print $1}'
  docker info --format '{{.ServerVersion}} kernel {{.KernelVersion}} {{.NCPU}} cpus'
  docker run --rm uring-bench java -version 2>&1
} >"$out/environment.txt"
echo 'server,scenario,round,rps,p50_us,p90_us,p99_us,p999_us,max_us,errors,non2xx' >"$out/results.csv"
docker run -i --rm --network none --security-opt seccomp=unconfined --ulimit nofile=65536:65536 \
  -v "$before:/before.jar:ro" -v "$after:/after.jar:ro" -v "$PWD/bench/wrk.lua:/wrk.lua:ro" \
  -e THREADS=4 -e PIN=1 uring-bench bash -seu <<'RUN' 2> >(tee "$out/diagnostics.log" >&2) | tee -a "$out/results.csv"
set -o pipefail
url=http://127.0.0.1:8080
client() { taskset -c 4-15 "$@"; }
throughput() {
  DEPTH="$3" client wrk -t12 -c256 -d6s -s /wrk.lua "$url/$2" |
    sed -n 's/^RESULT //p' |
    jq -er --arg name "$name" --arg s "$1" --arg r "$round" \
      '[$name,$s,$r,.rps,.p50_us,.p90_us,.p99_us,.p999_us,.max_us,.errors,.non2xx]|join(",")'
}
variants=(before panama jni)
for round in 1 2 3; do
  for i in 0 1 2; do
    name=${variants[$(((round-1+i)%3))]}
    jar=/after.jar
    opts=()
    case "$name" in
      before) jar=/before.jar ;;
      jni) opts=(-Djdk.util.jar.version=17) ;;
    esac
    taskset -c 0-3 java -Xmx512m --enable-native-access=ALL-UNNAMED "${opts[@]}" -jar "$jar" >/tmp/server.log 2>&1 &
    pid=$!
    for attempt in $(seq 100); do
      curl -sf "$url/plaintext" >/dev/null && break
      sleep 0.1
    done
    [[ $(curl -sf "$url/users/42") == '{"id":42,"name":"Ada"}' ]] || { cat /tmp/server.log >&2; exit 1; }
    client wrk -t12 -c256 -d10s "$url/users/42" >/dev/null
    client wrk -t12 -c256 -d5s "$url/plaintext" >/dev/null
    throughput plaintext plaintext 1
    throughput json users/42 1
    throughput pipeline16 plaintext 16
    client oha --no-tui --json -n 360000 -c 64 -q 60000 --latency-correction "$url/users/42" |
      tee >(jq -c --arg name "$name" --arg round "$round" '[$name,$round,.errorDistribution,.statusCodeDistribution]' >&2) |
      jq -er --arg name "$name" --arg r "$round" \
        '[$name,"fixed-json",$r,.summary.requestsPerSec,
          (.latencyPercentiles | (.p50,.p90,.p99,."p99.9")*1e6 | round),
          (.summary.slowest * 1e6 | round),(.errorDistribution|map(.)|add//0),
          (.statusCodeDistribution|to_entries|map(select(.key|startswith("2")|not).value)|add//0)] | join(",")'
    kill "$pid"
    wait "$pid" || true
    echo "$name round $round server exceptions" >&2
    { grep Exception /tmp/server.log || true; } | sort | uniq -c >&2
  done
done
RUN
test "$(wc -l < "$out/results.csv")" -eq 37
python3 - "$out/results.csv" <<'PY' | tee "$out/summary.md"
import csv
import sys
from statistics import median

with open(sys.argv[1]) as f:
    rows = list(csv.DictReader(f))

print("# io_uring JVM comparison\n")
print("Rates and latency percentiles are medians of three rounds. Ranges show the slowest and fastest rounds.")
print("The baseline is the original Panama app. The updated JAR runs on the same JDK with default Panama or forced JNI.")
print("The fixed-rate JSON client targets 60,000 requests/s with latency correction. Pipeline latency covers a batch of 16 requests.\n")
print("| Workload | Version | req/s | req/s range | Δ req/s | p50 µs | p99 µs | Δ p99 | p99.9 µs | errors | non-2xx |")
print("|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|")
for scenario in ("plaintext", "json", "pipeline16", "fixed-json"):
    for server in ("before", "panama", "jni"):
        group = [r for r in rows if r["scenario"] == scenario and r["server"] == server]
        assert sorted(r["round"] for r in group) == ["1", "2", "3"]
        def values(key):
            return [float(r[key]) for r in group]
        rates = values("rps")
        rps = median(rates)
        def percentile(key):
            samples = values(key)
            return median(samples) if min(samples) > 0 else None
        p50, p99, p999 = [percentile(key) for key in ("p50_us", "p99_us", "p999_us")]
        if server == "before":
            base, latency = rps, p99
        rate_change = "—" if server == "before" or scenario == "fixed-json" else f"{rps/base-1:+.1%}"
        p99_change = "—" if server == "before" or not latency or not p99 else f"{p99/latency-1:+.1%}"
        def display(value):
            return "—" if value is None else f"{value:,.0f}"
        print(f"| {scenario} | {server} | {rps:,.0f} | {min(rates):,.0f}–{max(rates):,.0f} | "
              f"{rate_change} | {display(p50)} | {display(p99)} | {p99_change} | {display(p999)} | "
              f"{sum(values('errors')):.0f} | {sum(values('non2xx')):.0f} |")
if any(float(r[key]) <= 0 for r in rows for key in ("p50_us", "p99_us", "p999_us")):
    print("\nLatency values and comparisons are omitted if any contributing round lacks a valid percentile.")
print("\nErrors and non-2xx counts are totals across all three rounds. See [measurements](results.csv) and [environment](environment.txt).")
PY
