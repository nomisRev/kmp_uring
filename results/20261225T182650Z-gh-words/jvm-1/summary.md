# uring-app builds compared

The first build is the reference. Each round ran every build once, one after another, so a round gives one ratio for each other build against the reference on one machine. A change is the median of those ratios; the machines column gives each machine's median, the rounds column the range of every ratio. Values are medians of every round anywhere. CPU µs a request is the server's CPU time over a scenario divided by its responses. 

## jvm: 1 machine, 5 rounds each

| build | plaintext req/s | plaintext CPU µs | json CPU µs | pipelined req/s | pipelined CPU µs | fixed-rate p50 µs |
|---|---:|---:|---:|---:|---:|---:|
| bench-baseline | 384,034 | 3.97 | 4.08 | 3,918,205 | 0.38 | 258 |
| d45b31caa917857e1abcd961084ba941fc4d1935 | 372,904 **-2.0%** (-2.0% to -2.0%) | 4.29 **+7.7%** (+7.7% to +7.7%) | 4.31 **+6.2%** (+6.2% to +6.2%) | 3,372,959 **-14.0%** (-14.0% to -14.0%) | 0.57 **+49.6%** (+49.6% to +49.6%) | 279 **+7.9%** (+7.9% to +7.9%) |
| head | 374,642 **-1.8%** (-1.8% to -1.8%) | 4.23 **+5.6%** (+5.6% to +5.6%) | 4.36 **+5.8%** (+5.8% to +5.8%) | 3,423,070 **-12.4%** (-12.4% to -12.4%) | 0.50 **+33.0%** (+33.0% to +33.0%) | 277 **+5.0%** (+5.0% to +5.0%) |

- bench-baseline: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- d45b31caa917857e1abcd961084ba941fc4d1935: d45b31c Inline only serveHttp's loop into the caller, and check that HotSpot compiles it 57506ce7cf46 456029b7f6eb 
- head: 95de664 Cut what each request costs: words, not bytes, and one clock read a ring turn (07ac591) ee99a656630c 071e82fc8368 

Server CPUs busy, the median over rounds and machines:
bench-baseline plaintext 1.52, json 1.54, pipelined x16 1.48, fixed-rate json 0.30;
d45b31caa917857e1abcd961084ba941fc4d1935 plaintext 1.60, json 1.62, pipelined x16 1.90, fixed-rate json 0.32;
head plaintext 1.58, json 1.60, pipelined x16 1.71, fixed-rate json 0.32;

Client errors and non-2xx responses, all rounds: bench-baseline 0, d45b31caa917857e1abcd961084ba941fc4d1935 0, head 0.

## Machines

- jvm-1: Intel(R) Xeon(R) 6975P-C, 4 cpus, kernel 7.0.0-1018-aws; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256

- bench-baseline: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- d45b31caa917857e1abcd961084ba941fc4d1935: d45b31c Inline only serveHttp's loop into the caller, and check that HotSpot compiles it 57506ce7cf46 456029b7f6eb 
- head: 95de664 Cut what each request costs: words, not bytes, and one clock read a ring turn (07ac591) ee99a656630c 071e82fc8368 
