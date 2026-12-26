# uring-app builds compared

The first build is the reference. Each round ran every build once, one after another, so a round gives one ratio for each other build against the reference on one machine. A change is the median of those ratios; the machines column gives each machine's median, the rounds column the range of every ratio. Values are medians of every round anywhere. CPU µs a request is the server's CPU time over a scenario divided by its responses. 

## jvm: 1 machine, 5 rounds each

| build | plaintext req/s | plaintext CPU µs | json CPU µs | pipelined req/s | pipelined CPU µs | fixed-rate p50 µs |
|---|---:|---:|---:|---:|---:|---:|
| bench-baseline | 392,166 | 3.94 | 3.88 | 4,011,345 | 0.37 | 253 |
| d45b31caa917857e1abcd961084ba941fc4d1935 | 383,456 **-0.8%** (-0.8% to -0.8%) | 4.15 **+5.1%** (+5.1% to +5.1%) | 4.18 **+8.1%** (+8.1% to +8.1%) | 3,461,405 **-13.6%** (-13.6% to -13.6%) | 0.56 **+54.6%** (+54.6% to +54.6%) | 254 **+0.4%** (+0.4% to +0.4%) |
| head | 383,915 **-2.1%** (-2.1% to -2.1%) | 4.17 **+5.9%** (+5.9% to +5.9%) | 4.17 **+6.7%** (+6.7% to +6.7%) | 3,472,398 **-12.3%** (-12.3% to -12.3%) | 0.49 **+34.6%** (+34.6% to +34.6%) | 252 **-0.8%** (-0.8% to -0.8%) |

- bench-baseline: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- d45b31caa917857e1abcd961084ba941fc4d1935: d45b31c Inline only serveHttp's loop into the caller, and check that HotSpot compiles it 57506ce7cf46 456029b7f6eb 
- head: 95de664 Cut what each request costs: words, not bytes, and one clock read a ring turn (07ac591) ee99a656630c 071e82fc8368 

Server CPUs busy, the median over rounds and machines:
bench-baseline plaintext 1.54, json 1.53, pipelined x16 1.46, fixed-rate json 0.29;
d45b31caa917857e1abcd961084ba941fc4d1935 plaintext 1.60, json 1.61, pipelined x16 1.94, fixed-rate json 0.31;
head plaintext 1.59, json 1.60, pipelined x16 1.72, fixed-rate json 0.31;

Client errors and non-2xx responses, all rounds: bench-baseline 0, d45b31caa917857e1abcd961084ba941fc4d1935 0, head 0.

## Machines

- jvm-3: Intel(R) Xeon(R) 6975P-C, 4 cpus, kernel 7.0.0-1018-aws; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256

- bench-baseline: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- d45b31caa917857e1abcd961084ba941fc4d1935: d45b31c Inline only serveHttp's loop into the caller, and check that HotSpot compiles it 57506ce7cf46 456029b7f6eb 
- head: 95de664 Cut what each request costs: words, not bytes, and one clock read a ring turn (07ac591) ee99a656630c 071e82fc8368 
