# Coroutine overhead in the io_uring HTTP loop

## Kotlin/Native throughput

| Workload | Original req/s | Updated req/s | Kronos req/s | Original p99 | Updated p99 | Kronos p99 |
|---|---:|---:|---:|---:|---:|---:|
| Plaintext | 610,250 | 666,863 | 626,005 | 3,961 µs | 698 µs | 622 µs |
| JSON | 542,039 | 609,759 | 553,326 | 5,045 µs | 3,452 µs | 2,332 µs |
| Plaintext ×16 | 5,063,079 | 9,167,590 | 10,997,170 | — | — | — |

The updated server served 81% more pipelined requests than the original and
17% fewer than Kronos. The three-way comparison recorded no client errors or
non-2xx responses. JSON still has a larger latency tail than Kronos.

[Raw comparison](comparison.csv) · [Intermediate builds](stages.csv) · [Artifact hashes](artifacts.sha256)

These are medians from three rounds on Linux ARM64 in Docker Desktop. Each round
rotated the server order, with fresh server processes using four pinned proactors
on CPUs 0–3. The client ran on CPUs 4–15 in the same container over loopback.
After two seconds of plaintext warmup, each workload ran for four seconds with
`wrk -t12 -c256 -d4s -s bench/wrk.lua`. Pipeline depth was one or sixteen.
Pipeline latency covers the whole batch. A zero percentile from wrk is invalid
and is left as recorded in the CSV. These short runs characterize this VM.
Longer production measurements should also include fixed-rate latency.

The baseline was the working tree's packaged server before the coroutine changes,
including its earlier I/O improvements. Kotlin 2.5.0 and kotlinx.coroutines 1.11.0
were used for the updated builds. Kronos serves a preformatted plaintext response.
The uring handler formats the headers and body on each request.

## Timing entire pipelines

Two of three updated-server runs and one Kronos run reported a zero pipeline
p99. To check the tail separately, a [timed Java client](../../bench/BatchLatency.java)
on CPU 15 sent sixteen requests together and validated all sixteen responses.
The client timed the interval from the write through the last response byte.
It warmed up for 0.5 s and recorded samples for 3 s. During each probe,
`DEPTH=16 taskset -c 4-14 wrk -t11 -c256 -d5s -s bench/wrk.lua` drove
the same plaintext endpoint. Each probe samples one extra connection, so it
can reflect the load of a particular proactor. It includes client scheduling.
The [sample counts and percentiles](pipeline-latency.csv) come from independent
runs and should be compared only within this experiment.

| Server | Batch p50 | Batch p99 | Batch p99.9 |
|---|---:|---:|---:|
| Original | 332 µs | 6,009 µs | 9,275 µs |
| Updated | 265 µs | 493 µs | 1,012 µs |
| Kronos | 295 µs | 515 µs | 1,004 µs |

## Where the savings came from

The first experiment used the same setup with only the two plaintext scenarios.
Each row adds one change to the previous row.

| Build | Change | Single req/s | Pipeline 16 req/s | JVM B/req single | JVM B/req pipeline |
|---|---|---:|---:|---:|---:|
| baseline | Existing connection launch | 626,243 | 5,109,964 | 200 | 50 |
| lifecycle | Graceful drain and cancellation | 633,538 | 5,133,590 | 200 | 50 |
| handler | Inline the HTTP loop and suspend lambda | 616,599 | 7,203,441 | 160 | 10 |
| fastio | Connection coroutine and one reusable wait slot | 679,152 | 8,229,829 | 0 | 0 |
| full | Reserve and commit output once per response | 683,685 | 8,997,179 | 0 | 0 |

The original JVM cost fits 40 bytes per handler invocation plus 160 bytes per
read/flush pair. Sixteen requests sharing a pair cost 40 + 160/16 = 50 bytes
each. A fresh TCP connection still allocates a Job, state machine, buffers and
parsing state. With one request per connection the median dropped from about
2,055 to 1,725 bytes. The [JVM probe](../../bench/UringAllocations.java) counts
only the proactor thread using ThreadMXBean on Temurin 25. Each mode warms up
for one round and measures three rounds.

## Native allocation check

Separate instrumented builds ran a single proactor and a single wrk connection.
Every 4,096 handler entries the test forced a collection and read
`GC.lastGCInfo!!.sweepStatistics["heap"]!!.sweptCount`. With the first interval
discarded, representative counts were as follows.

| Native build | Single | Pipeline 16 |
|---|---:|---:|
| lifecycle | 20,554 | 5,194 |
| handler | 16,458 | 1,098 |
| fastio | 4,170 | 330 |
| final | 73 | 73 |

Inlining removed one object per request. The specialized wait removed three
more objects per batch, leaving one. ARM64 disassembly showed an unconditional
`AllocInstance` for `kotlin.Result` in the generated default-argument stub for
`wake`. Passing `Result.success(Unit)` explicitly removed that stub in the final
build. The remaining 73 objects are consistent with a fixed cost of collecting
and printing the statistics. Swept objects are a proxy for short-lived allocations,
and this test cannot prove zero allocation for every handler or runtime.
The [verification log](allocation-check.log) includes the final probe output.
Its instrumented request rates are excluded from the throughput tables.

Neither the eager receive pool mapping nor its size changed. The four default
32 MiB pools still contribute 128 MiB of idle memory. JSON construction, timeouts,
child coroutines and context changes can all allocate.
