"""Runs the HTTP Garden's origins without its REPL: scripts/garden.sh starts it in a container.

It sits one folder below the Garden's files, as tools/ does, because tools/targets.py finds docker-compose.yml,
quirks.yml and external-services.yml at ../ from sys.path[0].

  servers                      list the origin servers the Garden can see
  check [payload ...]          send payloads, print each server's interpretation and the disagreements
  fuzz -n N                    mutate seeds N times (tools/mutations.py) and print new disagreements

Payloads: on the command line in REPL syntax ('GET / HTTP/1.1\\r\\nHost: a\\r\\n\\r\\n'), or with
--file F (one per line: a REPL-syntax string, a Python bytes literal, or a list of bytes literals
for a stream sent in several pieces; '#' starts a comment line), or --trophies (the payloads in
TROPHIES.md). A stream of several pieces is sent piece by piece, with a read in between.
"""

import argparse
import ast
import json
import random
import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "tools"))

from diff import ErrorType, categorize_discrepancy  # noqa: E402
from fanout import fanout  # noqa: E402
from http1 import HTTPRequest, HTTPResponse  # noqa: E402
from mutations import mutate  # noqa: E402
from targets import ORIGIN_DICT, Server  # noqa: E402

GARDEN = Path(__file__).resolve().parent.parent

# The seeds of the fuzzer that upstream removed in 5e260b6 (tools/fuzz.py), plus a pipelined pair.
DEFAULT_SEEDS: list[list[bytes]] = [
    [b"GET / HTTP/1.1\r\nHost: whatever\r\n\r\n"],
    [b"POST / HTTP/1.1\r\nHost: whatever\r\nTransfer-Encoding: chunked\r\n\r\n1\r\nZ\r\n0\r\n\r\n"],
    [b"GET / HTTP/1.1\r\nHost: whatever\r\n\r\n"] * 2,
    [b"GET / HTTP/1.1\r\nHost: whatever\r\n\r\nGET /b HTTP/1.1\r\nHost: whatever\r\n\r\n"],
]

AGREE = (ErrorType.OK, ErrorType.RESPONSE_DISCREPANCY)  # as `grid` shows them: both rejected = agreement


def repl_bytes(s: str) -> bytes:
    """The REPL's own escaping (tools/repl.py, `payload`)."""
    return s.encode("latin1").decode("unicode-escape").encode("latin1")


def parse_payload_line(line: str) -> list[bytes] | None:
    line = line.strip()
    if not line or line.startswith("#"):
        return None
    if line.startswith(("b'", 'b"', "[")):
        v = ast.literal_eval(line)
        return [v] if isinstance(v, bytes) else list(v)
    return [repl_bytes(line)]


def trophy_payloads() -> list[list[bytes]]:
    result = []
    for line in (GARDEN / "TROPHIES.md").read_text(encoding="utf-8").splitlines():
        if "Payload:" not in line:
            continue
        pieces = re.findall(r"`([^`]*)`", line)
        if pieces and not pieces[0].startswith("PRI * HTTP/2.0"):
            result.append([repl_bytes(p) for p in pieces])
    return result


def refused_body(r1, r2) -> bool:
    """r1 is a rejection (or nothing), r2 a request that carried a body or framing headers."""
    return (r1 is None or isinstance(r1, HTTPResponse)) and isinstance(r2, HTTPRequest) and (
        r2.body != b"" or r2.has_header(b"transfer-encoding") or any(
            k.lower() == b"content-length" and v.strip() not in (b"", b"0") for k, v in r2.headers))


def compare(pts1, pts2, s1: Server, s2: Server, refuses_bodies: set[str]) -> ErrorType:
    """categorize_discrepancy (tools/diff.py), except that a server named in refuses_bodies may
    reject a request that the other server accepted with a body: the streams are cut there."""
    for i in range(max(len(pts1), len(pts2))):
        r1 = pts1[i] if i < len(pts1) else None
        r2 = pts2[i] if i < len(pts2) else None
        if (s1.name in refuses_bodies and refused_body(r1, r2)) or (s2.name in refuses_bodies and refused_body(r2, r1)):
            pts1, pts2 = pts1[:i], pts2[:i]
            break
    return categorize_discrepancy(pts1, pts2, s1, s2)


def show(r) -> str:
    if isinstance(r, HTTPResponse):
        return f"HTTPResponse {r.code.decode('latin1')}"
    return (f"HTTPRequest(method={r.method!r}, uri={r.uri!r}, version={r.version!r}, "
            f"headers={sorted((k.lower(), v) for k, v in r.headers)!r}, body={r.body!r})")


def pick_servers(names: str | None) -> list[Server]:
    if not names:
        return list(ORIGIN_DICT.values())
    missing = [n for n in names.split(",") if n not in ORIGIN_DICT]
    if missing:
        sys.exit(f"Not running or not an origin: {', '.join(missing)}. Running origins: {', '.join(ORIGIN_DICT)}")
    return [ORIGIN_DICT[n] for n in names.split(",")]


