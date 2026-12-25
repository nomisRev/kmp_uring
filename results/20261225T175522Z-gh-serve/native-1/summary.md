# uring-app builds compared

The first build is the reference. Each round ran every build once, one after another, so a round gives one ratio for each other build against the reference on one machine. A change is the median of those ratios; the machines column gives each machine's median, the rounds column the range of every ratio. Values are medians of every round anywhere. CPU µs a request is the server's CPU time over a scenario divided by its responses. 

## native: 1 machine, 5 rounds each

| build | plaintext req/s | plaintext CPU µs | json CPU µs | pipelined req/s | pipelined CPU µs | fixed-rate p50 µs |
|---|---:|---:|---:|---:|---:|---:|
| bench-baseline | 195,700 | 7.62 | 8.00 | 2,331,999 | 0.83 | 377 |
| bench-2faecdb | 195,159 **-0.2%** (-0.2% to -0.2%) | 8.25 **+8.1%** (+8.1% to +8.1%) | 9.22 **+14.7%** (+14.7% to +14.7%) | 1,594,005 **-31.7%** (-31.7% to -31.7%) | 1.25 **+50.3%** (+50.3% to +50.3%) | 374 **-0.5%** (-0.5% to -0.5%) |
| head | 194,206 **-0.8%** (-0.8% to -0.8%) | 8.37 **+10.9%** (+10.9% to +10.9%) | 9.24 **+15.4%** (+15.4% to +15.4%) | 1,535,387 **-34.1%** (-34.1% to -34.1%) | 1.30 **+56.1%** (+56.1% to +56.1%) | 374 **-1.3%** (-1.3% to -1.3%) |

- bench-baseline: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- bench-2faecdb: b3513db [skip ci] The tree of 2faecdb: Attack the servers, and fix what the attacks found 966a63b4604e 9ed7d70fa343 
- head: d45b31c Inline only serveHttp's loop into the caller, and check that HotSpot compiles it 57506ce7cf46 456029b7f6eb 

Server CPUs busy, the median over rounds and machines:
bench-baseline plaintext 1.49, json 1.56, pipelined x16 1.94, fixed-rate json 0.53;
bench-2faecdb plaintext 1.61, json 1.79, pipelined x16 1.99, fixed-rate json 0.57;
head plaintext 1.63, json 1.78, pipelined x16 1.99, fixed-rate json 0.58;

Client errors and non-2xx responses, all rounds: bench-baseline 0, bench-2faecdb 0, head 0.

## Machines

- native-1: AMD EPYC 9V74 80-Core Processor, 4 cpus, kernel 7.0.0-1020-azure; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256

- bench-baseline: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- bench-2faecdb: b3513db [skip ci] The tree of 2faecdb: Attack the servers, and fix what the attacks found 966a63b4604e 9ed7d70fa343 
- head: d45b31c Inline only serveHttp's loop into the caller, and check that HotSpot compiles it 57506ce7cf46 456029b7f6eb 
