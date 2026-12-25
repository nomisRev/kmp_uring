# uring-app builds compared

The first build is the reference. Each round ran every build once, one after another, so a round gives one ratio for each other build against the reference on one machine. A change is the median of those ratios; the machines column gives each machine's median, the rounds column the range of every ratio. Values are medians of every round anywhere. CPU µs a request is the server's CPU time over a scenario divided by its responses. 

## native: 1 machine, 3 rounds each

| build | plaintext req/s | plaintext CPU µs | json CPU µs | pipelined req/s | pipelined CPU µs | fixed-rate p50 µs |
|---|---:|---:|---:|---:|---:|---:|
| bench-baseline | 380,693 | 4.44 | 5.20 | 3,537,844 | 0.56 | 267 |
| bench-798960c | 378,200 **-1.2%** (-1.2% to -1.2%) | 4.44 **-0.0%** (-0.0% to -0.0%) | 5.21 **-0.1%** (-0.1% to -0.1%) | 3,582,434 **+1.5%** (+1.5% to +1.5%) | 0.56 **-1.5%** (-1.5% to -1.5%) | 284 **+4.5%** (+4.5% to +4.5%) |
| bench-de4c63c | 379,988 **-0.2%** (-0.2% to -0.2%) | 4.44 **-0.1%** (-0.1% to -0.1%) | 5.26 **-0.0%** (-0.0% to -0.0%) | 3,679,302 **+3.1%** (+3.1% to +3.1%) | 0.54 **-3.0%** (-3.0% to -3.0%) | 273 **+1.7%** (+1.7% to +1.7%) |
| bench-6215bb9 | 381,216 **+0.1%** (+0.1% to +0.1%) | 4.39 **-1.1%** (-1.1% to -1.1%) | 5.19 **-0.1%** (-0.1% to -0.1%) | 3,586,885 **+1.9%** (+1.9% to +1.9%) | 0.55 **-1.8%** (-1.8% to -1.8%) | 282 **-1.7%** (-1.7% to -1.7%) |
| bench-6bd8934 | 384,380 **+1.0%** (+1.0% to +1.0%) | 4.40 **-0.8%** (-0.8% to -0.8%) | 5.28 **+0.3%** (+0.3% to +0.3%) | 3,610,418 **+2.4%** (+2.4% to +2.4%) | 0.55 **-2.6%** (-2.6% to -2.6%) | 270 **-2.2%** (-2.2% to -2.2%) |
| bench-ecdb01e | 387,402 **+1.8%** (+1.8% to +1.8%) | 4.32 **-2.7%** (-2.7% to -2.7%) | 5.18 **-0.6%** (-0.6% to -0.6%) | 3,667,532 **+3.7%** (+3.7% to +3.7%) | 0.54 **-3.8%** (-3.8% to -3.8%) | 286 **+7.5%** (+7.5% to +7.5%) |
| bench-08c4509 | 386,984 **+1.8%** (+1.8% to +1.8%) | 4.34 **-2.6%** (-2.6% to -2.6%) | 5.18 **-0.2%** (-0.2% to -0.2%) | 3,675,754 **+2.4%** (+2.4% to +2.4%) | 0.54 **-2.3%** (-2.3% to -2.3%) | 262 **-2.8%** (-2.8% to -2.8%) |
| bench-7a99009 | 383,006 **+0.6%** (+0.6% to +0.6%) | 4.45 **-0.2%** (-0.2% to -0.2%) | 5.20 **+0.0%** (+0.0% to +0.0%) | 3,709,137 **+4.2%** (+4.2% to +4.2%) | 0.54 **-4.2%** (-4.2% to -4.2%) | 278 **+0.0%** (+0.0% to +0.0%) |
| bench-cb4f148 | 380,151 **-0.1%** (-0.1% to -0.1%) | 4.51 **+1.4%** (+1.4% to +1.4%) | 5.16 **-1.3%** (-1.3% to -1.3%) | 3,724,863 **+3.6%** (+3.6% to +3.6%) | 0.53 **-5.9%** (-5.9% to -5.9%) | 261 **-1.9%** (-1.9% to -1.9%) |
| bench-b827873 | 370,141 **-3.9%** (-3.9% to -3.9%) | 4.89 **+11.3%** (+11.3% to +11.3%) | 5.75 **+10.1%** (+10.1% to +10.1%) | 2,457,058 **-30.7%** (-30.7% to -30.7%) | 0.81 **+44.2%** (+44.2% to +44.2%) | 284 **+5.6%** (+5.6% to +5.6%) |
| bench-63b1a4f | 376,283 **-1.9%** (-1.9% to -1.9%) | 4.85 **+10.2%** (+10.2% to +10.2%) | 5.76 **+10.4%** (+10.4% to +10.4%) | 2,411,368 **-31.5%** (-31.5% to -31.5%) | 0.83 **+46.1%** (+46.1% to +46.1%) | 278 **+4.5%** (+4.5% to +4.5%) |
| bench-4b3ddca | 377,968 **-0.7%** (-0.7% to -0.7%) | 4.82 **+8.6%** (+8.6% to +8.6%) | 5.77 **+11.6%** (+11.6% to +11.6%) | 2,464,341 **-31.1%** (-31.1% to -31.1%) | 0.81 **+45.3%** (+45.3% to +45.3%) | 286 **+7.1%** (+7.1% to +7.1%) |
| bench-2faecdb | 373,561 **-2.8%** (-2.8% to -2.8%) | 4.93 **+12.3%** (+12.3% to +12.3%) | 5.57 **+7.2%** (+7.2% to +7.2%) | 2,363,101 **-33.9%** (-33.9% to -33.9%) | 0.84 **+51.3%** (+51.3% to +51.3%) | 286 **+3.4%** (+3.4% to +3.4%) |
| head | 370,074 **-3.2%** (-3.2% to -3.2%) | 4.96 **+11.8%** (+11.8% to +11.8%) | 5.60 **+7.8%** (+7.8% to +7.8%) | 2,432,192 **-31.3%** (-31.3% to -31.3%) | 0.82 **+45.4%** (+45.4% to +45.4%) | 285 **+6.7%** (+6.7% to +6.7%) |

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
bench-baseline plaintext 1.69, json 1.85, pipelined x16 1.99, fixed-rate json 0.35;
bench-798960c plaintext 1.67, json 1.85, pipelined x16 1.99, fixed-rate json 0.36;
bench-de4c63c plaintext 1.68, json 1.85, pipelined x16 1.99, fixed-rate json 0.35;
bench-6215bb9 plaintext 1.68, json 1.84, pipelined x16 1.98, fixed-rate json 0.35;
bench-6bd8934 plaintext 1.69, json 1.85, pipelined x16 1.98, fixed-rate json 0.35;
bench-ecdb01e plaintext 1.67, json 1.84, pipelined x16 1.98, fixed-rate json 0.35;
bench-08c4509 plaintext 1.68, json 1.84, pipelined x16 1.99, fixed-rate json 0.34;
bench-7a99009 plaintext 1.70, json 1.86, pipelined x16 1.99, fixed-rate json 0.35;
bench-cb4f148 plaintext 1.71, json 1.84, pipelined x16 1.96, fixed-rate json 0.35;
bench-b827873 plaintext 1.82, json 1.95, pipelined x16 1.99, fixed-rate json 0.38;
bench-63b1a4f plaintext 1.82, json 1.96, pipelined x16 1.99, fixed-rate json 0.37;
bench-4b3ddca plaintext 1.82, json 1.96, pipelined x16 1.99, fixed-rate json 0.37;
bench-2faecdb plaintext 1.85, json 1.95, pipelined x16 1.99, fixed-rate json 0.39;
head plaintext 1.83, json 1.95, pipelined x16 1.99, fixed-rate json 0.38;

Client errors and non-2xx responses, all rounds: bench-baseline 0, bench-798960c 0, bench-de4c63c 0, bench-6215bb9 0, bench-6bd8934 0, bench-ecdb01e 0, bench-08c4509 0, bench-7a99009 0, bench-cb4f148 0, bench-b827873 0, bench-63b1a4f 0, bench-4b3ddca 0, bench-2faecdb 0, head 0.

## Machines

- native-3: Intel(R) Xeon(R) 6975P-C, 4 cpus, kernel 7.0.0-1018-aws; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256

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
