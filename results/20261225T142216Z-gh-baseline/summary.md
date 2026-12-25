# uring-app builds compared

The first build is the reference. Each round ran every build once, one after another, so a round gives one ratio for each other build against the reference on one machine. A change is the median of those ratios; the machines column gives each machine's median, the rounds column the range of every ratio. Values are medians of every round anywhere. CPU µs a request is the server's CPU time over a scenario divided by its responses. 

## jvm: 3 machines, 5 rounds each

| | before | after | change | machines | rounds |
|---|---:|---:|---:|---|---|
| plaintext, req/s | 227,578 | 220,737 | **-3.9%** | -8.8%, -1.2%, -3.9% | -14.5% to +5.2% |
| plaintext, CPU µs a request | 6.44 | 9.00 | **+40.5%** | +43.7%, +39.0%, +40.5% | +32.2% to +53.4% |
| json, req/s | 228,450 | 202,941 | **-11.7%** | -17.3%, -4.2%, -11.7% | -21.2% to +0.3% |
| json, CPU µs a request | 6.48 | 9.77 | **+52.9%** | +60.0%, +39.4%, +52.9% | +38.6% to +66.9% |
| pipelined x16, req/s | 2,815,914 | 1,139,879 | **-58.8%** | -70.2%, -52.2%, -58.8% | -71.1% to -50.8% |
| pipelined x16, CPU µs a request | 0.49 | 1.75 | **+251.8%** | +360.7%, +212.1%, +251.8% | +202.2% to +370.8% |
| fixed-rate json, p50 µs | 297 | 301 | **+2.1%** | +10.6%, +0.2%, +0.7% | -2.7% to +18.5% |
| fixed-rate json, p99 µs | 1,394 | 2,175 | **+90.5%** | +46.9%, +333.8%, +53.3% | -2.5% to +1576.0% |
| fixed-rate json, p99.9 µs | 6,044 | 8,375 | **+50.1%** | +15.9%, +233.0%, +19.9% | -30.0% to +512.9% |
| fixed-rate json, CPU µs a request | 7.33 | 9.88 | **+37.9%** | +53.1%, +30.7%, +37.9% | +27.7% to +58.4% |

Server CPUs busy, the median over rounds and machines:
before plaintext 1.46, json 1.48, pipelined x16 1.39, fixed-rate json 0.43;
after plaintext 1.98, json 1.98, pipelined x16 1.99, fixed-rate json 0.58;

Client errors and non-2xx responses, all rounds: before 0, after 0.

## native: 3 machines, 5 rounds each

| | before | after | change | machines | rounds |
|---|---:|---:|---:|---|---|
| plaintext, req/s | 381,592 | 370,602 | **-3.0%** | -3.6%, -3.0%, -2.6% | -4.4% to +1.4% |
| plaintext, CPU µs a request | 4.40 | 4.96 | **+12.7%** | +12.7%, +11.3%, +13.5% | +10.0% to +14.5% |
| json, req/s | 359,032 | 348,612 | **-2.7%** | -1.4%, -3.0%, -3.6% | -4.8% to +0.8% |
| json, CPU µs a request | 5.11 | 5.58 | **+8.3%** | +8.3%, +9.3%, +5.0% | +2.7% to +12.4% |
| pipelined x16, req/s | 3,581,408 | 2,418,957 | **-32.8%** | -33.3%, -33.0%, -32.3% | -33.8% to -29.3% |
| pipelined x16, CPU µs a request | 0.55 | 0.82 | **+48.9%** | +50.0%, +49.4%, +48.5% | +41.8% to +51.3% |
| fixed-rate json, p50 µs | 267 | 279 | **+3.9%** | +4.3%, +8.4%, +1.4% | -1.4% to +11.6% |
| fixed-rate json, p99 µs | 750 | 1,010 | **+25.6%** | +59.5%, +56.4%, +2.0% | -5.7% to +150.1% |
| fixed-rate json, p99.9 µs | 5,132 | 5,361 | **+6.2%** | +7.0%, +3.3%, +10.5% | -3.6% to +17.8% |
| fixed-rate json, CPU µs a request | 5.82 | 6.45 | **+9.2%** | +10.3%, +8.7%, +7.6% | +2.9% to +15.1% |

Server CPUs busy, the median over rounds and machines:
before plaintext 1.68, json 1.83, pipelined x16 1.99, fixed-rate json 0.34;
after plaintext 1.83, json 1.95, pipelined x16 1.99, fixed-rate json 0.38;

Client errors and non-2xx responses, all rounds: before 0, after 0.

## Machines

- jvm-1: Intel(R) Xeon(R) 6975P-C, 4 cpus, kernel 7.0.0-1018-aws; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256
- jvm-2: AMD EPYC 7763 64-Core Processor, 4 cpus, kernel 7.0.0-1020-azure; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256
- jvm-3: AMD EPYC 9V45 96-Core Processor, 4 cpus, kernel 7.0.0-1020-azure; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256
- native-1: Intel(R) Xeon(R) 6975P-C, 4 cpus, kernel 7.0.0-1018-aws; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256
- native-2: Intel(R) Xeon(R) 6975P-C, 4 cpus, kernel 7.0.0-1018-aws; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256
- native-3: Intel(R) Xeon(R) 6973P-C, 4 cpus, kernel 7.0.0-1020-azure; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256

- before: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- after: 80ec554 Run the bench workflow after a push that asks for it [bench] a0aa3fc667f9 63000f70488d 
