# uring-bench

Which server is fastest for typed-http on Linux: io_uring from Kotlin/Native, io_uring from the JVM through Panama,
Netty, or Kotlin/Wasm on WASI? And is a core of our own on raw io_uring worth it?

## Servers

Every server answers the same workload with identical bytes (`scripts/smoke.sh` checks them):

| Request | Response |
|---|---|
| `GET /plaintext` | 200 `text/plain` `Hello, World!` |
| `GET /users/42` | 200 `application/json` `{"id":42,"name":"Ada"}`, built per request |
| `GET /users/<other>` and anything else | 404, empty |

Keep-alive, and pipelined requests answered with one send per read.

| Name | What | Threads | I/O |
|---|---|---|---|
| `uring-native` | `uring` + `uring-http`, Kotlin/Native | 4 rings | io_uring |
| `uring-jvm` | the same source on JDK 25, FFM | 4 rings | io_uring |
| `kronos-native` | [Kronos](https://github.com/MDA2AV/kron) + Glyph11, Kotlin/Native | 4 rings | io_uring |
| `kronos-jvm` | the same source on JDK 25, FFM | 4 rings | io_uring |
| `netty-epoll` | Netty 4.2, `HttpServerCodec` | 4 event loops | epoll (JNI) |
| `netty-io_uring` | Netty 4.2, its io_uring transport | 4 event loops | io_uring (JNI) |
| `wasm-wasi` | Kotlin/Wasm + Glyph11 on WASI preview 1 sockets, wasmtime 45 | 1 | wasmtime's poller |

The [seven-server comparison](results/20261220T194059Z/summary.md) predates the coroutine optimizations.
Its first Netty io_uring pipeline round recorded zero p99 and p99.9, so the historical pipeline tail
latencies for that server are unreliable. The original runner also recorded zero fixed-rate client
errors unconditionally.
The [follow-up measurements](results/20261220T201505Z-uring-coroutines/summary.md) isolate handler
inlining, I/O suspension and response writes, and include a separate pipeline latency probe.

## What the WASI benchmark measures

The [Wasm server](wasm-app/src/wasmWasiMain/kotlin/bench/Main.kt) runs one event loop. Wasmtime
opens the listener and supplies it as file descriptor 3. Kotlin calls WASI Preview 1 socket functions
and `poll_oneoff` and copies data between linear memory and Kotlin arrays. The other servers use four
threads by default. This comparison therefore measures entire server implementations.

The [benchmark image](bench/Dockerfile) pins Wasmtime 45.0.0 because the launch command needs
`-S preview2=n` and `-S tcplisten`. [Wasmtime 47 removed the legacy WASI implementation](https://github.com/bytecodealliance/wasmtime/releases/tag/v47.0.0).
For this experiment, use `SMOKE=wasm-wasi scripts/smoke.sh` after building the image and module.
Deploying a handler with [`wasmtime serve`](https://docs.wasmtime.dev/cli-options.html) would require
a separate `wasi:http/proxy` component that lets the host handle HTTP.

## Our own core: `uring`

A KMP module (JVM, linuxX64, linuxArm64) using raw io_uring without liburing.

- `Platform.kt` provides platform-specific syscalls, memory access and threads. The JVM uses JNI and Unsafe on
  Java 17–21 and FFM on Java 22+. Kotlin/Native uses C interop.
- `Linux.kt`: sockets, mmap and CPU affinity as system calls by number, for arm64 and x86-64.
- `Ring.kt`: the ring with `SINGLE_ISSUER | DEFER_TASKRUN | SUBMIT_ALL`, a registered ring fd, and provided-buffer
  rings.
- `Proactor.kt`: one thread per ring, and the `CoroutineDispatcher` + `Delay` of everything on it. The event loop
  runs the queued coroutines, submits and waits in one `io_uring_enter`, then resumes what completed. `delay` and
  `withTimeout` use ring timeouts (`IORING_OP_TIMEOUT`) on this dispatcher. Other threads dispatch through an eventfd.
- `Connection.kt` and `ConnectionCoroutine.kt` manage receive buffers, partial sends and one coroutine per
  connection. HTTP handlers share its Job across sequential requests.

`uring-http` parses HTTP/1.1 request heads (RFC 9112) where the kernel wrote them: a head is copied only when it
spans two receives. Responses go straight into the connection's native write buffer; Content-Length is written as
digits, with no String in between. `scripts/edge.sh` checks split heads, refused heads (bare LF, obs-fold, a space in
a field name, HTTP/2.0, a head over 8 KiB), `Connection: close` and HTTP/1.0.

Use `Server.complete()` to drain active HTTP handlers or `Server.cancel()` to request cancellation.
Call `join()` outside the proactors to wait for finalizers and I/O cleanup. See the
[core lifecycle and performance notes](uring/README.md) for TCP handlers and cancelled sends.
Request bodies (refused with 400), chunked responses, TLS and a client remain unimplemented.

## Running

Needs Docker with a Linux kernel that enables io_uring (Docker Desktop's does), JDK 25 for the build, and an arm64
Docker engine. On x86-64 change `linuxArm64` to `linuxX64` in `scripts/servers.sh` and use
`linkReleaseExecutableLinuxX64` for both Native builds below.

```sh
scripts/fetch-kron.sh
./gradlew -PkotlinVersion=2.5.0 :uring-app:jvmFatJar :uring-app:linkReleaseExecutableLinuxArm64 \
    :kronos-app:jvmFatJar :kronos-app:linkReleaseExecutableLinuxArm64 :netty-app:fatJar \
    :wasm-app:compileProductionExecutableKotlinWasmWasiOptimize
docker build -t uring-bench bench
scripts/smoke.sh && scripts/edge.sh
bench/run.sh                                           # every server, results/<UTC time>/
SERVERS_TO_RUN="uring-native kronos-native" ROUNDS=1 bench/run.sh
```

`bench/run.sh` pins the server to CPUs 0-3 (`SERVER_CPUS`) and wrk and oha to 4-15 (`CLIENT_CPUS`). The containers
share the server's loopback. Per server: startup time and idle RSS, a warm-up, then `ROUNDS` rounds of four scenarios:

- `plaintext` and `json`: wrk, 12 threads, 256 connections, as fast as the server goes.
- `plaintext-pipelined-16`: the same with 16 requests written at once per connection.
- `fixed-rate-json` uses oha with 64 connections and latency correction. The default 60,000 requests/s
  exceeds the Wasm server's measured capacity. Set `RATE` below the slowest server's throughput to
  compare latency below saturation.

The runner reads peak RSS and CPU time from `/proc` and counts completed responses from both clients.
At the deadline oha finishes outstanding requests. Each server's `*-oha.jsonl` records client errors
and status counts per round. `results/<time>/summary.md` has the medians.
If wrk reports zero for a percentile in any round, the summary omits that percentile. The raw CSV retains
the reported values. Pipeline latency covers a whole batch of 16 responses.

The containers seccomp profile is unconfined, as Docker's default refuses the io_uring system calls.

## Caveats

Docker Desktop's VM on a Mac: the VM's 16 CPUs are the host's cores, shared with macOS, and rounds vary by up to
20%. Compare servers within one run, not across runs. The load generator and the server share one machine and one
loopback. On real Linux hardware the absolute numbers differ; the ranking is what this measures.
