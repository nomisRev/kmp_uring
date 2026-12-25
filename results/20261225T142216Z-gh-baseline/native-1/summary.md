# uring-app builds compared

The first build is the reference. Each round ran every build once, one after another, so a round gives one ratio for each other build against the reference on one machine. A change is the median of those ratios; the machines column gives each machine's median, the rounds column the range of every ratio. Values are medians of every round anywhere. CPU µs a request is the server's CPU time over a scenario divided by its responses. 

## native: 1 machine, 5 rounds each

| | before | after | change | machines | rounds |
|---|---:|---:|---:|---|---|
| plaintext, req/s | 384,215 | 371,530 | **-3.6%** | -3.6% | -4.2% to -2.2% |
| plaintext, CPU µs a request | 4.39 | 4.96 | **+12.7%** | +12.7% | +10.8% to +13.9% |
| json, req/s | 359,032 | 354,038 | **-1.4%** | -1.4% | -2.9% to +0.8% |
| json, CPU µs a request | 5.08 | 5.50 | **+8.3%** | +8.3% | +4.6% to +10.6% |
| pipelined x16, req/s | 3,619,748 | 2,422,776 | **-33.3%** | -33.3% | -33.8% to -32.0% |
| pipelined x16, CPU µs a request | 0.55 | 0.82 | **+50.0%** | +50.0% | +46.9% to +51.0% |
| fixed-rate json, p50 µs | 267 | 275 | **+4.3%** | +4.3% | +3.0% to +6.2% |
| fixed-rate json, p99 µs | 804 | 1,111 | **+59.5%** | +59.5% | -5.7% to +109.6% |
| fixed-rate json, p99.9 µs | 4,956 | 5,244 | **+7.0%** | +7.0% | +1.3% to +9.5% |
| fixed-rate json, CPU µs a request | 5.78 | 6.38 | **+10.3%** | +10.3% | +9.2% to +12.5% |

Server CPUs busy, the median over rounds and machines:
before plaintext 1.68, json 1.82, pipelined x16 1.99, fixed-rate json 0.34;
after plaintext 1.83, json 1.95, pipelined x16 1.99, fixed-rate json 0.38;

Client errors and non-2xx responses, all rounds: before 0, after 0.

## Machines

- native-1: Intel(R) Xeon(R) 6975P-C, 4 cpus, kernel 7.0.0-1018-aws; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256

- before: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- after: 80ec554 Run the bench workflow after a push that asks for it [bench] a0aa3fc667f9 63000f70488d 
