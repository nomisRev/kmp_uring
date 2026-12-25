# uring-app builds compared

The first build is the reference. Each round ran every build once, one after another, so a round gives one ratio for each other build against the reference on one machine. A change is the median of those ratios; the machines column gives each machine's median, the rounds column the range of every ratio. Values are medians of every round anywhere. CPU µs a request is the server's CPU time over a scenario divided by its responses. 

## native: 1 machine, 5 rounds each

| | before | after | change | machines | rounds |
|---|---:|---:|---:|---|---|
| plaintext, req/s | 386,833 | 374,295 | **-3.0%** | -3.0% | -4.4% to -0.8% |
| plaintext, CPU µs a request | 4.35 | 4.88 | **+11.3%** | +11.3% | +10.0% to +14.5% |
| json, req/s | 361,432 | 349,699 | **-3.0%** | -3.0% | -4.8% to -2.4% |
| json, CPU µs a request | 5.04 | 5.57 | **+9.3%** | +9.3% | +8.7% to +12.4% |
| pipelined x16, req/s | 3,617,119 | 2,419,350 | **-33.0%** | -33.0% | -33.7% to -32.7% |
| pipelined x16, CPU µs a request | 0.55 | 0.82 | **+49.4%** | +49.4% | +48.4% to +50.7% |
| fixed-rate json, p50 µs | 252 | 271 | **+8.4%** | +8.4% | +2.4% to +11.6% |
| fixed-rate json, p99 µs | 617 | 1,222 | **+56.4%** | +56.4% | +8.0% to +150.1% |
| fixed-rate json, p99.9 µs | 5,095 | 5,289 | **+3.3%** | +3.3% | -0.7% to +13.6% |
| fixed-rate json, CPU µs a request | 5.75 | 6.28 | **+8.7%** | +8.7% | +7.8% to +13.2% |

Server CPUs busy, the median over rounds and machines:
before plaintext 1.68, json 1.82, pipelined x16 1.99, fixed-rate json 0.34;
after plaintext 1.83, json 1.94, pipelined x16 1.99, fixed-rate json 0.37;

Client errors and non-2xx responses, all rounds: before 0, after 0.

## Machines

- native-2: Intel(R) Xeon(R) 6975P-C, 4 cpus, kernel 7.0.0-1018-aws; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256

- before: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- after: 80ec554 Run the bench workflow after a push that asks for it [bench] a0aa3fc667f9 63000f70488d 
