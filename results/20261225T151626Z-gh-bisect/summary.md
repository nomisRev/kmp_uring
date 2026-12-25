# uring-app builds compared

The first build is the reference. Each round ran every build once, one after another, so a round gives one ratio for each other build against the reference on one machine. A change is the median of those ratios; the machines column gives each machine's median, the rounds column the range of every ratio. Values are medians of every round anywhere. CPU µs a request is the server's CPU time over a scenario divided by its responses. 

## jvm: 3 machines, 3 rounds each

| build | plaintext req/s | plaintext CPU µs | json CPU µs | pipelined req/s | pipelined CPU µs | fixed-rate p50 µs |
|---|---:|---:|---:|---:|---:|---:|
| bench-baseline | 240,764 | 5.94 | 6.00 | 2,496,774 | 0.55 | 370 |
| bench-798960c | 239,723 **-0.2%** (-0.4% to +0.4%) | 5.97 **+0.4%** (-0.8% to +0.5%) | 6.10 **+1.5%** (-0.3% to +1.8%) | 2,506,501 **+0.2%** (-0.2% to +0.8%) | 0.55 **-1.1%** (-1.4% to -0.4%) | 368 **-0.8%** (-11.0% to -0.5%) |
| bench-de4c63c | 237,882 **-0.7%** (-1.3% to +0.7%) | 6.16 **+1.1%** (-2.2% to +4.6%) | 6.10 **+1.2%** (-0.4% to +1.7%) | 2,485,879 **-0.0%** (-0.0% to +0.5%) | 0.55 **-0.3%** (-0.4% to +0.8%) | 379 **+0.5%** (-5.5% to +2.4%) |
| bench-6215bb9 | 238,660 **-0.0%** (-0.9% to +1.3%) | 6.03 **-1.3%** (-1.7% to +1.6%) | 6.16 **-0.5%** (-0.8% to +2.1%) | 2,484,438 **-0.6%** (-0.6% to +0.9%) | 0.55 **-0.5%** (-3.1% to -0.1%) | 376 **+1.3%** (-5.1% to +1.6%) |
| bench-6bd8934 | 237,477 **-0.7%** (-1.3% to +0.1%) | 6.06 **+1.0%** (-2.7% to +1.8%) | 6.22 **+1.7%** (-1.7% to +2.4%) | 2,470,829 **-0.4%** (-1.9% to +0.5%) | 0.56 **+0.8%** (-0.2% to +3.9%) | 382 **+1.4%** (-9.4% to +3.2%) |
| bench-ecdb01e | 239,741 **-0.0%** (-0.4% to +0.1%) | 6.08 **+0.5%** (-0.2% to +3.0%) | 6.07 **-0.5%** (-1.3% to +2.4%) | 2,504,918 **-0.2%** (-0.2% to +0.8%) | 0.54 **-1.0%** (-2.9% to -0.2%) | 375 **+1.1%** (-7.1% to +5.2%) |
| bench-08c4509 | 238,821 **-0.2%** (-0.8% to +0.4%) | 6.03 **+1.3%** (-1.3% to +1.8%) | 6.09 **+0.9%** (+0.4% to +2.5%) | 2,483,428 **-0.0%** (-0.0% to +1.0%) | 0.55 **-0.5%** (-2.7% to -0.4%) | 374 **+0.8%** (-5.5% to +1.7%) |
| bench-7a99009 | 237,154 **+0.4%** (-1.9% to +0.6%) | 6.10 **-0.4%** (-0.9% to +0.9%) | 6.26 **+0.0%** (-0.6% to +2.2%) | 2,454,432 **-0.2%** (-1.8% to +1.2%) | 0.54 **-0.7%** (-0.9% to -0.7%) | 385 **-1.6%** (-10.2% to +4.6%) |
| bench-cb4f148 | 237,843 **+0.3%** (-1.7% to +1.2%) | 5.95 **-0.8%** (-3.1% to +0.8%) | 6.19 **+0.5%** (-1.0% to +1.0%) | 2,468,419 **-0.2%** (-2.0% to +3.4%) | 0.54 **-0.8%** (-4.0% to -0.2%) | 381 **-0.8%** (-5.7% to +3.0%) |
| bench-b827873 | 235,361 **-0.8%** (-2.2% to +0.3%) | 6.55 **+7.2%** (+1.0% to +10.4%) | 6.53 **+8.8%** (+8.1% to +10.0%) | 2,055,609 **-14.8%** (-17.2% to -10.4%) | 0.95 **+60.5%** (+59.0% to +71.0%) | 381 **+3.0%** (-1.7% to +4.4%) |
| bench-63b1a4f | 235,679 **-0.5%** (-2.8% to +0.1%) | 6.69 **+8.5%** (+6.7% to +11.8%) | 6.68 **+8.7%** (+7.2% to +12.1%) | 2,069,785 **-16.7%** (-16.9% to -9.2%) | 0.96 **+65.9%** (+58.6% to +75.2%) | 379 **+1.3%** (-1.1% to +2.4%) |
| bench-4b3ddca | 237,363 **-0.3%** (-1.9% to +0.1%) | 6.72 **+8.2%** (+3.0% to +12.8%) | 6.79 **+11.3%** (+10.1% to +12.2%) | 2,017,125 **-17.1%** (-19.1% to -8.8%) | 0.99 **+63.3%** (+60.2% to +78.4%) | 378 **+0.7%** (+0.6% to +2.2%) |
| bench-2faecdb | 239,482 **-0.3%** (-2.0% to -0.2%) | 6.59 **+8.6%** (+5.9% to +10.7%) | 6.66 **+9.9%** (+8.2% to +11.1%) | 2,028,398 **-17.0%** (-18.8% to -10.0%) | 0.98 **+63.1%** (+60.2% to +78.9%) | 377 **+2.4%** (-4.4% to +4.9%) |
| head | 237,670 **-0.8%** (-8.7% to +1.0%) | 8.38 **+40.9%** (+39.8% to +42.1%) | 8.68 **+46.8%** (+45.2% to +57.0%) | 1,232,045 **-50.9%** (-68.3% to -48.3%) | 1.62 **+211.4%** (+182.6% to +330.1%) | 373 **+1.4%** (-9.0% to +1.4%) |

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
bench-baseline plaintext 1.42, json 1.45, pipelined x16 1.36, fixed-rate json 0.44;
bench-798960c plaintext 1.44, json 1.47, pipelined x16 1.35, fixed-rate json 0.44;
bench-de4c63c plaintext 1.46, json 1.46, pipelined x16 1.36, fixed-rate json 0.45;
bench-6215bb9 plaintext 1.44, json 1.46, pipelined x16 1.35, fixed-rate json 0.45;
bench-6bd8934 plaintext 1.45, json 1.48, pipelined x16 1.38, fixed-rate json 0.45;
bench-ecdb01e plaintext 1.44, json 1.45, pipelined x16 1.35, fixed-rate json 0.44;
bench-08c4509 plaintext 1.44, json 1.45, pipelined x16 1.36, fixed-rate json 0.45;
bench-7a99009 plaintext 1.44, json 1.48, pipelined x16 1.34, fixed-rate json 0.45;
bench-cb4f148 plaintext 1.42, json 1.46, pipelined x16 1.34, fixed-rate json 0.46;
bench-b827873 plaintext 1.54, json 1.58, pipelined x16 1.98, fixed-rate json 0.49;
bench-63b1a4f plaintext 1.58, json 1.59, pipelined x16 1.98, fixed-rate json 0.51;
bench-4b3ddca plaintext 1.60, json 1.62, pipelined x16 1.99, fixed-rate json 0.49;
bench-2faecdb plaintext 1.58, json 1.60, pipelined x16 1.98, fixed-rate json 0.48;
head plaintext 1.99, json 1.99, pipelined x16 2.00, fixed-rate json 0.60;

