# uring-app builds compared

The first build is the reference. Each round ran every build once, one after another, so a round gives one ratio for each other build against the reference on one machine. A change is the median of those ratios; the machines column gives each machine's median, the rounds column the range of every ratio. Values are medians of every round anywhere. CPU µs a request is the server's CPU time over a scenario divided by its responses. 

## jvm: 1 machine, 5 rounds each

| build | plaintext req/s | plaintext CPU µs | json CPU µs | pipelined req/s | pipelined CPU µs | fixed-rate p50 µs |
|---|---:|---:|---:|---:|---:|---:|
| bench-baseline | 152,543 | 9.37 | 9.41 | 1,757,745 | 0.76 | 590 |
| d45b31caa917857e1abcd961084ba941fc4d1935 | 152,483 **-0.3%** (-0.3% to -0.3%) | 9.63 **+3.5%** (+3.5% to +3.5%) | 9.95 **+4.6%** (+4.6% to +4.6%) | 1,603,377 **-8.8%** (-8.8% to -8.8%) | 1.13 **+46.7%** (+46.7% to +46.7%) | 575 **-2.2%** (-2.2% to -2.2%) |
| head | 152,067 **-0.3%** (-0.3% to -0.3%) | 9.87 **+5.3%** (+5.3% to +5.3%) | 9.62 **+0.6%** (+0.6% to +0.6%) | 1,598,236 **-8.5%** (-8.5% to -8.5%) | 0.97 **+26.3%** (+26.3% to +26.3%) | 579 **-1.2%** (-1.2% to -1.2%) |

- bench-baseline: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- d45b31caa917857e1abcd961084ba941fc4d1935: d45b31c Inline only serveHttp's loop into the caller, and check that HotSpot compiles it 57506ce7cf46 456029b7f6eb 
- head: 95de664 Cut what each request costs: words, not bytes, and one clock read a ring turn (07ac591) ee99a656630c 071e82fc8368 

Server CPUs busy, the median over rounds and machines:
bench-baseline plaintext 1.43, json 1.43, pipelined x16 1.34, fixed-rate json 0.69;
d45b31caa917857e1abcd961084ba941fc4d1935 plaintext 1.48, json 1.52, pipelined x16 1.81, fixed-rate json 0.72;
head plaintext 1.50, json 1.48, pipelined x16 1.56, fixed-rate json 0.71;

Client errors and non-2xx responses, all rounds: bench-baseline 0, d45b31caa917857e1abcd961084ba941fc4d1935 0, head 0.

## Machines

- jvm-2: AMD EPYC 7763 64-Core Processor, 4 cpus, kernel 7.0.0-1020-azure; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256

- bench-baseline: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- d45b31caa917857e1abcd961084ba941fc4d1935: d45b31c Inline only serveHttp's loop into the caller, and check that HotSpot compiles it 57506ce7cf46 456029b7f6eb 
- head: 95de664 Cut what each request costs: words, not bytes, and one clock read a ring turn (07ac591) ee99a656630c 071e82fc8368 
