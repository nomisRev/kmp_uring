# uring-app builds compared

The first build is the reference. Each round ran every build once, one after another, so a round gives one ratio for each other build against the reference on one machine. A change is the median of those ratios; the machines column gives each machine's median, the rounds column the range of every ratio. Values are medians of every round anywhere. CPU µs a request is the server's CPU time over a scenario divided by its responses. 

## native: 1 machine, 5 rounds each

| build | plaintext req/s | plaintext CPU µs | json CPU µs | pipelined req/s | pipelined CPU µs | fixed-rate p50 µs |
|---|---:|---:|---:|---:|---:|---:|
| bench-baseline | 233,321 | 7.43 | 8.53 | 2,108,478 | 0.94 | 402 |
| d45b31caa917857e1abcd961084ba941fc4d1935 | 232,087 **-0.7%** (-0.7% to -0.7%) | 8.56 **+15.4%** (+15.4% to +15.4%) | 9.17 **+7.5%** (+7.5% to +7.5%) | 1,153,308 **-46.0%** (-46.0% to -46.0%) | 1.73 **+85.6%** (+85.6% to +85.6%) | 398 **+0.0%** (+0.0% to +0.0%) |
| head | 234,365 **+0.5%** (+0.5% to +0.5%) | 8.26 **+10.8%** (+10.8% to +10.8%) | 8.75 **+3.1%** (+3.1% to +3.1%) | 1,822,214 **-13.6%** (-13.6% to -13.6%) | 1.09 **+15.8%** (+15.8% to +15.8%) | 399 **-1.0%** (-1.0% to -1.0%) |

- bench-baseline: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- d45b31caa917857e1abcd961084ba941fc4d1935: d45b31c Inline only serveHttp's loop into the caller, and check that HotSpot compiles it 57506ce7cf46 456029b7f6eb 
- head: 95de664 Cut what each request costs: words, not bytes, and one clock read a ring turn (07ac591) ee99a656630c 071e82fc8368 

Server CPUs busy, the median over rounds and machines:
bench-baseline plaintext 1.72, json 1.97, pipelined x16 1.99, fixed-rate json 0.55;
d45b31caa917857e1abcd961084ba941fc4d1935 plaintext 1.98, json 1.97, pipelined x16 1.99, fixed-rate json 0.60;
head plaintext 1.93, json 1.98, pipelined x16 1.99, fixed-rate json 0.58;

Client errors and non-2xx responses, all rounds: bench-baseline 0, d45b31caa917857e1abcd961084ba941fc4d1935 0, head 0.

## Machines

- native-3: Intel(R) Xeon(R) Platinum 8370C CPU @ 2.80GHz, 4 cpus, kernel 7.0.0-1020-azure; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256

- bench-baseline: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- d45b31caa917857e1abcd961084ba941fc4d1935: d45b31c Inline only serveHttp's loop into the caller, and check that HotSpot compiles it 57506ce7cf46 456029b7f6eb 
- head: 95de664 Cut what each request costs: words, not bytes, and one clock read a ring turn (07ac591) ee99a656630c 071e82fc8368 