Client errors and non-2xx responses, all rounds: bench-baseline 0, bench-798960c 0, bench-de4c63c 0, bench-6215bb9 0, bench-6bd8934 0, bench-ecdb01e 0, bench-08c4509 0, bench-7a99009 0, bench-cb4f148 0, bench-b827873 0, bench-63b1a4f 0, bench-4b3ddca 0, bench-2faecdb 0, head 0.

## native: 3 machines, 3 rounds each

| build | plaintext req/s | plaintext CPU µs | json CPU µs | pipelined req/s | pipelined CPU µs | fixed-rate p50 µs |
|---|---:|---:|---:|---:|---:|---:|
| bench-baseline | 238,713 | 7.34 | 8.08 | 2,325,282 | 0.83 | 369 |
| bench-798960c | 237,217 **-0.8%** (-1.2% to -0.0%) | 7.33 **-0.1%** (-2.1% to -0.0%) | 7.98 **-0.1%** (-1.3% to -0.1%) | 2,347,579 **-0.3%** (-0.6% to +1.5%) | 0.83 **+0.0%** (-1.5% to +0.9%) | 361 **+0.5%** (+0.3% to +4.5%) |
| bench-de4c63c | 238,386 **+0.2%** (-0.2% to +2.8%) | 7.38 **-0.2%** (-4.6% to +1.7%) | 7.99 **-0.0%** (-0.3% to +0.9%) | 2,363,421 **+0.3%** (-1.9% to +3.1%) | 0.82 **-1.3%** (-3.0% to +1.8%) | 365 **-1.0%** (-2.7% to +1.7%) |
| bench-6215bb9 | 238,536 **-0.1%** (-0.2% to +0.1%) | 7.38 **-0.5%** (-1.9% to -0.1%) | 7.88 **-0.5%** (-1.6% to +0.1%) | 2,346,360 **-0.7%** (-5.3% to +1.9%) | 0.82 **-0.7%** (-1.8% to +5.3%) | 369 **-1.6%** (-1.7% to -0.8%) |
| bench-6bd8934 | 238,844 **+0.1%** (-0.1% to +1.0%) | 7.33 **-0.8%** (-2.2% to +0.6%) | 8.04 **+0.0%** (-0.1% to +0.3%) | 2,336,729 **+0.2%** (-5.4% to +2.4%) | 0.82 **-0.4%** (-2.6% to +5.6%) | 378 **-0.3%** (-2.2% to +2.4%) |
| bench-ecdb01e | 238,030 **-0.1%** (-0.3% to +1.8%) | 7.32 **-2.7%** (-7.5% to +1.1%) | 7.96 **-0.6%** (-0.6% to +0.0%) | 2,322,408 **-0.3%** (-3.5% to +3.7%) | 0.81 **-1.9%** (-3.8% to +3.6%) | 376 **+2.2%** (+1.8% to +7.5%) |
| bench-08c4509 | 237,945 **-0.1%** (-0.8% to +1.8%) | 7.36 **-1.0%** (-2.6% to +0.4%) | 8.10 **+0.0%** (-0.2% to +0.2%) | 2,312,569 **-0.4%** (-3.0% to +2.4%) | 0.81 **-2.2%** (-2.4% to +3.0%) | 375 **+0.0%** (-2.8% to +0.8%) |
| bench-7a99009 | 238,553 **-0.2%** (-0.5% to +0.6%) | 7.37 **-1.0%** (-1.4% to +1.6%) | 8.01 **-0.0%** (-0.7% to +0.0%) | 2,330,284 **+0.3%** (-2.9% to +4.2%) | 0.82 **-1.4%** (-4.2% to +2.9%) | 380 **+1.3%** (+0.0% to +3.0%) |
| bench-cb4f148 | 237,930 **-0.0%** (-0.3% to +0.2%) | 7.50 **+1.1%** (-1.8% to +1.4%) | 8.06 **+0.0%** (-1.3% to +0.2%) | 2,325,194 **-0.0%** (-0.9% to +3.6%) | 0.80 **-3.2%** (-5.9% to +0.9%) | 371 **+0.0%** (-1.9% to +0.9%) |
| bench-b827873 | 236,798 **-0.8%** (-3.9% to +0.1%) | 8.12 **+10.0%** (+5.8% to +12.1%) | 8.79 **+9.5%** (+5.8% to +11.4%) | 1,650,266 **-31.0%** (-41.8% to -29.3%) | 1.21 **+46.0%** (+44.2% to +71.9%) | 372 **+0.8%** (+0.0% to +5.6%) |
| bench-63b1a4f | 237,834 **-0.5%** (-1.9% to -0.3%) | 8.13 **+10.2%** (+5.6% to +12.1%) | 8.87 **+10.4%** (+6.5% to +12.0%) | 1,627,710 **-31.5%** (-43.4% to -30.3%) | 1.22 **+48.1%** (+46.1% to +76.9%) | 367 **+1.6%** (+1.5% to +4.5%) |
| bench-4b3ddca | 236,854 **-0.2%** (-0.8% to -0.0%) | 8.09 **+8.6%** (+3.5% to +10.8%) | 8.88 **+11.1%** (+6.7% to +13.3%) | 1,618,629 **-31.9%** (-43.1% to -30.5%) | 1.23 **+48.2%** (+45.3% to +76.0%) | 382 **+1.9%** (+0.3% to +7.1%) |
| bench-2faecdb | 238,708 **-0.6%** (-2.8% to +0.5%) | 8.21 **+12.0%** (+6.9% to +12.6%) | 8.85 **+7.2%** (+5.9% to +14.1%) | 1,588,756 **-33.9%** (-43.5% to -31.7%) | 1.25 **+51.7%** (+51.0% to +77.4%) | 380 **+1.3%** (+1.0% to +3.4%) |
| head | 238,928 **-0.2%** (-3.2% to +0.4%) | 8.25 **+11.8%** (+6.8% to +12.8%) | 8.88 **+7.8%** (+6.7% to +14.5%) | 1,620,227 **-32.2%** (-43.5% to -30.5%) | 1.23 **+48.5%** (+45.4% to +77.6%) | 373 **+0.8%** (+0.6% to +6.7%) |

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
bench-baseline plaintext 1.69, json 1.85, pipelined x16 1.99, fixed-rate json 0.53;
bench-798960c plaintext 1.67, json 1.85, pipelined x16 1.99, fixed-rate json 0.53;
bench-de4c63c plaintext 1.68, json 1.85, pipelined x16 1.99, fixed-rate json 0.53;
bench-6215bb9 plaintext 1.68, json 1.84, pipelined x16 1.98, fixed-rate json 0.53;
bench-6bd8934 plaintext 1.69, json 1.85, pipelined x16 1.98, fixed-rate json 0.54;
bench-ecdb01e plaintext 1.67, json 1.84, pipelined x16 1.98, fixed-rate json 0.54;
bench-08c4509 plaintext 1.68, json 1.84, pipelined x16 1.99, fixed-rate json 0.54;
bench-7a99009 plaintext 1.70, json 1.86, pipelined x16 1.99, fixed-rate json 0.54;
bench-cb4f148 plaintext 1.71, json 1.84, pipelined x16 1.96, fixed-rate json 0.54;
bench-b827873 plaintext 1.82, json 1.95, pipelined x16 1.99, fixed-rate json 0.56;
bench-63b1a4f plaintext 1.82, json 1.96, pipelined x16 1.99, fixed-rate json 0.57;
bench-4b3ddca plaintext 1.82, json 1.96, pipelined x16 1.99, fixed-rate json 0.57;
bench-2faecdb plaintext 1.85, json 1.95, pipelined x16 1.99, fixed-rate json 0.58;
head plaintext 1.83, json 1.95, pipelined x16 1.99, fixed-rate json 0.56;

Client errors and non-2xx responses, all rounds: bench-baseline 0, bench-798960c 0, bench-de4c63c 0, bench-6215bb9 0, bench-6bd8934 0, bench-ecdb01e 0, bench-08c4509 0, bench-7a99009 0, bench-cb4f148 0, bench-b827873 0, bench-63b1a4f 0, bench-4b3ddca 0, bench-2faecdb 0, head 0.

## Machines

- jvm-1: AMD EPYC 9V74 80-Core Processor, 4 cpus, kernel 7.0.0-1020-azure; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256
- jvm-2: INTEL(R) XEON(R) PLATINUM 8573C, 4 cpus, kernel 7.0.0-1020-azure; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256
- jvm-3: Intel(R) Xeon(R) 6975P-C, 4 cpus, kernel 7.0.0-1018-aws; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256
- native-1: Intel(R) Xeon(R) Platinum 8370C CPU @ 2.80GHz, 4 cpus, kernel 7.0.0-1020-azure; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256
- native-2: AMD EPYC 9V74 80-Core Processor, 4 cpus, kernel 7.0.0-1020-azure; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256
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
