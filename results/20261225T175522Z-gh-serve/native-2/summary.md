# uring-app builds compared

The first build is the reference. Each round ran every build once, one after another, so a round gives one ratio for each other build against the reference on one machine. A change is the median of those ratios; the machines column gives each machine's median, the rounds column the range of every ratio. Values are medians of every round anywhere. CPU µs a request is the server's CPU time over a scenario divided by its responses. 

## native: 1 machine, 5 rounds each

| build | plaintext req/s | plaintext CPU µs | json CPU µs | pipelined req/s | pipelined CPU µs | fixed-rate p50 µs |
|---|---:|---:|---:|---:|---:|---:|
| bench-baseline | 160,332 | 9.84 | 10.54 | 1,796,345 | 1.11 | 561 |
| bench-2faecdb | 159,171 **-0.4%** (-0.4% to -0.4%) | 11.23 **+13.7%** (+13.7% to +13.7%) | 12.14 **+15.2%** (+15.2% to +15.2%) | 1,155,797 **-35.5%** (-35.5% to -35.5%) | 1.72 **+56.0%** (+56.0% to +56.0%) | 576 **+1.9%** (+1.9% to +1.9%) |
| head | 158,622 **-0.9%** (-0.9% to -0.9%) | 11.37 **+16.1%** (+16.1% to +16.1%) | 12.19 **+15.8%** (+15.8% to +15.8%) | 1,100,153 **-38.7%** (-38.7% to -38.7%) | 1.81 **+63.8%** (+63.8% to +63.8%) | 577 **+3.4%** (+3.4% to +3.4%) |

- bench-baseline: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- bench-2faecdb: b3513db [skip ci] The tree of 2faecdb: Attack the servers, and fix what the attacks found 966a63b4604e 9ed7d70fa343 
- head: d45b31c Inline only serveHttp's loop into the caller, and check that HotSpot compiles it 57506ce7cf46 456029b7f6eb 

Server CPUs busy, the median over rounds and machines:
bench-baseline plaintext 1.57, json 1.68, pipelined x16 1.98, fixed-rate json 0.71;
bench-2faecdb plaintext 1.77, json 1.93, pipelined x16 1.99, fixed-rate json 0.76;
head plaintext 1.81, json 1.95, pipelined x16 1.99, fixed-rate json 0.78;

Client errors and non-2xx responses, all rounds: bench-baseline 0, bench-2faecdb 0, head 0.

## Machines

- native-2: AMD EPYC 7763 64-Core Processor, 4 cpus, kernel 7.0.0-1020-azure; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256

- bench-baseline: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- bench-2faecdb: b3513db [skip ci] The tree of 2faecdb: Attack the servers, and fix what the attacks found 966a63b4604e 9ed7d70fa343 
- head: d45b31c Inline only serveHttp's loop into the caller, and check that HotSpot compiles it 57506ce7cf46 456029b7f6eb 
