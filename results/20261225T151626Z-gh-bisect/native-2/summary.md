# uring-app builds compared

The first build is the reference. Each round ran every build once, one after another, so a round gives one ratio for each other build against the reference on one machine. A change is the median of those ratios; the machines column gives each machine's median, the rounds column the range of every ratio. Values are medians of every round anywhere. CPU µs a request is the server's CPU time over a scenario divided by its responses. 

## native: 1 machine, 3 rounds each

| build | plaintext req/s | plaintext CPU µs | json CPU µs | pipelined req/s | pipelined CPU µs | fixed-rate p50 µs |
|---|---:|---:|---:|---:|---:|---:|
| bench-baseline | 195,455 | 7.68 | 8.08 | 2,325,282 | 0.83 | 369 |
| bench-798960c | 195,635 **-0.0%** (-0.0% to -0.0%) | 7.54 **-2.1%** (-2.1% to -2.1%) | 7.98 **-1.3%** (-1.3% to -1.3%) | 2,347,579 **-0.3%** (-0.3% to -0.3%) | 0.83 **-0.1%** (-0.1% to -0.1%) | 361 **+0.3%** (+0.3% to +0.3%) |
| bench-de4c63c | 201,036 **+2.8%** (+2.8% to +2.8%) | 7.55 **-4.6%** (-4.6% to -4.6%) | 7.99 **-0.3%** (-0.3% to -0.3%) | 2,363,421 **+0.3%** (+0.3% to +0.3%) | 0.82 **-1.3%** (-1.3% to -1.3%) | 365 **-2.7%** (-2.7% to -2.7%) |
| bench-6215bb9 | 195,430 **-0.2%** (-0.2% to -0.2%) | 7.60 **-1.9%** (-1.9% to -1.9%) | 7.88 **-1.6%** (-1.6% to -1.6%) | 2,346,360 **+0.9%** (+0.9% to +0.9%) | 0.82 **-1.1%** (-1.1% to -1.1%) | 369 **-1.6%** (-1.6% to -1.6%) |
| bench-6bd8934 | 195,561 **-0.1%** (-0.1% to -0.1%) | 7.51 **-2.2%** (-2.2% to -2.2%) | 8.04 **-0.0%** (-0.0% to -0.0%) | 2,336,729 **+0.2%** (+0.2% to +0.2%) | 0.82 **-1.5%** (-1.5% to -1.5%) | 378 **+2.4%** (+2.4% to +2.4%) |
| bench-ecdb01e | 195,223 **-0.1%** (-0.1% to -0.1%) | 7.32 **-7.5%** (-7.5% to -7.5%) | 7.96 **-0.6%** (-0.6% to -0.6%) | 2,322,408 **-0.3%** (-0.3% to -0.3%) | 0.81 **-2.1%** (-2.1% to -2.1%) | 376 **+2.2%** (+2.2% to +2.2%) |
| bench-08c4509 | 194,790 **-0.1%** (-0.1% to -0.1%) | 7.55 **-2.4%** (-2.4% to -2.4%) | 8.10 **+0.2%** (+0.2% to +0.2%) | 2,312,569 **-0.4%** (-0.4% to -0.4%) | 0.81 **-2.4%** (-2.4% to -2.4%) | 375 **+0.3%** (+0.3% to +0.3%) |
| bench-7a99009 | 194,847 **-0.5%** (-0.5% to -0.5%) | 7.57 **-1.4%** (-1.4% to -1.4%) | 8.01 **-0.7%** (-0.7% to -0.7%) | 2,330,284 **+0.3%** (+0.3% to +0.3%) | 0.82 **-1.4%** (-1.4% to -1.4%) | 380 **+3.0%** (+3.0% to +3.0%) |
| bench-cb4f148 | 195,446 **+0.2%** (+0.2% to +0.2%) | 7.54 **-1.8%** (-1.8% to -1.8%) | 8.06 **+0.0%** (+0.0% to +0.0%) | 2,325,194 **-0.0%** (-0.0% to -0.0%) | 0.80 **-3.2%** (-3.2% to -3.2%) | 371 **+0.9%** (+0.9% to +0.9%) |
| bench-b827873 | 195,614 **+0.1%** (+0.1% to +0.1%) | 8.12 **+5.8%** (+5.8% to +5.8%) | 9.03 **+11.4%** (+11.4% to +11.4%) | 1,650,266 **-29.3%** (-29.3% to -29.3%) | 1.21 **+45.7%** (+45.7% to +45.7%) | 372 **+0.8%** (+0.8% to +0.8%) |
| bench-63b1a4f | 194,963 **-0.3%** (-0.3% to -0.3%) | 8.25 **+5.6%** (+5.6% to +5.6%) | 9.05 **+12.0%** (+12.0% to +12.0%) | 1,627,710 **-30.3%** (-30.3% to -30.3%) | 1.22 **+47.6%** (+47.6% to +47.6%) | 367 **+1.7%** (+1.7% to +1.7%) |
| bench-4b3ddca | 195,104 **-0.0%** (-0.0% to -0.0%) | 8.09 **+3.5%** (+3.5% to +3.5%) | 9.09 **+13.3%** (+13.3% to +13.3%) | 1,618,629 **-30.5%** (-30.5% to -30.5%) | 1.23 **+48.2%** (+48.2% to +48.2%) | 382 **+1.9%** (+1.9% to +1.9%) |
| bench-2faecdb | 196,484 **+0.5%** (+0.5% to +0.5%) | 8.34 **+6.9%** (+6.9% to +6.9%) | 9.22 **+14.1%** (+14.1% to +14.1%) | 1,588,756 **-31.7%** (-31.7% to -31.7%) | 1.25 **+51.0%** (+51.0% to +51.0%) | 380 **+1.3%** (+1.3% to +1.3%) |
| head | 195,068 **+0.4%** (+0.4% to +0.4%) | 8.33 **+6.8%** (+6.8% to +6.8%) | 9.19 **+14.5%** (+14.5% to +14.5%) | 1,620,227 **-30.5%** (-30.5% to -30.5%) | 1.23 **+48.5%** (+48.5% to +48.5%) | 373 **+0.6%** (+0.6% to +0.6%) |

