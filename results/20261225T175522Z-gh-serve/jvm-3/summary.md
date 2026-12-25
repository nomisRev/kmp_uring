# uring-app builds compared

The first build is the reference. Each round ran every build once, one after another, so a round gives one ratio for each other build against the reference on one machine. A change is the median of those ratios; the machines column gives each machine's median, the rounds column the range of every ratio. Values are medians of every round anywhere. CPU µs a request is the server's CPU time over a scenario divided by its responses. 

## jvm: 1 machine, 5 rounds each

| build | plaintext req/s | plaintext CPU µs | json CPU µs | pipelined req/s | pipelined CPU µs | fixed-rate p50 µs |
|---|---:|---:|---:|---:|---:|---:|
| bench-baseline | 194,599 | 7.01 | 7.14 | 2,320,281 | 0.55 | 379 |
| bench-2faecdb | 193,432 **-0.5%** (-0.5% to -0.5%) | 7.57 **+8.1%** (+8.1% to +8.1%) | 7.37 **+1.9%** (+1.9% to +1.9%) | 2,099,012 **-9.4%** (-9.4% to -9.4%) | 0.87 **+59.2%** (+59.2% to +59.2%) | 378 **-0.3%** (-0.3% to -0.3%) |
| head | 193,946 **-0.2%** (-0.2% to -0.2%) | 7.33 **+4.6%** (+4.6% to +4.6%) | 7.48 **+3.6%** (+3.6% to +3.6%) | 2,111,336 **-8.7%** (-8.7% to -8.7%) | 0.79 **+42.4%** (+42.4% to +42.4%) | 375 **-2.1%** (-2.1% to -2.1%) |

- bench-baseline: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- bench-2faecdb: b3513db [skip ci] The tree of 2faecdb: Attack the servers, and fix what the attacks found 966a63b4604e 9ed7d70fa343 
- head: d45b31c Inline only serveHttp's loop into the caller, and check that HotSpot compiles it 57506ce7cf46 456029b7f6eb 

Server CPUs busy, the median over rounds and machines:
bench-baseline plaintext 1.36, json 1.38, pipelined x16 1.28, fixed-rate json 0.49;
bench-2faecdb plaintext 1.46, json 1.44, pipelined x16 1.81, fixed-rate json 0.53;
head plaintext 1.42, json 1.45, pipelined x16 1.66, fixed-rate json 0.51;

Client errors and non-2xx responses, all rounds: bench-baseline 0, bench-2faecdb 0, head 0.

## Machines

- jvm-3: AMD EPYC 9V74 80-Core Processor, 4 cpus, kernel 7.0.0-1020-azure; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256

- bench-baseline: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- bench-2faecdb: b3513db [skip ci] The tree of 2faecdb: Attack the servers, and fix what the attacks found 966a63b4604e 9ed7d70fa343 
- head: d45b31c Inline only serveHttp's loop into the caller, and check that HotSpot compiles it 57506ce7cf46 456029b7f6eb 
