# uring-app builds compared

The first build is the reference. Each round ran every build once, one after another, so a round gives one ratio for each other build against the reference on one machine. A change is the median of those ratios; the machines column gives each machine's median, the rounds column the range of every ratio. Values are medians of every round anywhere. CPU µs a request is the server's CPU time over a scenario divided by its responses. 

## jvm: 1 machine, 3 rounds each

| build | plaintext req/s | plaintext CPU µs | json CPU µs | pipelined req/s | pipelined CPU µs | fixed-rate p50 µs |
|---|---:|---:|---:|---:|---:|---:|
| bench-baseline | 150,012 | 9.25 | 9.02 | 1,802,238 | 0.72 | 542 |
| bench-798960c | 150,597 **+0.4%** (+0.4% to +0.4%) | 9.23 **-0.8%** (-0.8% to -0.8%) | 9.16 **+1.5%** (+1.5% to +1.5%) | 1,804,448 **+0.2%** (+0.2% to +0.2%) | 0.72 **-1.1%** (-1.1% to -1.1%) | 503 **-11.0%** (-11.0% to -11.0%) |
| bench-de4c63c | 151,043 **+0.7%** (+0.7% to +0.7%) | 9.05 **-2.2%** (-2.2% to -2.2%) | 9.30 **+1.6%** (+1.6% to +1.6%) | 1,802,224 **-0.0%** (-0.0% to -0.0%) | 0.72 **-0.4%** (-0.4% to -0.4%) | 517 **-5.5%** (-5.5% to -5.5%) |
| bench-6215bb9 | 150,853 **+0.3%** (+0.3% to +0.3%) | 9.10 **-1.4%** (-1.4% to -1.4%) | 8.94 **-0.8%** (-0.8% to -0.8%) | 1,791,128 **-0.6%** (-0.6% to -0.6%) | 0.72 **-3.1%** (-3.1% to -3.1%) | 551 **-2.5%** (-2.5% to -2.5%) |
| bench-6bd8934 | 150,939 **+0.1%** (+0.1% to +0.1%) | 8.92 **-2.7%** (-2.7% to -2.7%) | 8.93 **-1.7%** (-1.7% to -1.7%) | 1,798,332 **-0.1%** (-0.1% to -0.1%) | 0.73 **+0.8%** (+0.8% to +0.8%) | 512 **-9.4%** (-9.4% to -9.4%) |
| bench-ecdb01e | 150,349 **-0.0%** (-0.0% to -0.0%) | 9.19 **-0.2%** (-0.2% to -0.2%) | 9.03 **+2.4%** (+2.4% to +2.4%) | 1,796,203 **-0.2%** (-0.2% to -0.2%) | 0.70 **-2.9%** (-2.9% to -2.9%) | 528 **+5.2%** (+5.2% to +5.2%) |
| bench-08c4509 | 150,580 **+0.4%** (+0.4% to +0.4%) | 9.06 **+1.8%** (+1.8% to +1.8%) | 9.13 **+2.5%** (+2.5% to +2.5%) | 1,799,397 **-0.0%** (-0.0% to -0.0%) | 0.71 **-2.7%** (-2.7% to -2.7%) | 536 **+1.7%** (+1.7% to +1.7%) |
| bench-7a99009 | 150,559 **+0.4%** (+0.4% to +0.4%) | 9.18 **-0.9%** (-0.9% to -0.9%) | 8.95 **+0.0%** (+0.0% to +0.0%) | 1,795,673 **-0.2%** (-0.2% to -0.2%) | 0.72 **-0.7%** (-0.7% to -0.7%) | 509 **-4.8%** (-4.8% to -4.8%) |
| bench-cb4f148 | 150,868 **+0.3%** (+0.3% to +0.3%) | 8.83 **-3.1%** (-3.1% to -3.1%) | 9.02 **+0.0%** (+0.0% to +0.0%) | 1,800,312 **+0.1%** (+0.1% to +0.1%) | 0.72 **-0.2%** (-0.2% to -0.2%) | 537 **-0.9%** (-0.9% to -0.9%) |
| bench-b827873 | 150,435 **+0.3%** (+0.3% to +0.3%) | 9.39 **+1.0%** (+1.0% to +1.0%) | 9.69 **+8.1%** (+8.1% to +8.1%) | 1,614,789 **-10.4%** (-10.4% to -10.4%) | 1.15 **+59.1%** (+59.1% to +59.1%) | 564 **+4.4%** (+4.4% to +4.4%) |
| bench-63b1a4f | 150,184 **+0.1%** (+0.1% to +0.1%) | 9.47 **+6.7%** (+6.7% to +6.7%) | 9.59 **+7.2%** (+7.2% to +7.2%) | 1,635,270 **-9.2%** (-9.2% to -9.2%) | 1.15 **+58.6%** (+58.6% to +58.6%) | 539 **-0.6%** (-0.6% to -0.6%) |
| bench-4b3ddca | 150,204 **+0.1%** (+0.1% to +0.1%) | 9.58 **+3.0%** (+3.0% to +3.0%) | 9.77 **+10.8%** (+10.8% to +10.8%) | 1,644,152 **-8.8%** (-8.8% to -8.8%) | 1.16 **+60.2%** (+60.2% to +60.2%) | 545 **+0.6%** (+0.6% to +0.6%) |
| bench-2faecdb | 150,152 **-0.2%** (-0.2% to -0.2%) | 9.71 **+5.9%** (+5.9% to +5.9%) | 9.55 **+8.2%** (+8.2% to +8.2%) | 1,621,469 **-10.0%** (-10.0% to -10.0%) | 1.16 **+60.2%** (+60.2% to +60.2%) | 518 **-4.4%** (-4.4% to -4.4%) |
| head | 151,374 **+1.0%** (+1.0% to +1.0%) | 13.00 **+39.8%** (+39.8% to +39.8%) | 13.23 **+46.8%** (+46.8% to +46.8%) | 885,292 **-50.9%** (-50.9% to -50.9%) | 2.26 **+211.4%** (+211.4% to +211.4%) | 514 **-9.0%** (-9.0% to -9.0%) |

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
bench-baseline plaintext 1.38, json 1.36, pipelined x16 1.30, fixed-rate json 0.65;
bench-798960c plaintext 1.39, json 1.38, pipelined x16 1.30, fixed-rate json 0.64;
bench-de4c63c plaintext 1.36, json 1.39, pipelined x16 1.30, fixed-rate json 0.63;
bench-6215bb9 plaintext 1.37, json 1.34, pipelined x16 1.29, fixed-rate json 0.66;
bench-6bd8934 plaintext 1.34, json 1.35, pipelined x16 1.31, fixed-rate json 0.63;
bench-ecdb01e plaintext 1.37, json 1.36, pipelined x16 1.26, fixed-rate json 0.66;
bench-08c4509 plaintext 1.36, json 1.37, pipelined x16 1.28, fixed-rate json 0.64;
bench-7a99009 plaintext 1.38, json 1.35, pipelined x16 1.30, fixed-rate json 0.62;
bench-cb4f148 plaintext 1.33, json 1.36, pipelined x16 1.29, fixed-rate json 0.65;
bench-b827873 plaintext 1.41, json 1.45, pipelined x16 1.84, fixed-rate json 0.70;
bench-63b1a4f plaintext 1.43, json 1.45, pipelined x16 1.88, fixed-rate json 0.68;
bench-4b3ddca plaintext 1.44, json 1.47, pipelined x16 1.89, fixed-rate json 0.69;
bench-2faecdb plaintext 1.46, json 1.44, pipelined x16 1.88, fixed-rate json 0.68;
head plaintext 1.97, json 1.98, pipelined x16 2.00, fixed-rate json 0.85;

Client errors and non-2xx responses, all rounds: bench-baseline 0, bench-798960c 0, bench-de4c63c 0, bench-6215bb9 0, bench-6bd8934 0, bench-ecdb01e 0, bench-08c4509 0, bench-7a99009 0, bench-cb4f148 0, bench-b827873 0, bench-63b1a4f 0, bench-4b3ddca 0, bench-2faecdb 0, head 0.

## Machines

- jvm-1: AMD EPYC 9V74 80-Core Processor, 4 cpus, kernel 7.0.0-1020-azure; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256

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