- bench-baseline: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- bench-798960c: 3515251 [skip ci] The tree of 798960c: Stop a server gracefully: stop(gracePeriod, timeout) 3fd797e78800 d81f08245adc 
- bench-de4c63c: 8cac870 [skip ci] The tree of de4c63c: Fix what the final review found in the core: start, close and stop d3516ae73eb0 006afd2842e8 
- bench-6215bb9: bde1f46 [skip ci] The tree of 6215bb9: Fix heads split across receives, and close next to keep-alive 7d96a2dcddc9 4a850914b77e 
- bench-6bd8934: b9ee5bb [skip ci] The tree of 6bd8934: Document the lifecycle of a server, and give stop 10 seconds by default 01aed8b1ca8c 4a850914b77e 
- bench-ecdb01e: 070860b [skip ci] The tree of ecdb01e: Let Server.join suspend, and keep shutdown signals off the ring threads 5f05a293a9a2 eb4d7f401342 
- bench-08c4509: 17ae651 [skip ci] The tree of 08c4509: Let Server.start suspend, and keep start, stop, join and port as its API 99978336c769 93cfa38b4c03 
- bench-7a99009: ea5714f [skip ci] The tree of 7a99009: Use currentCoroutineContext in TcpConnection 8ee803e9f296 93cfa38b4c03 
- bench-cb4f148: 22274cd [skip ci] The tree of cb4f148: Fix the review's findings in uring, and add TLS, deadlines and certificate reload 54e7e866025e 548a3f764a07 
- bench-b827873: 098e05e [skip ci] The tree of b827873: Serve HTTP/2, HTTPS, request bodies and streamed responses in uring-http 6a78b90066ab 0959e34d0aa1 
- bench-63b1a4f: f2a04fe [skip ci] The tree of 63b1a4f: Fix the second review's findings 531bfce2fcdf f95551c84c10 
- bench-4b3ddca: 18dfa92 [skip ci] The tree of 4b3ddca: Check native memory in the checks and the loopback fuzzers 5ced1eee5682 c3d18126a28c 
- bench-2faecdb: b3513db [skip ci] The tree of 2faecdb: Attack the servers, and fix what the attacks found 966a63b4604e 9ed7d70fa343 
- head: 315e5bc [skip ci] Let every build finish when one fails a0aa3fc667f9 63000f70488d 

