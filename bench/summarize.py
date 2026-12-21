"""Medians across rounds of results.csv, and resources.csv with requests per CPU second, as Markdown."""
import csv
import statistics
import sys
from collections import defaultdict
from pathlib import Path

out = Path(sys.argv[1])
rows = list(csv.DictReader(open(out / "results.csv")))
servers = list(dict.fromkeys(r["server"] for r in rows))
scenarios = list(dict.fromkeys(r["scenario"] for r in rows))
by = defaultdict(list)
for r in rows:
    by[r["server"], r["scenario"]].append(r)


def latency_ms(rs, key):
    samples = [float(r[key]) for r in rs]
    # wrk can return zero for an unavailable percentile on pipelined runs.
    if any(value <= 0 for value in samples):
        return "—"
    return f"{statistics.median(samples) / 1000:.2f}"


for scenario in scenarios:
    print(f"### {scenario}\n")
    print("| Server | req/s (median) | range | p50 ms | p99 ms | p99.9 ms | errors | non-2xx |")
    print("|---|---:|---:|---:|---:|---:|---:|---:|")
    for s in servers:
        rs = by[s, scenario]
        if not rs:
            continue
        rps = [float(r["rps"]) for r in rs]
        print(f"| {s} | {statistics.median(rps):,.0f} | {min(rps):,.0f}–{max(rps):,.0f} | {latency_ms(rs, 'p50_us')} | "
              f"{latency_ms(rs, 'p99_us')} | {latency_ms(rs, 'p999_us')} | "
              f"{sum(int(float(r['errors'])) for r in rs)} | {sum(int(float(r['non2xx'])) for r in rs)} |")
    print()

if any(float(r[key]) <= 0 for r in rows for key in ("p50_us", "p99_us", "p999_us")):
    print("A dash indicates a missing percentile in at least one round. See [raw measurements](results.csv).\n")

print("### Resources\n")
print("| Server | startup ms | idle RSS MiB | peak RSS MiB | CPU s | requests | requests per CPU s |")
print("|---|---:|---:|---:|---:|---:|---:|")
for r in csv.DictReader(open(out / "resources.csv")):
    cpu = float(r["cpu_s"])
    per = int(r["requests"]) / cpu if cpu else 0
    print(f"| {r['server']} | {r['startup_ms']} | {int(r['idle_rss_kb']) / 1024:.0f} | {int(r['peak_rss_kb']) / 1024:.0f} | "
          f"{cpu:.0f} | {int(r['requests']):,} | {per:,.0f} |")
