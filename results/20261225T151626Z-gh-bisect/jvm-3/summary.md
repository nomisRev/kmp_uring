# uring-app builds compared

The first build is the reference. Each round ran every build once, one after another, so a round gives one ratio for each other build against the reference on one machine. A change is the median of those ratios; the machines column gives each machine's median, the rounds column the range of every ratio. Values are medians of every round anywhere. CPU µs a request is the server's CPU time over a scenario divided by its responses. 

## jvm: 1 machine, 3 rounds each

| build | plaintext req/s | plaintext CPU µs | json CPU µs | pipelined req/s | pipelined CPU µs | fixed-rate p50 µs |
|---|---:|---:|---:|---:|---:|---:|
| bench-baseline | 382,430 | 3.97 | 3.98 | 3,890,456 | 0.38 | 283 |
| bench-798960c | 382,554 **-0.4%** (-0.4% to -0.4%) | 3.98 **+0.4%** (+0.4% to +0.4%) | 4.06 **+1.8%** (+1.8% to +1.8%) | 3,921,896 **+0.8%** (+0.8% to +0.8%) | 0.38 **-0.4%** (-0.4% to -0.4%) | 261 **-4.1%** (-4.1% to -4.1%) |
| bench-de4c63c | 381,669 **-0.2%** (-0.2% to -0.2%) | 4.01 **+0.5%** (+0.5% to +0.5%) | 3.97 **-0.4%** (-0.4% to -0.4%) | 3,888,865 **+0.5%** (+0.5% to +0.5%) | 0.38 **-0.3%** (-0.3% to -0.3%) | 282 **-3.8%** (-3.8% to -3.8%) |
| bench-6215bb9 | 387,253 **+1.3%** (+1.3% to +1.3%) | 3.93 **-1.7%** (-1.7% to -1.7%) | 3.96 **-0.5%** (-0.5% to -0.5%) | 3,873,073 **+0.9%** (+0.9% to +0.9%) | 0.38 **-0.6%** (-0.6% to -0.6%) | 278 **-5.1%** (-5.1% to -5.1%) |
| bench-6bd8934 | 381,524 **-1.3%** (-1.3% to -1.3%) | 4.04 **+1.8%** (+1.8% to +1.8%) | 4.06 **+2.1%** (+2.1% to +2.1%) | 3,902,461 **+0.5%** (+0.5% to +0.5%) | 0.38 **-0.2%** (-0.2% to -0.2%) | 275 **-6.0%** (-6.0% to -6.0%) |
| bench-ecdb01e | 383,421 **+0.1%** (+0.1% to +0.1%) | 3.99 **+0.5%** (+0.5% to +0.5%) | 3.97 **-1.3%** (-1.3% to -1.3%) | 3,899,036 **+0.8%** (+0.8% to +0.8%) | 0.37 **-1.0%** (-1.0% to -1.0%) | 267 **-7.1%** (-7.1% to -7.1%) |
| bench-08c4509 | 385,666 **+0.4%** (+0.4% to +0.4%) | 3.92 **-1.3%** (-1.3% to -1.3%) | 4.02 **+0.4%** (+0.4% to +0.4%) | 3,934,911 **+1.0%** (+1.0% to +1.0%) | 0.37 **-0.5%** (-0.5% to -0.5%) | 261 **-5.5%** (-5.5% to -5.5%) |
| bench-7a99009 | 385,925 **+0.6%** (+0.6% to +0.6%) | 3.99 **-0.4%** (-0.4% to -0.4%) | 4.02 **-0.6%** (-0.6% to -0.6%) | 3,934,622 **+1.2%** (+1.2% to +1.2%) | 0.37 **-0.7%** (-0.7% to -0.7%) | 256 **-10.2%** (-10.2% to -10.2%) |
| bench-cb4f148 | 386,489 **+1.2%** (+1.2% to +1.2%) | 4.00 **+0.8%** (+0.8% to +0.8%) | 4.00 **-1.0%** (-1.0% to -1.0%) | 3,995,227 **+3.4%** (+3.4% to +3.4%) | 0.37 **-4.0%** (-4.0% to -4.0%) | 267 **-5.7%** (-5.7% to -5.7%) |
| bench-b827873 | 377,772 **-1.1%** (-1.1% to -1.1%) | 4.26 **+7.2%** (+7.2% to +7.2%) | 4.38 **+10.0%** (+10.0% to +10.0%) | 3,316,533 **-14.8%** (-14.8% to -14.8%) | 0.60 **+59.0%** (+59.0% to +59.0%) | 288 **-1.7%** (-1.7% to -1.7%) |
| bench-63b1a4f | 375,541 **-2.8%** (-2.8% to -2.8%) | 4.31 **+8.5%** (+8.5% to +8.5%) | 4.47 **+12.1%** (+12.1% to +12.1%) | 3,223,714 **-16.7%** (-16.7% to -16.7%) | 0.62 **+62.4%** (+62.4% to +62.4%) | 280 **-1.1%** (-1.1% to -1.1%) |
| bench-4b3ddca | 378,393 **-0.9%** (-0.9% to -0.9%) | 4.30 **+7.9%** (+7.9% to +7.9%) | 4.40 **+10.1%** (+10.1% to +10.1%) | 3,204,326 **-17.1%** (-17.1% to -17.1%) | 0.62 **+63.3%** (+63.3% to +63.3%) | 281 **+0.7%** (+0.7% to +0.7%) |
| bench-2faecdb | 374,957 **-2.0%** (-2.0% to -2.0%) | 4.32 **+8.6%** (+8.6% to +8.6%) | 4.38 **+9.9%** (+9.9% to +9.9%) | 3,200,476 **-17.0%** (-17.0% to -17.0%) | 0.62 **+63.1%** (+63.1% to +63.1%) | 295 **+4.9%** (+4.9% to +4.9%) |
| head | 352,861 **-8.7%** (-8.7% to -8.7%) | 5.64 **+42.1%** (+42.1% to +42.1%) | 6.34 **+57.0%** (+57.0% to +57.0%) | 1,232,045 **-68.3%** (-68.3% to -68.3%) | 1.62 **+330.1%** (+330.1% to +330.1%) | 287 **+1.4%** (+1.4% to +1.4%) |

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
bench-baseline plaintext 1.53, json 1.54, pipelined x16 1.46, fixed-rate json 0.30;
bench-798960c plaintext 1.53, json 1.54, pipelined x16 1.47, fixed-rate json 0.31;
bench-de4c63c plaintext 1.53, json 1.53, pipelined x16 1.47, fixed-rate json 0.31;
bench-6215bb9 plaintext 1.52, json 1.52, pipelined x16 1.47, fixed-rate json 0.29;
bench-6bd8934 plaintext 1.54, json 1.53, pipelined x16 1.47, fixed-rate json 0.29;
bench-ecdb01e plaintext 1.53, json 1.52, pipelined x16 1.46, fixed-rate json 0.29;
bench-08c4509 plaintext 1.51, json 1.53, pipelined x16 1.46, fixed-rate json 0.29;
bench-7a99009 plaintext 1.53, json 1.53, pipelined x16 1.47, fixed-rate json 0.29;
bench-cb4f148 plaintext 1.53, json 1.54, pipelined x16 1.47, fixed-rate json 0.30;
bench-b827873 plaintext 1.61, json 1.64, pipelined x16 1.99, fixed-rate json 0.32;
bench-63b1a4f plaintext 1.61, json 1.65, pipelined x16 1.98, fixed-rate json 0.32;
bench-4b3ddca plaintext 1.61, json 1.65, pipelined x16 1.99, fixed-rate json 0.32;
bench-2faecdb plaintext 1.62, json 1.64, pipelined x16 1.98, fixed-rate json 0.33;
head plaintext 1.99, json 1.99, pipelined x16 2.00, fixed-rate json 0.45;

Client errors and non-2xx responses, all rounds: bench-baseline 0, bench-798960c 0, bench-de4c63c 0, bench-6215bb9 0, bench-6bd8934 0, bench-ecdb01e 0, bench-08c4509 0, bench-7a99009 0, bench-cb4f148 0, bench-b827873 0, bench-63b1a4f 0, bench-4b3ddca 0, bench-2faecdb 0, head 0.

## Machines

- jvm-3: Intel(R) Xeon(R) 6975P-C, 4 cpus, kernel 7.0.0-1018-aws; server cpus 0-1, threads 2; client cpus 2-3, wrk -t2 -c256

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
