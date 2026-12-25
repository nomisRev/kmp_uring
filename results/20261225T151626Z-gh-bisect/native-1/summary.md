# uring-app builds compared

The first build is the reference. Each round ran every build once, one after another, so a round gives one ratio for each other build against the reference on one machine. A change is the median of those ratios; the machines column gives each machine's median, the rounds column the range of every ratio. Values are medians of every round anywhere. CPU µs a request is the server's CPU time over a scenario divided by its responses. 

## native: 1 machine, 3 rounds each

| build | plaintext req/s | plaintext CPU µs | json CPU µs | pipelined req/s | pipelined CPU µs | fixed-rate p50 µs |
|---|---:|---:|---:|---:|---:|---:|
| bench-baseline | 238,713 | 7.34 | 8.33 | 2,156,906 | 0.92 | 388 |
| bench-798960c | 237,217 **-0.9%** (-0.9% to -0.9%) | 7.33 **-0.1%** (-0.1% to -0.1%) | 8.32 **-0.1%** (-0.1% to -0.1%) | 2,135,334 **-0.6%** (-0.6% to -0.6%) | 0.93 **+0.9%** (+0.9% to +0.9%) | 393 **+0.5%** (+0.5% to +0.5%) |
| bench-de4c63c | 238,386 **+0.0%** (+0.0% to +0.0%) | 7.46 **+1.7%** (+1.7% to +1.7%) | 8.39 **+0.9%** (+0.9% to +0.9%) | 2,113,680 **-1.9%** (-1.9% to -1.9%) | 0.94 **+1.8%** (+1.8% to +1.8%) | 390 **-1.0%** (-1.0% to -1.0%) |
| bench-6215bb9 | 238,536 **-0.1%** (-0.1% to -0.1%) | 7.38 **-0.1%** (-0.1% to -0.1%) | 8.36 **+0.1%** (+0.1% to +0.1%) | 2,042,648 **-5.3%** (-5.3% to -5.3%) | 0.97 **+5.3%** (+5.3% to +5.3%) | 385 **-0.8%** (-0.8% to -0.8%) |
| bench-6bd8934 | 238,844 **+0.1%** (+0.1% to +0.1%) | 7.33 **+0.6%** (+0.6% to +0.6%) | 8.37 **-0.1%** (-0.1% to -0.1%) | 2,038,615 **-5.4%** (-5.4% to -5.4%) | 0.98 **+5.6%** (+5.6% to +5.6%) | 387 **-0.3%** (-0.3% to -0.3%) |
| bench-ecdb01e | 238,030 **-0.3%** (-0.3% to -0.3%) | 7.42 **+1.1%** (+1.1% to +1.1%) | 8.33 **+0.0%** (+0.0% to +0.0%) | 2,093,638 **-3.5%** (-3.5% to -3.5%) | 0.95 **+3.6%** (+3.6% to +3.6%) | 395 **+1.8%** (+1.8% to +1.8%) |
| bench-08c4509 | 237,945 **-0.8%** (-0.8% to -0.8%) | 7.36 **+0.4%** (+0.4% to +0.4%) | 8.34 **+0.0%** (+0.0% to +0.0%) | 2,094,042 **-3.0%** (-3.0% to -3.0%) | 0.95 **+3.0%** (+3.0% to +3.0%) | 391 **+0.8%** (+0.8% to +0.8%) |
| bench-7a99009 | 238,553 **-0.2%** (-0.2% to -0.2%) | 7.37 **+1.6%** (+1.6% to +1.6%) | 8.31 **-0.1%** (-0.1% to -0.1%) | 2,091,712 **-2.9%** (-2.9% to -2.9%) | 0.95 **+2.9%** (+2.9% to +2.9%) | 385 **+0.0%** (+0.0% to +0.0%) |
| bench-cb4f148 | 237,930 **-0.3%** (-0.3% to -0.3%) | 7.50 **+1.3%** (+1.3% to +1.3%) | 8.38 **+0.2%** (+0.2% to +0.2%) | 2,136,937 **-0.9%** (-0.9% to -0.9%) | 0.93 **+0.9%** (+0.9% to +0.9%) | 385 **+0.0%** (+0.0% to +0.0%) |
| bench-b827873 | 236,798 **-0.8%** (-0.8% to -0.8%) | 8.16 **+12.1%** (+12.1% to +12.1%) | 8.81 **+5.8%** (+5.8% to +5.8%) | 1,254,104 **-41.8%** (-41.8% to -41.8%) | 1.59 **+71.9%** (+71.9% to +71.9%) | 390 **+0.0%** (+0.0% to +0.0%) |
| bench-63b1a4f | 237,834 **-0.5%** (-0.5% to -0.5%) | 8.18 **+12.1%** (+12.1% to +12.1%) | 8.87 **+6.5%** (+6.5% to +6.5%) | 1,225,952 **-43.4%** (-43.4% to -43.4%) | 1.63 **+76.9%** (+76.9% to +76.9%) | 394 **+1.5%** (+1.5% to +1.5%) |
| bench-4b3ddca | 236,854 **-0.8%** (-0.8% to -0.8%) | 8.18 **+10.8%** (+10.8% to +10.8%) | 8.88 **+6.7%** (+6.7% to +6.7%) | 1,229,704 **-43.1%** (-43.1% to -43.1%) | 1.62 **+76.0%** (+76.0% to +76.0%) | 392 **+0.3%** (+0.3% to +0.3%) |
| bench-2faecdb | 238,708 **-0.6%** (-0.6% to -0.6%) | 8.22 **+12.6%** (+12.6% to +12.6%) | 8.85 **+5.9%** (+5.9% to +5.9%) | 1,219,418 **-43.5%** (-43.5% to -43.5%) | 1.64 **+77.4%** (+77.4% to +77.4%) | 390 **+1.0%** (+1.0% to +1.0%) |
| head | 238,928 **-0.1%** (-0.1% to -0.1%) | 8.28 **+12.8%** (+12.8% to +12.8%) | 8.88 **+6.7%** (+6.7% to +6.7%) | 1,219,832 **-43.5%** (-43.5% to -43.5%) | 1.64 **+77.6%** (+77.6% to +77.6%) | 391 **+0.8%** (+0.8% to +0.8%) |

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
bench-baseline plaintext 1.74, json 1.97, pipelined x16 1.99, fixed-rate json 0.54;
bench-798960c plaintext 1.74, json 1.97, pipelined x16 1.99, fixed-rate json 0.54;
bench-de4c63c plaintext 1.76, json 1.98, pipelined x16 1.99, fixed-rate json 0.54;
bench-6215bb9 plaintext 1.76, json 1.98, pipelined x16 1.99, fixed-rate json 0.54;
bench-6bd8934 plaintext 1.75, json 1.98, pipelined x16 1.99, fixed-rate json 0.54;
bench-ecdb01e plaintext 1.76, json 1.98, pipelined x16 1.99, fixed-rate json 0.55;
bench-08c4509 plaintext 1.75, json 1.98, pipelined x16 1.99, fixed-rate json 0.55;
bench-7a99009 plaintext 1.76, json 1.96, pipelined x16 1.99, fixed-rate json 0.54;
bench-cb4f148 plaintext 1.78, json 1.97, pipelined x16 1.99, fixed-rate json 0.54;
bench-b827873 plaintext 1.93, json 1.99, pipelined x16 1.99, fixed-rate json 0.58;
bench-63b1a4f plaintext 1.94, json 1.99, pipelined x16 1.99, fixed-rate json 0.58;
bench-4b3ddca plaintext 1.94, json 1.99, pipelined x16 1.99, fixed-rate json 0.58;
bench-2faecdb plaintext 1.96, json 1.98, pipelined x16 1.99, fixed-rate json 0.59;
head plaintext 1.98, json 1.98, pipelined x16 1.99, fixed-rate json 0.58;

Client errors and non-2xx responses, all rounds: bench-baseline 0, bench-798960c 0, bench-de4c63c 0, bench-6215bb9 0, bench-6bd8934 0, bench-ecdb01e 0, bench-08c4509 0, bench-7a99009 0, bench-cb4f148 0, bench-b827873 0, bench-63b1a4f 0, bench-4b3ddca 0, bench-2faecdb 0, head 0.

## Machines

- native-1: Intel(R) Xeon(R) Platinum 8370C CPU @ 2.80GHz, 4 cpus, kernel 7.0.0-1020-azure; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256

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
