# uring-app builds compared

The first build is the reference. Each round ran every build once, one after another, so a round gives one ratio for each other build against the reference on one machine. A change is the median of those ratios; the machines column gives each machine's median, the rounds column the range of every ratio. Values are medians of every round anywhere. CPU µs a request is the server's CPU time over a scenario divided by its responses. 

## jvm: 3 machines, 5 rounds each

| build | plaintext req/s | plaintext CPU µs | json CPU µs | pipelined req/s | pipelined CPU µs | fixed-rate p50 µs |
|---|---:|---:|---:|---:|---:|---:|
| bench-baseline | 379,918 | 4.06 | 4.08 | 3,918,205 | 0.38 | 259 |
| d45b31caa917857e1abcd961084ba941fc4d1935 | 372,904 **-0.5%** (-2.0% to -0.3%) | 4.29 **+5.2%** (+3.5% to +7.7%) | 4.31 **+6.4%** (+4.6% to +8.1%) | 3,372,959 **-13.3%** (-14.0% to -8.8%) | 0.57 **+49.7%** (+46.7% to +54.6%) | 279 **+0.3%** (-2.2% to +7.9%) |
| head | 374,642 **-1.6%** (-2.1% to -0.3%) | 4.23 **+5.6%** (+5.3% to +5.9%) | 4.36 **+5.2%** (+0.6% to +6.7%) | 3,423,070 **-11.9%** (-12.4% to -8.5%) | 0.50 **+30.9%** (+26.3% to +34.6%) | 277 **-0.5%** (-1.2% to +5.0%) |

- bench-baseline: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- d45b31caa917857e1abcd961084ba941fc4d1935: d45b31c Inline only serveHttp's loop into the caller, and check that HotSpot compiles it 57506ce7cf46 456029b7f6eb 
- head: 95de664 Cut what each request costs: words, not bytes, and one clock read a ring turn (07ac591) ee99a656630c 071e82fc8368 

Server CPUs busy, the median over rounds and machines:
bench-baseline plaintext 1.52, json 1.52, pipelined x16 1.46, fixed-rate json 0.30;
d45b31caa917857e1abcd961084ba941fc4d1935 plaintext 1.59, json 1.61, pipelined x16 1.90, fixed-rate json 0.32;
head plaintext 1.58, json 1.60, pipelined x16 1.71, fixed-rate json 0.32;

Client errors and non-2xx responses, all rounds: bench-baseline 0, d45b31caa917857e1abcd961084ba941fc4d1935 0, head 0.

## native: 3 machines, 5 rounds each

| build | plaintext req/s | plaintext CPU µs | json CPU µs | pipelined req/s | pipelined CPU µs | fixed-rate p50 µs |
|---|---:|---:|---:|---:|---:|---:|
| bench-baseline | 234,375 | 6.65 | 6.98 | 2,835,046 | 0.68 | 292 |
| d45b31caa917857e1abcd961084ba941fc4d1935 | 232,164 **-1.0%** (-1.8% to +0.5%) | 7.31 **+13.6%** (+9.9% to +16.0%) | 7.84 **+10.4%** (+7.5% to +11.0%) | 1,791,896 **-38.0%** (-46.0% to -31.2%) | 1.11 **+61.0%** (+58.0% to +85.6%) | 300 **+0.7%** (+0.0% to +1.4%) |
| head | 234,384 **+0.4%** (+0.3% to +0.5%) | 6.86 **+10.2%** (+3.2% to +13.2%) | 7.38 **+4.6%** (+3.1% to +6.5%) | 2,617,192 **-8.9%** (-13.6% to -1.5%) | 0.69 **+3.9%** (+0.8% to +15.8%) | 292 **-0.7%** (-1.4% to +1.1%) |

- bench-baseline: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- d45b31caa917857e1abcd961084ba941fc4d1935: d45b31c Inline only serveHttp's loop into the caller, and check that HotSpot compiles it 57506ce7cf46 456029b7f6eb 
- head: 95de664 Cut what each request costs: words, not bytes, and one clock read a ring turn (07ac591) ee99a656630c 071e82fc8368 

Server CPUs busy, the median over rounds and machines:
bench-baseline plaintext 1.70, json 1.96, pipelined x16 1.99, fixed-rate json 0.45;
d45b31caa917857e1abcd961084ba941fc4d1935 plaintext 1.97, json 1.96, pipelined x16 1.99, fixed-rate json 0.47;
head plaintext 1.93, json 1.98, pipelined x16 1.99, fixed-rate json 0.46;

Client errors and non-2xx responses, all rounds: bench-baseline 0, d45b31caa917857e1abcd961084ba941fc4d1935 0, head 0.

## Machines

- jvm-1: Intel(R) Xeon(R) 6975P-C, 4 cpus, kernel 7.0.0-1018-aws; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256
- jvm-2: AMD EPYC 7763 64-Core Processor, 4 cpus, kernel 7.0.0-1020-azure; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256
- jvm-3: Intel(R) Xeon(R) 6975P-C, 4 cpus, kernel 7.0.0-1018-aws; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256
- native-1: AMD EPYC 9V45 96-Core Processor, 4 cpus, kernel 7.0.0-1020-azure; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256
- native-2: Intel(R) Xeon(R) 6973P-C, 4 cpus, kernel 7.0.0-1020-azure; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256
- native-3: Intel(R) Xeon(R) Platinum 8370C CPU @ 2.80GHz, 4 cpus, kernel 7.0.0-1020-azure; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256

- bench-baseline: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- d45b31caa917857e1abcd961084ba941fc4d1935: d45b31c Inline only serveHttp's loop into the caller, and check that HotSpot compiles it 57506ce7cf46 456029b7f6eb 
- head: 95de664 Cut what each request costs: words, not bytes, and one clock read a ring turn (07ac591) ee99a656630c 071e82fc8368 
