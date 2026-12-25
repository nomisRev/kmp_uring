# uring-app builds compared

The first build is the reference. Each round ran every build once, one after another, so a round gives one ratio for each other build against the reference on one machine. A change is the median of those ratios; the machines column gives each machine's median, the rounds column the range of every ratio. Values are medians of every round anywhere. CPU µs a request is the server's CPU time over a scenario divided by its responses. 

## jvm: 1 machine, 5 rounds each

| | before | after | change | machines | rounds |
|---|---:|---:|---:|---|---|
| plaintext, req/s | 227,578 | 220,737 | **-3.9%** | -3.9% | -8.6% to +1.1% |
| plaintext, CPU µs a request | 6.44 | 9.00 | **+40.5%** | +40.5% | +34.6% to +48.5% |
| json, req/s | 228,450 | 202,941 | **-11.7%** | -11.7% | -12.8% to -9.2% |
| json, CPU µs a request | 6.48 | 9.77 | **+52.9%** | +52.9% | +46.5% to +53.1% |
| pipelined x16, req/s | 2,815,914 | 1,170,570 | **-58.8%** | -58.8% | -59.6% to -58.1% |
| pipelined x16, CPU µs a request | 0.49 | 1.71 | **+251.8%** | +251.8% | +240.4% to +259.2% |
| fixed-rate json, p50 µs | 297 | 301 | **+0.7%** | +0.7% | -2.7% to +7.3% |
| fixed-rate json, p99 µs | 1,394 | 1,992 | **+53.3%** | +53.3% | -2.5% to +158.5% |
| fixed-rate json, p99.9 µs | 6,044 | 6,793 | **+19.9%** | +19.9% | -30.0% to +60.2% |
| fixed-rate json, CPU µs a request | 7.33 | 9.88 | **+37.9%** | +37.9% | +27.7% to +46.4% |

Server CPUs busy, the median over rounds and machines:
before plaintext 1.46, json 1.48, pipelined x16 1.39, fixed-rate json 0.43;
after plaintext 1.98, json 1.98, pipelined x16 1.99, fixed-rate json 0.58;

Client errors and non-2xx responses, all rounds: before 0, after 0.

## Machines

- jvm-3: AMD EPYC 9V45 96-Core Processor, 4 cpus, kernel 7.0.0-1020-azure; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256

- before: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- after: 80ec554 Run the bench workflow after a push that asks for it [bench] a0aa3fc667f9 63000f70488d 
