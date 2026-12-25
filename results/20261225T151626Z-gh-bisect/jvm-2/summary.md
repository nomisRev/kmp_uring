# uring-app builds compared

The first build is the reference. Each round ran every build once, one after another, so a round gives one ratio for each other build against the reference on one machine. A change is the median of those ratios; the machines column gives each machine's median, the rounds column the range of every ratio. Values are medians of every round anywhere. CPU µs a request is the server's CPU time over a scenario divided by its responses. 

## jvm: 1 machine, 3 rounds each

| build | plaintext req/s | plaintext CPU µs | json CPU µs | pipelined req/s | pipelined CPU µs | fixed-rate p50 µs |
|---|---:|---:|---:|---:|---:|---:|
| bench-baseline | 240,764 | 5.94 | 6.00 | 2,496,774 | 0.55 | 370 |
| bench-798960c | 239,723 **-0.2%** (-0.2% to -0.2%) | 5.97 **+0.5%** (+0.5% to +0.5%) | 6.10 **-0.3%** (-0.3% to -0.3%) | 2,506,501 **-0.2%** (-0.2% to -0.2%) | 0.55 **-1.4%** (-1.4% to -1.4%) | 368 **-0.5%** (-0.5% to -0.5%) |
| bench-de4c63c | 237,882 **-1.3%** (-1.3% to -1.3%) | 6.16 **+4.6%** (+4.6% to +4.6%) | 6.10 **+1.7%** (+1.7% to +1.7%) | 2,485,879 **-0.0%** (-0.0% to -0.0%) | 0.55 **+0.8%** (+0.8% to +0.8%) | 379 **+2.4%** (+2.4% to +2.4%) |
| bench-6215bb9 | 238,660 **-0.9%** (-0.9% to -0.9%) | 6.03 **+1.6%** (+1.6% to +1.6%) | 6.16 **+2.1%** (+2.1% to +2.1%) | 2,484,438 **-0.6%** (-0.6% to -0.6%) | 0.55 **-0.1%** (-0.1% to -0.1%) | 376 **+1.6%** (+1.6% to +1.6%) |
| bench-6bd8934 | 237,477 **-1.0%** (-1.0% to -1.0%) | 6.06 **+1.8%** (+1.8% to +1.8%) | 6.22 **+2.4%** (+2.4% to +2.4%) | 2,470,829 **-1.9%** (-1.9% to -1.9%) | 0.56 **+3.9%** (+3.9% to +3.9%) | 382 **+3.2%** (+3.2% to +3.2%) |
| bench-ecdb01e | 239,741 **-0.4%** (-0.4% to -0.4%) | 6.08 **+3.0%** (+3.0% to +3.0%) | 6.07 **-0.5%** (-0.5% to -0.5%) | 2,504,918 **-0.2%** (-0.2% to -0.2%) | 0.54 **-0.2%** (-0.2% to -0.2%) | 375 **+1.1%** (+1.1% to +1.1%) |
| bench-08c4509 | 238,821 **-0.8%** (-0.8% to -0.8%) | 6.03 **+1.4%** (+1.4% to +1.4%) | 6.09 **+0.9%** (+0.9% to +0.9%) | 2,483,428 **-0.0%** (-0.0% to -0.0%) | 0.55 **-0.4%** (-0.4% to -0.4%) | 374 **+1.4%** (+1.4% to +1.4%) |
| bench-7a99009 | 237,154 **-1.9%** (-1.9% to -1.9%) | 6.10 **+0.9%** (+0.9% to +0.9%) | 6.26 **+2.2%** (+2.2% to +2.2%) | 2,454,432 **-1.8%** (-1.8% to -1.8%) | 0.54 **-0.9%** (-0.9% to -0.9%) | 385 **+4.6%** (+4.6% to +4.6%) |
| bench-cb4f148 | 237,843 **-1.7%** (-1.7% to -1.7%) | 5.95 **-0.8%** (-0.8% to -0.8%) | 6.19 **+1.0%** (+1.0% to +1.0%) | 2,468,419 **-2.0%** (-2.0% to -2.0%) | 0.54 **-0.8%** (-0.8% to -0.8%) | 381 **+3.0%** (+3.0% to +3.0%) |
| bench-b827873 | 235,361 **-2.2%** (-2.2% to -2.2%) | 6.55 **+10.4%** (+10.4% to +10.4%) | 6.53 **+8.8%** (+8.8% to +8.8%) | 2,055,609 **-17.2%** (-17.2% to -17.2%) | 0.95 **+71.0%** (+71.0% to +71.0%) | 381 **+3.0%** (+3.0% to +3.0%) |
| bench-63b1a4f | 235,679 **-2.2%** (-2.2% to -2.2%) | 6.69 **+11.8%** (+11.8% to +11.8%) | 6.68 **+11.4%** (+11.4% to +11.4%) | 2,069,785 **-16.9%** (-16.9% to -16.9%) | 0.96 **+75.2%** (+75.2% to +75.2%) | 379 **+2.4%** (+2.4% to +2.4%) |
| bench-4b3ddca | 237,363 **-1.9%** (-1.9% to -1.9%) | 6.72 **+12.8%** (+12.8% to +12.8%) | 6.79 **+12.2%** (+12.2% to +12.2%) | 2,017,125 **-19.1%** (-19.1% to -19.1%) | 0.99 **+78.4%** (+78.4% to +78.4%) | 378 **+2.2%** (+2.2% to +2.2%) |
| bench-2faecdb | 239,482 **-0.3%** (-0.3% to -0.3%) | 6.59 **+10.7%** (+10.7% to +10.7%) | 6.66 **+11.1%** (+11.1% to +11.1%) | 2,028,398 **-18.8%** (-18.8% to -18.8%) | 0.98 **+78.9%** (+78.9% to +78.9%) | 377 **+2.4%** (+2.4% to +2.4%) |
| head | 237,670 **-0.8%** (-0.8% to -0.8%) | 8.38 **+40.9%** (+40.9% to +40.9%) | 8.68 **+45.2%** (+45.2% to +45.2%) | 1,299,184 **-48.3%** (-48.3% to -48.3%) | 1.54 **+182.6%** (+182.6% to +182.6%) | 373 **+1.4%** (+1.4% to +1.4%) |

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
bench-b827873 plaintext 1.54, json 1.58, pipelined x16 1.99, fixed-rate json 0.49;
bench-63b1a4f plaintext 1.58, json 1.59, pipelined x16 1.99, fixed-rate json 0.51;
bench-4b3ddca plaintext 1.60, json 1.62, pipelined x16 1.99, fixed-rate json 0.49;
bench-2faecdb plaintext 1.58, json 1.60, pipelined x16 1.98, fixed-rate json 0.48;
head plaintext 1.99, json 1.99, pipelined x16 2.00, fixed-rate json 0.60;

Client errors and non-2xx responses, all rounds: bench-baseline 0, bench-798960c 0, bench-de4c63c 0, bench-6215bb9 0, bench-6bd8934 0, bench-ecdb01e 0, bench-08c4509 0, bench-7a99009 0, bench-cb4f148 0, bench-b827873 0, bench-63b1a4f 0, bench-4b3ddca 0, bench-2faecdb 0, head 0.

## Machines

- jvm-2: INTEL(R) XEON(R) PLATINUM 8573C, 4 cpus, kernel 7.0.0-1020-azure; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256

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