def disagreements(payload, servers, focus, refuses_bodies):
    pts = fanout(payload, servers)
    pairs = []
    for i, (s1, p1) in enumerate(zip(servers, pts)):
        for s2, p2 in list(zip(servers, pts))[i + 1:]:
            if focus and focus not in (s1.name, s2.name):
                continue
            kind = compare(p1, p2, s1, s2, refuses_bodies)
            if kind not in AGREE:
                pairs.append((s1.name, s2.name, kind.name))
    return pts, pairs


def cmd_servers(_args) -> None:
    for s in ORIGIN_DICT.values():
        print(f"{s.name:20} {s.address}:{s.port} tls={s.requires_tls} timeout={s.timeout}")


def gather_payloads(args) -> list[list[bytes]]:
    payloads = [[repl_bytes(p) for p in args.payload]] if args.payload else []
    if args.file:
        payloads += [p for p in map(parse_payload_line, Path(args.file).read_text(encoding="latin1").splitlines()) if p]
    if args.trophies:
        payloads += trophy_payloads()
    return payloads


def cmd_check(args) -> None:
    servers = pick_servers(args.servers)
    refuses = set(args.refuses_bodies.split(",")) if args.refuses_bodies else set()
    payloads = gather_payloads(args) or DEFAULT_SEEDS
    found = 0
    for payload in payloads:
        pts, pairs = disagreements(payload, servers, args.focus, refuses)
        if pairs or not args.only_diffs:
            print("=" * 100)
            print("payload:", " ".join(repr(p) for p in payload))
            for s, p in zip(servers, pts):
                print(f"  {s.name}:" + ("" if p else " (nothing)"))
                for r in p:
                    print(f"    {show(r)}")
            for a, b, kind in pairs:
                print(f"  DISAGREE {a} vs {b}: {kind}")
            if args.jsonl:
                with open(args.jsonl, "a", encoding="utf-8") as f:
                    f.write(json.dumps({"payload": [p.decode("latin1") for p in payload], "disagreements": pairs}) + "\n")
        found += bool(pairs)
    print(f"\n{found} of {len(payloads)} payloads with disagreements")


def cmd_fuzz(args) -> None:
    servers = pick_servers(args.servers)
    refuses = set(args.refuses_bodies.split(",")) if args.refuses_bodies else set()
    rng_seed = args.rng_seed if args.rng_seed is not None else random.randrange(2**32)
    random.seed(rng_seed)
    print(f"rng seed {rng_seed}", file=sys.stderr)
    seeds = gather_payloads(args) or [list(s) for s in DEFAULT_SEEDS]
    # Disagreements the seeds already show are known; report only new sets of disagreeing pairs.
    known = {frozenset(disagreements(s, servers, args.focus, refuses)[1]) for s in seeds}
    found = 0
    for n in range(args.iterations):
        try:
            payload = mutate(random.choice(seeds))
        except Exception:  # some mutations fail on some inputs
            continue
        pts, pairs = disagreements(payload, servers, args.focus, refuses)
        key = frozenset(pairs)
        if not pairs:
            seeds.append(payload)  # agreed: keep it as a seed to mutate further
        elif key not in known:
            known.add(key)
            found += 1
            print("=" * 100)
            print(f"[{n}] payload:", " ".join(repr(p) for p in payload))
            for s, p in zip(servers, pts):
                print(f"  {s.name}: " + ("; ".join(show(r) for r in p) or "(nothing)"))
            for a, b, kind in pairs:
                print(f"  DISAGREE {a} vs {b}: {kind}")
            sys.stdout.flush()
            if args.jsonl:
                with open(args.jsonl, "a", encoding="utf-8") as f:
                    f.write(json.dumps({"iteration": n, "payload": [p.decode("latin1") for p in payload], "disagreements": pairs}) + "\n")
        if args.progress and n % args.progress == 0:
            print(f"... {n}/{args.iterations}, {found} new", file=sys.stderr)
    print(f"\n{found} new disagreement patterns in {args.iterations} iterations (rng seed {rng_seed})")


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    sub.add_parser("servers").set_defaults(func=cmd_servers)
    for name, func in (("check", cmd_check), ("fuzz", cmd_fuzz)):
        p = sub.add_parser(name)
        p.set_defaults(func=func)
        p.add_argument("payload", nargs="*", help="payload pieces in REPL syntax (one stream)")
        p.add_argument("--servers", help="comma-separated origin names (default: all running origins)")
        p.add_argument("--focus", help="report only disagreements involving this server")
        p.add_argument("--refuses-bodies", help="comma-separated servers whose rejection of a request with a body is fine")
        p.add_argument("--file", help="payload file, one stream per line")
        p.add_argument("--trophies", action="store_true", help="add the payloads from TROPHIES.md")
        p.add_argument("--jsonl", help="also append results to this JSON-lines file")
        if name == "check":
            p.add_argument("--only-diffs", action="store_true", help="print only payloads with disagreements")
        else:
            p.add_argument("-n", "--iterations", type=int, default=1000)
            p.add_argument("--rng-seed", type=int)
            p.add_argument("--progress", type=int, default=0, help="print progress every N iterations")
    args = ap.parse_args()
    args.func(args)


if __name__ == "__main__":
    main()
