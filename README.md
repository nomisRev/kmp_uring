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

- `Platform.kt` provides platform-specific syscalls, memory access and threads. The JVM uses FFM (Java 22+). Kotlin/Native uses C interop.
- `Linux.kt`: sockets, mmap and CPU affinity as system calls by number, for arm64 and x86-64.
- `Ring.kt`: the ring with `SINGLE_ISSUER | DEFER_TASKRUN | SUBMIT_ALL`, a registered ring fd, and provided-buffer
  rings.
- `Proactor.kt`: one thread per ring, and the `CoroutineDispatcher` + `Delay` of everything on it. The event loop
  runs the queued coroutines, submits and waits in one `io_uring_enter`, then resumes what completed. `delay` and
  `withTimeout` use ring timeouts (`IORING_OP_TIMEOUT`) on this dispatcher. Other threads dispatch through an eventfd.
- `Connection.kt` and `ConnectionCoroutine.kt` manage receive buffers, partial sends and one coroutine per
  connection. HTTP handlers share its Job across sequential requests.

`uring-http` parses HTTP/1.1 request heads (RFC 9112) where the kernel wrote them: a head is copied only when it spans
two receives. Responses go straight into the connection's native write buffer; Content-Length is written as digits, with
no String in between. Every response has a Date (RFC 9110, 6.6.1), formatted once a second for all rings; of the other
servers here, Netty's and Kronos's send none. An HTTP/1.1 request needs one valid Host (RFC 9112, 3.2) and a target of
one of its four forms, a later HTTP/1.x is served as HTTP/1.1, and empty lines before a request line are ignored.
`scripts/edge.sh` checks split heads, refused heads (bare LF, obs-fold, a space in a field name, no Host or two,
HTTP/2.0, a head over 8 KiB), `Connection: close`, HTTP/1.0 and 1.2, and empty lines first.