Server CPUs busy, the median over rounds and machines:
bench-baseline plaintext 1.50, json 1.58, pipelined x16 1.93, fixed-rate json 0.53;
bench-798960c plaintext 1.47, json 1.56, pipelined x16 1.94, fixed-rate json 0.53;
bench-de4c63c plaintext 1.49, json 1.56, pipelined x16 1.91, fixed-rate json 0.53;
bench-6215bb9 plaintext 1.49, json 1.55, pipelined x16 1.91, fixed-rate json 0.54;
bench-6bd8934 plaintext 1.47, json 1.56, pipelined x16 1.91, fixed-rate json 0.54;
bench-ecdb01e plaintext 1.43, json 1.55, pipelined x16 1.90, fixed-rate json 0.54;
bench-08c4509 plaintext 1.47, json 1.57, pipelined x16 1.87, fixed-rate json 0.54;
bench-7a99009 plaintext 1.47, json 1.56, pipelined x16 1.90, fixed-rate json 0.54;
bench-cb4f148 plaintext 1.51, json 1.58, pipelined x16 1.87, fixed-rate json 0.54;
bench-b827873 plaintext 1.59, json 1.75, pipelined x16 1.99, fixed-rate json 0.56;
bench-63b1a4f plaintext 1.62, json 1.77, pipelined x16 1.99, fixed-rate json 0.57;
bench-4b3ddca plaintext 1.60, json 1.76, pipelined x16 1.99, fixed-rate json 0.57;
bench-2faecdb plaintext 1.64, json 1.82, pipelined x16 1.99, fixed-rate json 0.58;
head plaintext 1.63, json 1.80, pipelined x16 1.99, fixed-rate json 0.56;

Client errors and non-2xx responses, all rounds: bench-baseline 0, bench-798960c 0, bench-de4c63c 0, bench-6215bb9 0, bench-6bd8934 0, bench-ecdb01e 0, bench-08c4509 0, bench-7a99009 0, bench-cb4f148 0, bench-b827873 0, bench-63b1a4f 0, bench-4b3ddca 0, bench-2faecdb 0, head 0.

## Machines

- native-2: AMD EPYC 9V74 80-Core Processor, 4 cpus, kernel 7.0.0-1020-azure; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256

- bench-baseline: e21610e The tree of 8df8048, the last before the hardening: the benchmark's baseline ee5446ed6f49 c26e54a8d990 
- bench-798960c: 3515251 [skip ci] The tree of 798960c: Stop a server gracefully: stop(gracePeriod, timeout) 3fd797e78800 d81f08245adc 
- bench-de4c63c: 8cac870 [skip ci] The tree of de4c63c: Fix what the final review found in the core: start, close and stop d3516ae73eb0 006afd2842e8 
- bench-6215bb9: bde1f46 [skip ci] The tree of 6215bb9: Fix heads split across receives, and close next to keep-alive 7d96a2dcddc9 4a850914b77e 
- bench-6bd8934: b9ee5bb [skip ci] The tree of 6bd8934: Document the lifecycle of a server, and give stop 10 seconds by default 01aed8b1ca8c 4a850914b77e 
- bench-ecdb01e: 070860b [skip ci] The tree of ecdb01e: Let Server.join suspend, and keep shutdown signals off the ring threads 5f05a293a9a2 eb4d7f401342 
- bench-08c4509: 17ae651 [skip ci] The tree of 08c4509: Let Server.start suspend, and keep start, stop, join and port as its API 99978336c769 93cfa38b4c03 
- bench-7a99009: ea5714f [skip ci] The tree of 7a99009: Use currentCoroutineContext in TcpConnection 8ee803e9f296 93cfa38b4c03 
- bench-cb4f148: 22274cd [skip ci] The tree of cb4f148: Fix the review's findings in uring, and add TLS, deadlines and certificate reload 54e7e866025e 548a3f764a07 
- bench-b827873: 098e05e [skip ci] The tree of b827873: Serve HTTP/2, HTTPS, request bodies and streamed responses in uring-http 6a78b90066ab 0959e34d0aa1 
- bench-63b1a4f: f2a04fe [skip ci] The tree of 63b1a4f: Fix the second review's findings 531bfce2fcdf f95551c84c10 
- bench-4b3ddca: 18dfa92 [skip ci] The tree of 4b3ddca: Check native memory in the checks and the loopback fuzzers 5ced1eee5682 c3d18126a28c 
- bench-2faecdb: b3513db [skip ci] The tree of 2faecdb: Attack the servers, and fix what the attacks found 966a63b4604e 9ed7d70fa343 
- head: 315e5bc [skip ci] Let every build finish when one fails a0aa3fc667f9 63000f70488d 
