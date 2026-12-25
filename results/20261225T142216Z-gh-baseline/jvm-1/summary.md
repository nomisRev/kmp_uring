# uring-app builds compared

The first build is the reference. Each round ran every build once, one after another, so a round gives one ratio for each other build against the reference on one machine. A change is the median of those ratios; the machines column gives each machine's median, the rounds column the range of every ratio. Values are medians of every round anywhere. CPU µs a request is the server's CPU time over a scenario divided by its responses. 

## jvm: 1 machine, 5 rounds each

| | before | after | change | machines | rounds |
|---|---:|---:|---:|---|---|
| plaintext, req/s | 379,280 | 342,890 | **-8.8%** | -8.8% | -14.5% to -5.9% |
| plaintext, CPU µs a request | 4.00 | 5.82 | **+43.7%** | +43.7% | +37.5% to +53.4% |
| json, req/s | 381,988 | 312,614 | **-17.3%** | -17.3% | -21.2% to -16.7% |
| json, CPU µs a request | 3.96 | 6.36 | **+60.0%** | +60.0% | +55.1% to +66.9% |
| pipelined x16, req/s | 3,866,627 | 1,160,556 | **-70.2%** | -70.2% | -71.1% to -68.7% |
| pipelined x16, CPU µs a request | 0.38 | 1.72 | **+360.7%** | +360.7% | +334.7% to +370.8% |
| fixed-rate json, p50 µs | 263 | 293 | **+10.6%** | +10.6% | +3.2% to +18.5% |
| fixed-rate json, p99 µs | 628 | 890 | **+46.9%** | +46.9% | +19.9% to +1576.0% |
| fixed-rate json, p99.9 µs | 5,143 | 5,932 | **+15.9%** | +15.9% | +8.6% to +403.0% |
| fixed-rate json, CPU µs a request | 4.92 | 7.50 | **+53.1%** | +53.1% | +51.8% to +58.4% |

Server CPUs busy, the median over rounds and machines:
before plaintext 1.51, json 1.53, pipelined x16 1.47, fixed-rate json 0.29;
after plaintext 1.99, json 1.99, pipelined x16 2.00, fixed-rate json 0.44;

Client errors and non-2xx responses, all rounds: before 0, after 0.

## Machines

- jvm-1: Intel(R) Xeon(R) 6975P-C, 4 cpus, kernel 7.0.0-1018-aws; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256

- before: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- after: 80ec554 Run the bench workflow after a push that asks for it [bench] a0aa3fc667f9 63000f70488d 