`scripts/garden.sh` runs [HTTP Garden](https://github.com/narfindustries/http-garden), which sends the same bytes to
several servers and compares what each one parsed: here uring-http, Go's net/http, hyper and nginx, with payloads aimed
at the parser, the Garden's trophies and its mutations. The four rules above came from it. What is left are refusals
the RFC allows (bare LF, obs-fold) or requires (a Host that is missing, repeated or invalid), and what one of the others
does alone. [REDbot](https://redbot.org) finds nothing on the app's responses but the caching they leave to clients.

The same port serves HTTP/2 over cleartext to clients that start with its preface (prior knowledge, RFC 9113). Each
stream's handler runs in its own coroutine on the connection's ring, and a writer coroutine sends what they write
within the flow-control windows. HPACK (RFC 7541) decodes into native memory; responses are encoded without the
dynamic table or Huffman coding. A connection takes up to 100 streams, and the handlers of reset streams count until
they end. `Server.stop()` sends GOAWAY and lets the streams already started finish. `scripts/h2spec.sh` runs
[h2spec](https://github.com/summerwind/h2spec) 2.6.0 against a server: 145 of its 146 tests pass, and in strict mode
146 of 147. The one failure sends an HTTP/1.1-like line instead of the preface and expects an HTTP/2 GOAWAY; this
port answers it as HTTP/1.1, with 400. No Upgrade from HTTP/1.1, push or priorities.

A handler reads a request's body with `request.receiveBody()`, a part at a time where it lies in the receive buffer, so
an upload of any size needs no buffer of its own, or whole into an array with `readBody(limit)`. Over HTTP/1.1 a body
comes with Content-Length or chunked (RFC 9112, 6 and 7.1), its chunk extensions and trailers read and dropped, and
`Expect: 100-continue` is answered when the handler first waits for the body, so one that answers without it spares the
client the upload. Transfer-Encoding with Content-Length, in HTTP/1.0, or without chunked once and last is refused with
400, and a coding other than chunked with 501. Each server has a limit, `serveHttp(maxRequestBody = ...)`, by default 1
MiB as nginx's: a body above it gets 413, before the handler when its length is said, else when the handler reads past
it. What a handler leaves of a body is read and dropped up to 64 KiB, so the connection serves on; more ends it after
the response. Over HTTP/2 the handler starts at the request's head, and a stream keeps what its handler has not read
yet, in chunks of 16 KiB, at most its window, which starts at 64 KiB and opens again as the handler reads. When a PING
shows that a stream sent its whole window in a round trip, and its handler then waits for more, the window doubles, as
gRPC's does, up to 16 MiB for the stream and 16 MiB of growth in all for the connection. So an upload far away is not
held to 64 KiB a round trip: 16 MiB at a round trip of 100 ms took 27 seconds, and takes 2 to 5 now, as over HTTP/1.1.
The connection's window has room for the windows of all 100 streams and for that growth, so a handler that does not read
holds back its own upload and no other. What a handler leaves is dropped while small, and a larger rest ends the stream
with RST_STREAM NO_ERROR (RFC 9113, 8.1). `scripts/edge.sh` sends bodies of 1 MiB, also chunked, with 100-continue, over
HTTP/2 and over HTTPS, and of 2 MiB.

A client cannot hold a connection by being slow. `HttpTimeouts` closes it, without a response, when a request's head has
not come whole 30 seconds after its first bytes, or after the connection opened, and when no request comes for 60
seconds after the last response. HTTP/2 counts those 60 seconds while no handler runs and no DATA goes out, so a request
left open or a flow-control window kept shut does not hold the connection either, and a GOAWAY ends it. A handler takes
as long as it takes, but a body that stops coming for 60 seconds while the handler waits for it is answered with 408.
`UringConfig.sendTimeout` (60 seconds) ends a connection whose output makes no progress, as to a client that reads
nothing, which also gives back the buffers it held.

With `TLS_CERT` and `TLS_KEY`, PEM files, the app serves HTTPS on a second port, `TLS_PORT` (8443): HTTP/2 or HTTP/1.1
as ALPN agrees, with the same handler. TLS is the system's OpenSSL 3 (`libssl.so.3`), loaded when a server with
`UringConfig.tls` starts: through FFM on the JVM, dlopen on Native, so neither build links it. Records are encrypted and
decrypted in memory, between the ring's buffers and the handler's, and the server takes TLS 1.3 and 1.2 with ECDHE and
AEAD ciphers only, session tickets, and no renegotiation. Keys are exchanged over X25519, P-256 or P-384, and the
post-quantum X25519MLKEM768 with OpenSSL 3.5: a client cannot pick ffdhe8192, which costs the server 170 times as much
as X25519. Use an ECDSA P-256 certificate: a full handshake signs once, and `openssl speed` in the image signs 30 times
as fast with P-256 as with RSA-2048. h2spec passes all 146 tests over TLS (`scripts/h2spec.sh` runs both), and
`scripts/edge.sh` checks ALPN, resumption, the refused versions, ciphers, groups and renegotiation, and load over HTTPS.
[testssl.sh](https://testssl.sh) 3.2 finds no vulnerability, and only the self-signed certificate of the run caps its
grade. `Server.reloadCertificate()` loads a renewed certificate from the same files without a restart: new handshakes
use it, and connections made before keep theirs. Not done: kernel TLS (Docker Desktop's kernel is built without it),
client certificates, SNI with several certificates, and OCSP stapling. A handshake that has not ended after
`TlsConfig.handshakeTimeout` (10 seconds) closes the connection.

`Server.stop()` drains the active HTTP handlers, cancels the ones left after its grace period, and waits for their
cleanup. `Server.join()` only waits. Call both outside the proactors. See the
[core lifecycle and performance notes](uring/README.md) for TCP handlers and cancelled sends.
Chunked responses and a client remain unimplemented.

## Running

Needs Docker with a Linux kernel that enables io_uring (Docker Desktop's does) and JDK 25 for the build. The commands
below are for arm64. On x86-64 use `linkReleaseExecutableLinuxX64` for both Native builds: `scripts/servers.sh` runs the
binaries of the machine's architecture. Docker on an arm64 Mac runs x86-64 through Rosetta, which has no io_uring, so
`.github/workflows/x86-64.yml` runs the checks, `edge.sh` and `h2spec.sh` on GitHub's x86-64 runners.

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
