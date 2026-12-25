"""Compares the builds that bench/ab.sh measured, on one machine or several: python3 bench/ab-summary.py DIR...

The first build is the reference. Each round ran every build once, one after another, so a round gives one ratio for
each other build against the reference on one machine. A change is the median of those ratios; the machines column
gives each machine's median, the rounds column the range of every ratio. Values are medians of every round anywhere.
CPU µs a request is the server's CPU time over a scenario divided by its responses."""
import csv
import os
import sys
from statistics import median

dirs = sys.argv[1:]
if not dirs:
    sys.exit(__doc__)

results, environments = [], {}
for d in dirs:
    machine = os.path.basename(os.path.normpath(d))
    with open(os.path.join(d, "results.csv")) as f:
        results += [dict(r, machine=machine) for r in csv.DictReader(f)]
    with open(os.path.join(d, "environment.txt")) as f:
        environments[machine] = dict(line.rstrip("\n").split(": ", 1) for line in f if ": " in line)


def cpu_us(r):
    return float(r["cpu_s"]) * 1e6 / float(r["requests"]) if float(r["requests"]) > 0 else 0.0


SCENARIOS = {"plaintext": "plaintext", "json": "json", "pipeline16": "pipelined x16", "fixed-json": "fixed-rate json"}
# (label, scenario, value of a row)
METRICS = [
    ("plaintext, req/s", "plaintext", lambda r: float(r["rps"])),
    ("plaintext, CPU µs a request", "plaintext", cpu_us),
    ("json, req/s", "json", lambda r: float(r["rps"])),
    ("json, CPU µs a request", "json", cpu_us),
    ("pipelined x16, req/s", "pipeline16", lambda r: float(r["rps"])),
    ("pipelined x16, CPU µs a request", "pipeline16", cpu_us),
    ("fixed-rate json, p50 µs", "fixed-json", lambda r: float(r["p50_us"])),
    ("fixed-rate json, p99 µs", "fixed-json", lambda r: float(r["p99_us"])),
    ("fixed-rate json, p99.9 µs", "fixed-json", lambda r: float(r["p999_us"])),
    ("fixed-rate json, CPU µs a request", "fixed-json", cpu_us),
]


def values(kind, build, scenario, value):
    return {(r["machine"], r["round"]): value(r) for r in results
            if r["kind"] == kind and r["build"] == build and r["scenario"] == scenario}


def ratios(kind, build, reference, scenario, value):
    """The ratio of build to reference in each round on each machine."""
    base, other = values(kind, reference, scenario, value), values(kind, build, scenario, value)
    return {k: other[k] / base[k] for k in other if k in base and base[k] > 0 and other[k] > 0}


def per_machine(ratios, machines):
    return [median([v for (m, _), v in ratios.items() if m == machine]) for machine in machines
            if any(m == machine for m, _ in ratios)]


# The columns when there are more than two builds.
WIDE = {
    "plaintext, req/s": "plaintext req/s",
    "plaintext, CPU µs a request": "plaintext CPU µs",
    "json, CPU µs a request": "json CPU µs",
    "pipelined x16, req/s": "pipelined req/s",
    "pipelined x16, CPU µs a request": "pipelined CPU µs",
    "fixed-rate json, p50 µs": "fixed-rate p50 µs",
}


def number(v):
    return f"{v:,.0f}" if v >= 100 else f"{v:.2f}"


def change(ratio):
    return f"{ratio - 1:+.1%}"


print("# uring-app builds compared\n")
print(__doc__.split("\n\n", 1)[1].replace("\n", " "), "\n")
for kind in sorted({r["kind"] for r in results}):
    builds = next(e["builds"].split() for e in environments.values() if e["kind"] == kind)
    machines = sorted(m for m, e in environments.items() if e["kind"] == kind)
    reference, others = builds[0], builds[1:]
    rounds = {r["round"] for r in results if r["kind"] == kind}
    print(f"## {kind}: {len(machines)} machine{'s' if len(machines) > 1 else ''}, {len(rounds)} rounds each\n")
    if len(others) == 1:
        print(f"| | {reference} |" + "".join(f" {b} | change | machines | rounds |" for b in others))
        print("|---|---:|" + "---:|---:|---|---|" * len(others))
        for label, scenario, value in METRICS:
            base = values(kind, reference, scenario, value)
            line = f"| {label} | {number(median(base.values()))} |"
            for b in others:
                r = ratios(kind, b, reference, scenario, value)
                line += (f" {number(median(values(kind, b, scenario, value).values()))} | **{change(median(r.values()))}** |"
                         f" {', '.join(change(v) for v in per_machine(r, machines))} |"
                         f" {change(min(r.values()))} to {change(max(r.values()))} |") if r else " — | | | |"
            print(line)
    else:
        # A row a build: its median and, after the reference's row, its change from the reference with the range of
        # the machines' medians.
        shown = [m for m in METRICS if m[0] in WIDE]
        print("| build | " + " | ".join(WIDE[m[0]] for m in shown) + " |")
        print("|---|" + "---:|" * len(shown))
        for b in builds:
            cells = []
            for label, scenario, value in shown:
                v = number(median(values(kind, b, scenario, value).values()))
                r = ratios(kind, b, reference, scenario, value) if b != reference else {}
                if r:
                    machine = per_machine(r, machines)
                    v += f" **{change(median(r.values()))}** ({change(min(machine))} to {change(max(machine))})"
                cells.append(v)
            print(f"| {b} | " + " | ".join(cells) + " |")
        print()
        for b in builds:
            commit = next((e[b] for e in environments.values() if e["kind"] == kind and b in e), "unknown")
            print(f"- {b}: {commit.split('  ')[0]}")
    print("\nServer CPUs busy, the median over rounds and machines:")
    for b in builds:
        busy = {s: median(float(r["cpu_s"]) / float(r["wall_s"]) for r in results
                          if r["kind"] == kind and r["build"] == b and r["scenario"] == s) for s in SCENARIOS}
        print(f"{b} " + ", ".join(f"{SCENARIOS[s]} {v:.2f}" for s, v in busy.items()) + ";")
    errors = {b: sum(int(r["errors"]) + int(r["non2xx"]) for r in results if r["kind"] == kind and r["build"] == b)
              for b in builds}
    print("\nClient errors and non-2xx responses, all rounds: "
          + ", ".join(f"{b} {n:,}" for b, n in errors.items()) + ".\n")

print("## Machines\n")
for machine, e in sorted(environments.items()):
    print(f"- {machine}: {e.get('cpu', 'unknown')}; {e.get('setup', '')}")
print()
first = next(iter(sorted(environments.items())))[1]
for b in first["builds"].split():
    print(f"- {b}: {first.get(b, 'unknown')}")
