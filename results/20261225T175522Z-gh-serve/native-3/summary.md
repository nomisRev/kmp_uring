# uring-app builds compared

The first build is the reference. Each round ran every build once, one after another, so a round gives one ratio for each other build against the reference on one machine. A change is the median of those ratios; the machines column gives each machine's median, the rounds column the range of every ratio. Values are medians of every round anywhere. CPU µs a request is the server's CPU time over a scenario divided by its responses. 

## native: 1 machine, 5 rounds each

| build | plaintext req/s | plaintext CPU µs | json CPU µs | pipelined req/s | pipelined CPU µs | fixed-rate p50 µs |
|---|---:|---:|---:|---:|---:|---:|
| bench-baseline | 195,868 | 7.65 | 8.07 | 2,347,355 | 0.83 | 363 |
| bench-2faecdb | 195,095 **-0.5%** (-0.5% to -0.5%) | 8.17 **+7.8%** (+7.8% to +7.8%) | 9.23 **+12.3%** (+12.3% to +12.3%) | 1,587,034 **-32.4%** (-32.4% to -32.4%) | 1.25 **+50.8%** (+50.8% to +50.8%) | 376 **+4.7%** (+4.7% to +4.7%) |
| head | 194,793 **-0.6%** (-0.6% to -0.6%) | 8.48 **+10.4%** (+10.4% to +10.4%) | 9.34 **+16.3%** (+16.3% to +16.3%) | 1,535,565 **-34.6%** (-34.6% to -34.6%) | 1.30 **+56.1%** (+56.1% to +56.1%) | 379 **+1.4%** (+1.4% to +1.4%) |

- bench-baseline: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- bench-2faecdb: b3513db [skip ci] The tree of 2faecdb: Attack the servers, and fix what the attacks found 966a63b4604e 9ed7d70fa343 
- head: d45b31c Inline only serveHttp's loop into the caller, and check that HotSpot compiles it 57506ce7cf46 456029b7f6eb 

Server CPUs busy, the median over rounds and machines:
bench-baseline plaintext 1.49, json 1.59, pipelined x16 1.95, fixed-rate json 0.54;
bench-2faecdb plaintext 1.59, json 1.79, pipelined x16 1.99, fixed-rate json 0.57;
head plaintext 1.65, json 1.83, pipelined x16 1.99, fixed-rate json 0.58;

Client errors and non-2xx responses, all rounds: bench-baseline 0, bench-2faecdb 0, head 0.

## Machines

- native-3: AMD EPYC 9V74 80-Core Processor, 4 cpus, kernel 7.0.0-1020-azure; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256

- bench-baseline: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- bench-2faecdb: b3513db [skip ci] The tree of 2faecdb: Attack the servers, and fix what the attacks found 966a63b4604e 9ed7d70fa343 
- head: d45b31c Inline only serveHttp's loop into the caller, and check that HotSpot compiles it 57506ce7cf46 456029b7f6eb 
