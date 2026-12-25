### plaintext

| Server | req/s (median) | range | p50 ms | p99 ms | p99.9 ms | errors | non-2xx |
|---|---:|---:|---:|---:|---:|---:|---:|
| uring-jvm | 611,724 | 306,636–781,012 | 0.36 | 2.66 | 6.41 | 0 | 0 |
| uring-native | 586,031 | 573,438–597,019 | 0.42 | 4.78 | 7.48 | 0 | 0 |

### json

| Server | req/s (median) | range | p50 ms | p99 ms | p99.9 ms | errors | non-2xx |
|---|---:|---:|---:|---:|---:|---:|---:|
| uring-jvm | 558,463 | 525,922–722,711 | 0.40 | 3.98 | 9.63 | 0 | 0 |
| uring-native | 530,617 | 488,002–541,754 | 0.43 | 5.11 | 7.49 | 0 | 0 |

### plaintext-pipelined-16

| Server | req/s (median) | range | p50 ms | p99 ms | p99.9 ms | errors | non-2xx |
|---|---:|---:|---:|---:|---:|---:|---:|
| uring-jvm | 7,763,428 | 4,819,430–10,706,461 | 0.28 | 2.50 | 5.47 | 93 | 0 |
| uring-native | 5,428,737 | 3,559,086–5,509,581 | 0.43 | 8.42 | 9.58 | 0 | 0 |

### fixed-rate-json

| Server | req/s (median) | range | p50 ms | p99 ms | p99.9 ms | errors | non-2xx |
|---|---:|---:|---:|---:|---:|---:|---:|
| uring-jvm | 59,990 | 59,987–59,991 | 0.52 | 5.35 | 16.46 | 0 | 0 |
| uring-native | 59,988 | 59,988–59,993 | 0.53 | 2.73 | 8.40 | 0 | 0 |

### Resources

| Server | startup ms | idle RSS MiB | peak RSS MiB | CPU s | requests | requests per CPU s |
|---|---:|---:|---:|---:|---:|---:|
| uring-jvm | 184 | 205 | 371 | 444 | 407,240,574 | 918,036 |
| uring-native | 192 | 143 | 162 | 539 | 270,779,473 | 502,001 |
