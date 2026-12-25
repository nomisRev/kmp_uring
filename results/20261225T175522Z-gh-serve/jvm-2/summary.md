# uring-app builds compared

The first build is the reference. Each round ran every build once, one after another, so a round gives one ratio for each other build against the reference on one machine. A change is the median of those ratios; the machines column gives each machine's median, the rounds column the range of every ratio. Values are medians of every round anywhere. CPU µs a request is the server's CPU time over a scenario divided by its responses. 

## jvm: 1 machine, 5 rounds each

| build | plaintext req/s | plaintext CPU µs | json CPU µs | pipelined req/s | pipelined CPU µs | fixed-rate p50 µs |
|---|---:|---:|---:|---:|---:|---:|
| bench-baseline | 386,736 | 3.93 | 4.00 | 3,945,689 | 0.37 | 257 |
| bench-2faecdb | 374,642 **-3.2%** (-3.2% to -3.2%) | 4.34 **+10.4%** (+10.4% to +10.4%) | 4.40 **+9.1%** (+9.1% to +9.1%) | 3,281,912 **-17.7%** (-17.7% to -17.7%) | 0.61 **+62.5%** (+62.5% to +62.5%) | 280 **+8.5%** (+8.5% to +8.5%) |
| head | 378,893 **-2.1%** (-2.1% to -2.1%) | 4.27 **+7.7%** (+7.7% to +7.7%) | 4.30 **+6.7%** (+6.7% to +6.7%) | 3,425,365 **-12.7%** (-12.7% to -12.7%) | 0.56 **+50.4%** (+50.4% to +50.4%) | 274 **+6.6%** (+6.6% to +6.6%) |

- bench-baseline: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- bench-2faecdb: b3513db [skip ci] The tree of 2faecdb: Attack the servers, and fix what the attacks found 966a63b4604e 9ed7d70fa343 
- head: d45b31c Inline only serveHttp's loop into the caller, and check that HotSpot compiles it 57506ce7cf46 456029b7f6eb 

Server CPUs busy, the median over rounds and machines:
bench-baseline plaintext 1.52, json 1.54, pipelined x16 1.47, fixed-rate json 0.31;
bench-2faecdb plaintext 1.63, json 1.65, pipelined x16 1.98, fixed-rate json 0.32;
head plaintext 1.62, json 1.62, pipelined x16 1.92, fixed-rate json 0.32;

Client errors and non-2xx responses, all rounds: bench-baseline 0, bench-2faecdb 0, head 0.

## Machines

- jvm-2: Intel(R) Xeon(R) 6975P-C, 4 cpus, kernel 7.0.0-1018-aws; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256

- bench-baseline: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- bench-2faecdb: b3513db [skip ci] The tree of 2faecdb: Attack the servers, and fix what the attacks found 966a63b4604e 9ed7d70fa343 
- head: d45b31c Inline only serveHttp's loop into the caller, and check that HotSpot compiles it 57506ce7cf46 456029b7f6eb 
