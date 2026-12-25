# uring-app builds compared

The first build is the reference. Each round ran every build once, one after another, so a round gives one ratio for each other build against the reference on one machine. A change is the median of those ratios; the machines column gives each machine's median, the rounds column the range of every ratio. Values are medians of every round anywhere. CPU µs a request is the server's CPU time over a scenario divided by its responses. 

## native: 1 machine, 5 rounds each

| | before | after | change | machines | rounds |
|---|---:|---:|---:|---|---|
| plaintext, req/s | 304,610 | 302,047 | **-2.6%** | -2.6% | -4.1% to +1.4% |
| plaintext, CPU µs a request | 5.71 | 6.39 | **+13.5%** | +13.5% | +11.3% to +14.1% |
| json, req/s | 304,734 | 293,757 | **-3.6%** | -3.6% | -4.1% to -0.4% |
| json, CPU µs a request | 6.41 | 6.73 | **+5.0%** | +5.0% | +2.7% to +6.3% |
| pipelined x16, req/s | 2,892,743 | 1,959,218 | **-32.3%** | -32.3% | -32.9% to -29.3% |
| pipelined x16, CPU µs a request | 0.69 | 1.02 | **+48.5%** | +48.5% | +41.8% to +51.3% |
| fixed-rate json, p50 µs | 283 | 286 | **+1.4%** | +1.4% | -1.4% to +6.7% |
| fixed-rate json, p99 µs | 667 | 738 | **+2.0%** | +2.0% | -4.8% to +48.8% |
| fixed-rate json, p99.9 µs | 6,251 | 6,703 | **+10.5%** | +10.5% | -3.6% to +17.8% |
| fixed-rate json, CPU µs a request | 6.82 | 7.33 | **+7.6%** | +7.6% | +2.9% to +15.1% |

Server CPUs busy, the median over rounds and machines:
before plaintext 1.74, json 1.94, pipelined x16 1.99, fixed-rate json 0.40;
after plaintext 1.93, json 1.98, pipelined x16 1.99, fixed-rate json 0.43;

Client errors and non-2xx responses, all rounds: before 0, after 0.

## Machines

- native-3: Intel(R) Xeon(R) 6973P-C, 4 cpus, kernel 7.0.0-1020-azure; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256

- before: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- after: 80ec554 Run the bench workflow after a push that asks for it [bench] a0aa3fc667f9 63000f70488d 
