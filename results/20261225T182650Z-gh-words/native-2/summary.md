# uring-app builds compared

The first build is the reference. Each round ran every build once, one after another, so a round gives one ratio for each other build against the reference on one machine. A change is the median of those ratios; the machines column gives each machine's median, the rounds column the range of every ratio. Values are medians of every round anywhere. CPU µs a request is the server's CPU time over a scenario divided by its responses. 

## native: 1 machine, 5 rounds each

| build | plaintext req/s | plaintext CPU µs | json CPU µs | pipelined req/s | pipelined CPU µs | fixed-rate p50 µs |
|---|---:|---:|---:|---:|---:|---:|
| bench-baseline | 297,958 | 5.70 | 6.48 | 2,924,775 | 0.68 | 285 |
| d45b31caa917857e1abcd961084ba941fc4d1935 | 298,307 **+0.5%** (+0.5% to +0.5%) | 6.64 **+16.0%** (+16.0% to +16.0%) | 7.13 **+10.7%** (+10.7% to +10.7%) | 1,791,896 **-38.0%** (-38.0% to -38.0%) | 1.11 **+61.0%** (+61.0% to +61.0%) | 298 **+1.4%** (+1.4% to +1.4%) |
| head | 302,020 **+0.3%** (+0.3% to +0.3%) | 6.42 **+13.2%** (+13.2% to +13.2%) | 6.90 **+6.5%** (+6.5% to +6.5%) | 2,876,333 **-1.5%** (-1.5% to -1.5%) | 0.69 **+0.8%** (+0.8% to +0.8%) | 289 **+1.1%** (+1.1% to +1.1%) |

- bench-baseline: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- d45b31caa917857e1abcd961084ba941fc4d1935: d45b31c Inline only serveHttp's loop into the caller, and check that HotSpot compiles it 57506ce7cf46 456029b7f6eb 
- head: 95de664 Cut what each request costs: words, not bytes, and one clock read a ring turn (07ac591) ee99a656630c 071e82fc8368 

Server CPUs busy, the median over rounds and machines:
bench-baseline plaintext 1.70, json 1.96, pipelined x16 1.99, fixed-rate json 0.40;
d45b31caa917857e1abcd961084ba941fc4d1935 plaintext 1.97, json 1.96, pipelined x16 1.99, fixed-rate json 0.45;
head plaintext 1.93, json 1.98, pipelined x16 1.99, fixed-rate json 0.43;

Client errors and non-2xx responses, all rounds: bench-baseline 0, d45b31caa917857e1abcd961084ba941fc4d1935 0, head 0.

## Machines

- native-2: Intel(R) Xeon(R) 6973P-C, 4 cpus, kernel 7.0.0-1020-azure; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256

- bench-baseline: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- d45b31caa917857e1abcd961084ba941fc4d1935: d45b31c Inline only serveHttp's loop into the caller, and check that HotSpot compiles it 57506ce7cf46 456029b7f6eb 
- head: 95de664 Cut what each request costs: words, not bytes, and one clock read a ring turn (07ac591) ee99a656630c 071e82fc8368 
