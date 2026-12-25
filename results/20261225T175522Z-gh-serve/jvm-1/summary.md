# uring-app builds compared

The first build is the reference. Each round ran every build once, one after another, so a round gives one ratio for each other build against the reference on one machine. A change is the median of those ratios; the machines column gives each machine's median, the rounds column the range of every ratio. Values are medians of every round anywhere. CPU µs a request is the server's CPU time over a scenario divided by its responses. 

## jvm: 1 machine, 5 rounds each

| build | plaintext req/s | plaintext CPU µs | json CPU µs | pipelined req/s | pipelined CPU µs | fixed-rate p50 µs |
|---|---:|---:|---:|---:|---:|---:|
| bench-baseline | 194,362 | 7.10 | 7.11 | 2,317,842 | 0.56 | 378 |
| bench-2faecdb | 194,026 **-0.2%** (-0.2% to -0.2%) | 7.50 **+4.4%** (+4.4% to +4.4%) | 7.53 **+6.2%** (+6.2% to +6.2%) | 2,099,557 **-9.2%** (-9.2% to -9.2%) | 0.86 **+54.4%** (+54.4% to +54.4%) | 380 **+0.8%** (+0.8% to +0.8%) |
| head | 194,091 **-0.2%** (-0.2% to -0.2%) | 7.32 **+0.8%** (+0.8% to +0.8%) | 7.41 **+4.1%** (+4.1% to +4.1%) | 2,109,360 **-8.7%** (-8.7% to -8.7%) | 0.79 **+42.0%** (+42.0% to +42.0%) | 379 **+0.0%** (+0.0% to +0.0%) |

- bench-baseline: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- bench-2faecdb: b3513db [skip ci] The tree of 2faecdb: Attack the servers, and fix what the attacks found 966a63b4604e 9ed7d70fa343 
- head: d45b31c Inline only serveHttp's loop into the caller, and check that HotSpot compiles it 57506ce7cf46 456029b7f6eb 

Server CPUs busy, the median over rounds and machines:
bench-baseline plaintext 1.38, json 1.38, pipelined x16 1.30, fixed-rate json 0.49;
bench-2faecdb plaintext 1.45, json 1.46, pipelined x16 1.80, fixed-rate json 0.53;
head plaintext 1.42, json 1.43, pipelined x16 1.65, fixed-rate json 0.52;

Client errors and non-2xx responses, all rounds: bench-baseline 0, bench-2faecdb 0, head 0.

## Machines

- jvm-1: AMD EPYC 9V74 80-Core Processor, 4 cpus, kernel 7.0.0-1020-azure; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256

- bench-baseline: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- bench-2faecdb: b3513db [skip ci] The tree of 2faecdb: Attack the servers, and fix what the attacks found 966a63b4604e 9ed7d70fa343 
- head: d45b31c Inline only serveHttp's loop into the caller, and check that HotSpot compiles it 57506ce7cf46 456029b7f6eb 
