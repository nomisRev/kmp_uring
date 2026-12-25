# uring-app builds compared

The first build is the reference. Each round ran every build once, one after another, so a round gives one ratio for each other build against the reference on one machine. A change is the median of those ratios; the machines column gives each machine's median, the rounds column the range of every ratio. Values are medians of every round anywhere. CPU µs a request is the server's CPU time over a scenario divided by its responses. 

## jvm: 1 machine, 5 rounds each

| | before | after | change | machines | rounds |
|---|---:|---:|---:|---|---|
| plaintext, req/s | 156,532 | 155,548 | **-1.2%** | -1.2% | -3.4% to +5.2% |
| plaintext, CPU µs a request | 9.25 | 12.75 | **+39.0%** | +39.0% | +32.2% to +45.0% |
| json, req/s | 156,362 | 149,284 | **-4.2%** | -4.2% | -6.5% to +0.3% |
| json, CPU µs a request | 9.47 | 13.30 | **+39.4%** | +39.4% | +38.6% to +45.7% |
| pipelined x16, req/s | 1,771,263 | 845,692 | **-52.2%** | -52.2% | -53.2% to -50.8% |
| pipelined x16, CPU µs a request | 0.76 | 2.37 | **+212.1%** | +212.1% | +202.2% to +220.7% |
| fixed-rate json, p50 µs | 581 | 591 | **+0.2%** | +0.2% | -1.6% to +2.8% |
| fixed-rate json, p99 µs | 12,508 | 43,647 | **+333.8%** | +333.8% | +84.9% to +980.2% |
| fixed-rate json, p99.9 µs | 19,526 | 53,960 | **+233.0%** | +233.0% | +50.1% to +512.9% |
| fixed-rate json, CPU µs a request | 11.72 | 15.40 | **+30.7%** | +30.7% | +29.4% to +37.7% |

Server CPUs busy, the median over rounds and machines:
before plaintext 1.43, json 1.46, pipelined x16 1.33, fixed-rate json 0.69;
after plaintext 1.98, json 1.98, pipelined x16 2.00, fixed-rate json 0.90;

Client errors and non-2xx responses, all rounds: before 0, after 0.

## Machines

- jvm-2: AMD EPYC 7763 64-Core Processor, 4 cpus, kernel 7.0.0-1020-azure; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256

- before: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- after: 80ec554 Run the bench workflow after a push that asks for it [bench] a0aa3fc667f9 63000f70488d 
