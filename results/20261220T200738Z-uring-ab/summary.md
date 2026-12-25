# io_uring JVM comparison

Rates and latency percentiles are medians of three rounds. Ranges show the slowest and fastest rounds.
The baseline is the original Panama app. The updated JAR runs on the same JDK with default Panama or forced JNI.
The fixed-rate JSON client targets 60,000 requests/s with latency correction. Pipeline latency covers a batch of 16 requests.

| Workload | Version | req/s | req/s range | Δ req/s | p50 µs | p99 µs | Δ p99 | p99.9 µs | errors | non-2xx |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| plaintext | before | 728,008 | 696,119–738,993 | — | 341 | 632 | — | 904 | 244 | 0 |
| plaintext | panama | 717,722 | 382,546–750,375 | -1.4% | 338 | 732 | +15.8% | 1,451 | 181 | 0 |
| plaintext | jni | 699,335 | 558,260–745,041 | -3.9% | 355 | 687 | +8.7% | 1,815 | 57 | 0 |
| json | before | 701,661 | 684,577–726,863 | — | 342 | 658 | — | 911 | 0 | 0 |
| json | panama | 698,358 | 511,406–701,078 | -0.5% | 359 | 672 | +2.1% | 1,148 | 0 | 0 |
| json | jni | 714,580 | 689,771–725,904 | +1.8% | 350 | 679 | +3.2% | 1,108 | 0 | 0 |
| pipeline16 | before | 16,214,758 | 12,432,713–16,601,893 | — | 123 | 450 | — | 1,157 | 0 | 0 |
| pipeline16 | panama | 14,424,199 | 3,352,285–14,917,914 | -11.0% | 141 | 482 | +7.1% | 1,387 | 0 | 0 |
| pipeline16 | jni | 11,405,668 | 11,306,247–12,547,150 | -29.7% | 181 | 961 | +113.6% | 2,133 | 0 | 0 |
| fixed-json | before | 59,984 | 59,978–59,990 | — | 302 | 1,166 | — | 7,422 | 0 | 0 |
| fixed-json | panama | 59,982 | 59,966–59,982 | — | 287 | 1,479 | +26.8% | 7,237 | 0 | 0 |
| fixed-json | jni | 59,972 | 59,880–59,973 | — | 281 | 1,722 | +47.7% | 7,632 | 0 | 0 |

Errors and non-2xx counts are totals across all three rounds. See [measurements](results.csv) and [environment](environment.txt).

## Interpretation

The updated Panama build showed similar median plaintext and JSON throughput. Both updated backends had lower pipelined throughput and higher fixed-rate p99. All nine fixed-rate runs returned 360,000 HTTP 200 responses each. The plaintext throughput runs had client errors on all three builds.

These are short, shared-host measurements. Host load spiked during the second round, when Panama throughput fell sharply. No rounds were excluded. The frozen JARs predate the later ConnectionCoroutine edits. The [server logs](diagnostics.log) count resets across warm-up and measurement together. The original implementation treated receive errors as EOF, so its silent logs cannot establish a lower reset rate.
