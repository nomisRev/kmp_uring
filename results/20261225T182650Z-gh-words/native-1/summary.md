# uring-app builds compared

The first build is the reference. Each round ran every build once, one after another, so a round gives one ratio for each other build against the reference on one machine. A change is the median of those ratios; the machines column gives each machine's median, the rounds column the range of every ratio. Values are medians of every round anywhere. CPU µs a request is the server's CPU time over a scenario divided by its responses. 

## native: 1 machine, 5 rounds each

| build | plaintext req/s | plaintext CPU µs | json CPU µs | pipelined req/s | pipelined CPU µs | fixed-rate p50 µs |
|---|---:|---:|---:|---:|---:|---:|
| bench-baseline | 233,489 | 6.65 | 6.98 | 2,835,046 | 0.65 | 288 |
| d45b31caa917857e1abcd961084ba941fc4d1935 | 230,267 **-1.8%** (-1.8% to -1.8%) | 7.31 **+9.9%** (+9.9% to +9.9%) | 7.84 **+11.0%** (+11.0% to +11.0%) | 1,928,576 **-31.2%** (-31.2% to -31.2%) | 1.03 **+58.0%** (+58.0% to +58.0%) | 288 **+0.4%** (+0.4% to +0.4%) |
| head | 232,194 **+0.5%** (+0.5% to +0.5%) | 6.86 **+3.2%** (+3.2% to +3.2%) | 7.38 **+6.3%** (+6.3% to +6.3%) | 2,617,192 **-8.9%** (-8.9% to -8.9%) | 0.67 **+3.1%** (+3.1% to +3.1%) | 288 **-1.4%** (-1.4% to -1.4%) |

- bench-baseline: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- d45b31caa917857e1abcd961084ba941fc4d1935: d45b31c Inline only serveHttp's loop into the caller, and check that HotSpot compiles it 57506ce7cf46 456029b7f6eb 
- head: 95de664 Cut what each request costs: words, not bytes, and one clock read a ring turn (07ac591) ee99a656630c 071e82fc8368 

Server CPUs busy, the median over rounds and machines:
bench-baseline plaintext 1.55, json 1.63, pipelined x16 1.85, fixed-rate json 0.45;
d45b31caa917857e1abcd961084ba941fc4d1935 plaintext 1.68, json 1.77, pipelined x16 1.99, fixed-rate json 0.47;
head plaintext 1.59, json 1.69, pipelined x16 1.75, fixed-rate json 0.46;

Client errors and non-2xx responses, all rounds: bench-baseline 0, d45b31caa917857e1abcd961084ba941fc4d1935 0, head 0.

## Machines

- native-1: AMD EPYC 9V45 96-Core Processor, 4 cpus, kernel 7.0.0-1020-azure; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256

- bench-baseline: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- d45b31caa917857e1abcd961084ba941fc4d1935: d45b31c Inline only serveHttp's loop into the caller, and check that HotSpot compiles it 57506ce7cf46 456029b7f6eb 
- head: 95de664 Cut what each request costs: words, not bytes, and one clock read a ring turn (07ac591) ee99a656630c 071e82fc8368 
