### plaintext

| Server | req/s (median) | range | p50 ms | p99 ms | p99.9 ms | errors | non-2xx |
|---|---:|---:|---:|---:|---:|---:|---:|
| uring-jvm | 753,095 | 742,196–796,083 | 0.31 | 0.74 | 1.59 | 69 | 0 |

### json

| Server | req/s (median) | range | p50 ms | p99 ms | p99.9 ms | errors | non-2xx |
|---|---:|---:|---:|---:|---:|---:|---:|
| uring-jvm | 738,793 | 719,668–806,168 | 0.33 | 0.66 | 1.31 | 0 | 0 |

### plaintext-pipelined-16

| Server | req/s (median) | range | p50 ms | p99 ms | p99.9 ms | errors | non-2xx |
|---|---:|---:|---:|---:|---:|---:|---:|
| uring-jvm | 15,655,393 | 6,447,915–15,766,219 | 0.13 | 0.65 | 1.79 | 246 | 0 |

### fixed-rate-json

| Server | req/s (median) | range | p50 ms | p99 ms | p99.9 ms | errors | non-2xx |
|---|---:|---:|---:|---:|---:|---:|---:|
| uring-jvm | 59,990 | 59,988–59,990 | 0.53 | 2.22 | 6.29 | 0 | 0 |

### Resources

| Server | startup ms | idle RSS MiB | peak RSS MiB | CPU s | requests | requests per CPU s |
|---|---:|---:|---:|---:|---:|---:|
| uring-jvm | 193 | 207 | 371 | 527 | 643,112,591 | 1,220,096 |
