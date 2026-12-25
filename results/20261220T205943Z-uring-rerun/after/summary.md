### plaintext

| Server | req/s (median) | range | p50 ms | p99 ms | p99.9 ms | errors | non-2xx |
|---|---:|---:|---:|---:|---:|---:|---:|
| uring-jvm | 793,521 | 776,659–826,868 | 0.29 | 0.69 | 1.36 | 0 | 0 |
| uring-native | 697,580 | 693,102–700,946 | 0.35 | 0.65 | 0.84 | 0 | 0 |

### json

| Server | req/s (median) | range | p50 ms | p99 ms | p99.9 ms | errors | non-2xx |
|---|---:|---:|---:|---:|---:|---:|---:|
| uring-jvm | 789,192 | 756,781–791,881 | 0.29 | 0.68 | 1.21 | 0 | 0 |
| uring-native | 627,210 | 580,760–645,167 | 0.39 | 3.14 | 5.73 | 0 | 0 |

### plaintext-pipelined-16

| Server | req/s (median) | range | p50 ms | p99 ms | p99.9 ms | errors | non-2xx |
|---|---:|---:|---:|---:|---:|---:|---:|
| uring-jvm | 17,359,895 | 16,344,696–17,682,802 | 0.11 | 0.50 | 1.22 | 0 | 0 |
| uring-native | 9,030,721 | 8,964,948–9,200,979 | 0.23 | 0.75 | 1.48 | 0 | 0 |

### fixed-rate-json

| Server | req/s (median) | range | p50 ms | p99 ms | p99.9 ms | errors | non-2xx |
|---|---:|---:|---:|---:|---:|---:|---:|
| uring-jvm | 59,990 | 59,987–59,993 | 0.54 | 2.20 | 7.71 | 0 | 0 |
| uring-native | 59,988 | 59,987–59,989 | 0.56 | 2.06 | 4.81 | 0 | 0 |

### Resources

| Server | startup ms | idle RSS MiB | peak RSS MiB | CPU s | requests | requests per CPU s |
|---|---:|---:|---:|---:|---:|---:|
| uring-jvm | 178 | 205 | 376 | 560 | 850,078,455 | 1,516,914 |
| uring-native | 71 | 144 | 167 | 566 | 472,911,555 | 835,533 |
