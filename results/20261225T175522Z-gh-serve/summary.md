# uring-app builds compared

The first build is the reference. Each round ran every build once, one after another, so a round gives one ratio for each other build against the reference on one machine. A change is the median of those ratios; the machines column gives each machine's median, the rounds column the range of every ratio. Values are medians of every round anywhere. CPU µs a request is the server's CPU time over a scenario divided by its responses. 

## jvm: 3 machines, 5 rounds each

| build | plaintext req/s | plaintext CPU µs | json CPU µs | pipelined req/s | pipelined CPU µs | fixed-rate p50 µs |
|---|---:|---:|---:|---:|---:|---:|
| bench-baseline | 194,996 | 7.01 | 7.10 | 2,320,954 | 0.55 | 374 |
| bench-2faecdb | 194,026 **-0.7%** (-3.2% to -0.2%) | 7.49 **+8.4%** (+4.4% to +10.4%) | 7.37 **+6.4%** (+1.9% to +9.1%) | 2,107,958 **-9.9%** (-17.7% to -9.2%) | 0.86 **+59.2%** (+54.4% to +62.5%) | 376 **+0.8%** (-0.3% to +8.5%) |
| head | 194,519 **-0.6%** (-2.1% to -0.2%) | 7.22 **+6.0%** (+0.8% to +7.7%) | 7.31 **+4.5%** (+3.6% to +6.7%) | 2,122,360 **-9.3%** (-12.7% to -8.7%) | 0.78 **+44.0%** (+42.0% to +50.4%) | 373 **+2.2%** (-2.1% to +6.6%) |

- bench-baseline: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- bench-2faecdb: b3513db [skip ci] The tree of 2faecdb: Attack the servers, and fix what the attacks found 966a63b4604e 9ed7d70fa343 
- head: d45b31c Inline only serveHttp's loop into the caller, and check that HotSpot compiles it 57506ce7cf46 456029b7f6eb 

Server CPUs busy, the median over rounds and machines:
bench-baseline plaintext 1.39, json 1.42, pipelined x16 1.30, fixed-rate json 0.49;
bench-2faecdb plaintext 1.47, json 1.47, pipelined x16 1.83, fixed-rate json 0.53;
head plaintext 1.45, json 1.45, pipelined x16 1.68, fixed-rate json 0.51;

Client errors and non-2xx responses, all rounds: bench-baseline 0, bench-2faecdb 0, head 0.

## native: 3 machines, 5 rounds each

| build | plaintext req/s | plaintext CPU µs | json CPU µs | pipelined req/s | pipelined CPU µs | fixed-rate p50 µs |
|---|---:|---:|---:|---:|---:|---:|
| bench-baseline | 195,405 | 7.70 | 8.11 | 2,331,999 | 0.83 | 377 |
| bench-2faecdb | 194,943 **-0.5%** (-0.5% to -0.2%) | 8.29 **+8.4%** (+7.8% to +13.7%) | 9.25 **+15.1%** (+12.3% to +15.2%) | 1,586,347 **-32.4%** (-35.5% to -31.7%) | 1.26 **+51.1%** (+50.3% to +56.0%) | 381 **+1.1%** (-0.5% to +4.7%) |
| head | 194,206 **-0.8%** (-0.9% to -0.6%) | 8.50 **+11.5%** (+10.4% to +16.1%) | 9.34 **+15.7%** (+15.4% to +16.3%) | 1,531,830 **-34.7%** (-38.7% to -34.1%) | 1.30 **+56.8%** (+56.1% to +63.8%) | 380 **+1.1%** (-1.3% to +3.4%) |

- bench-baseline: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- bench-2faecdb: b3513db [skip ci] The tree of 2faecdb: Attack the servers, and fix what the attacks found 966a63b4604e 9ed7d70fa343 
- head: d45b31c Inline only serveHttp's loop into the caller, and check that HotSpot compiles it 57506ce7cf46 456029b7f6eb 

Server CPUs busy, the median over rounds and machines:
bench-baseline plaintext 1.50, json 1.59, pipelined x16 1.95, fixed-rate json 0.54;
bench-2faecdb plaintext 1.61, json 1.80, pipelined x16 1.99, fixed-rate json 0.58;
head plaintext 1.65, json 1.83, pipelined x16 1.99, fixed-rate json 0.58;

Client errors and non-2xx responses, all rounds: bench-baseline 0, bench-2faecdb 0, head 0.

## Machines

- jvm-1: AMD EPYC 9V74 80-Core Processor, 4 cpus, kernel 7.0.0-1020-azure; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256
- jvm-2: Intel(R) Xeon(R) 6975P-C, 4 cpus, kernel 7.0.0-1018-aws; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256
- jvm-3: AMD EPYC 9V74 80-Core Processor, 4 cpus, kernel 7.0.0-1020-azure; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256
- native-1: AMD EPYC 9V74 80-Core Processor, 4 cpus, kernel 7.0.0-1020-azure; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256
- native-2: AMD EPYC 7763 64-Core Processor, 4 cpus, kernel 7.0.0-1020-azure; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256
- native-3: AMD EPYC 9V74 80-Core Processor, 4 cpus, kernel 7.0.0-1020-azure; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256

- bench-baseline: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- bench-2faecdb: b3513db [skip ci] The tree of 2faecdb: Attack the servers, and fix what the attacks found 966a63b4604e 9ed7d70fa343 
- head: d45b31c Inline only serveHttp's loop into the caller, and check that HotSpot compiles it 57506ce7cf46 456029b7f6eb 
