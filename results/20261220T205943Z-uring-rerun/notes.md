# uring before and after the coroutine rework

`bench/run.sh` (as of a7648ee) on uring-jvm and uring-native, built at 67dcf9f (`before-*`) and aa4acb8 (`after`),
3 rounds x 15 s, server CPUs 0-3. The host's load average was 10-15 (other agents running).

`before-1` was disturbed: a plaintext round at 306k and pipelined rounds from 4.8M to 10.7M. `before-2` re-ran
uring-jvm alone: two pipelined rounds at 15.7-15.8M and a third at 6.4M. `after` was steady.

| | before | after |
|---|---:|---:|
| uring-jvm pipelined x16 | ~15.7M (clean rounds) | 17.4M (16.3-17.7M) |
| uring-native pipelined x16 | 5.4M | 9.0M |
| uring-native plaintext / json | 586k / 531k | 698k / 627k |
| requests per CPU s, jvm / native | 0.92M / 0.50M | 1.52M / 0.84M |

The rework did not slow the JVM build; the earlier A/B that suggested it ran 6 s rounds under the same load.
