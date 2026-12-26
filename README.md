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
`scripts/h1spec.sh` runs [h1spec](https://github.com/uNetworking/h1spec), and both servers pass its 33 tests.
`scripts/hpack-test-case.sh` decodes the blocks of [hpack-test-case](https://github.com/http2jp/hpack-test-case), as
eleven other implementations encoded them, into the fields their stories say.

`scripts/fuzz.sh` runs [Jazzer](https://github.com/CodeIntelligenceTesting/jazzer) 0.30.0 on five targets. HeadFuzz and
LineFuzz hold the head, chunk-line and field-line parsers against the RFC's grammar written as regular expressions, and
HpackFuzz holds the HPACK decoder against the JDK's, with a hook that fails a read of native memory outside the input.
Http1Fuzz and Http2Fuzz send connections, cut anywhere, to a server in the fuzzer's process: it must not fail or hang,
and over HTTP/2 must send frames the client could decode, on streams it opened, within the windows it gave, and its
native memory is checked (`-During.checkMemory=true`, see [uring](uring/README.md)). They found a chunk size above 2^60
that was taken, and a bug in the JDK's own HPACK decoder (JDK 25 and 26): when a dynamic table size update leaves the
table's ring exactly full, its tail is left past the end, and the next field added after an eviction throws
ArrayIndexOutOfBoundsException in `jdk.internal.net.http.hpack.SimpleHeaderTable$CircularBuffer`. Two blocks show it:
`400000400000` adds two empty fields of 32 octets, then `3f246500` sets the table to 67 octets and adds a third.

`scripts/soak.sh` runs rounds of load of every kind with h2load and oha: HTTP/1.1 pipelined and HTTP/2, over cleartext
and TLS, a thousand connections at once, timers, uploads of 256 KiB echoed back, and a connection or a TLS handshake per
request. Each load stops with requests in flight. Between rounds the server is left alone past its linger and sampled.
In ten rounds of 10 s a load, uring-native served 779 million requests and uring-jvm 2.0 billion, none failed, their
file descriptors at rest stayed the same, and from the second round to the last their resident memory grew by 8 MiB (to
340) and 13 MiB (to 1477, with a heap of 1 GiB). With checked memory the JVM served 408 million more in five rounds
without a violation. Most of what Native holds at rest is its receive buffers, mapped at start: 32 MiB a ring, and the
app runs eight. CI runs three rounds of 5 s.

`scripts/attack.sh` attacks a server with what costs an attacker little, while a client asks for /plaintext every 100
ms on a new connection, in cleartext and over TLS. 10,000 connections send nothing, in cleartext or over TLS, or a
request and then nothing, over HTTP/1.1 or HTTP/2, or half a frame, or a byte a second (slowloris); 5,000 leave a TLS
handshake half done; 1,000 open 100 streams at once and wait. Then 64 connections at a time for 10 s send rapid reset
(CVE-2023-44487), to handlers that answer and to handlers that wait, MadeYouReset (CVE-2025-8671), floods of PING,
SETTINGS, requests and requests the server resets, none of whose answers they read (CVE-2019-9512, 9514 and 9515), an
HTTP/1.1 pipeline they do not read, empty DATA and CONTINUATION frames (CVE-2019-9518), CONTINUATION past 64 KiB
(CVE-2024-27316) and an HPACK bomb. Each probe must be answered within a second, the server's memory must stay within
the attack's bound, and its file descriptors must be as they were. Six things were fixed for it:

- A connection kept its write buffer of 16 KiB after its response. The buffer now goes back to the ring's pool after
  each flush.
- OpenSSL's SSL object, some 44 KiB, was made at accept. It now waits for the first bytes, so a silent TLS connection
  costs 1 KiB at most.
- An HTTP/2 connection with half a frame cost 49 KiB: the carry of a split frame took the 16 KiB of the largest at
  once, and the list for discarded fields was made up front. The carry now starts at a page and grows, the list waits
  for a use, and the connection costs 4 KiB on the JVM.
- After a burst of 100 streams, an idle HTTP/2 connection kept their header lists, 1.2 MiB. It now keeps four.
- A client that sent PING or SETTINGS without reading held some 2.6 MiB of acknowledgements for the minute of the send
  timeout, then read and dropped gigabytes in the linger. The output that waits for a client is now 256 KiB at most.
  Past 10,000 control frames in it, Go's limit too, the connection ends with GOAWAY ENHANCE_YOUR_CALM and no linger.
- The reader of a flooded connection handled 16 chunks in a turn of its ring, and the probes waited for up to 2.2 s.
  It now lets the ring's others go every four chunks.

With 4 rings on 4 CPUs, the slowest probe waited 478 ms, behind 100,000 requests at once, and most under 60 ms. A
silent connection costs 2 to 3 KiB, an idle HTTP/2 one 8.6 KiB on the JVM and 16 KiB on Native, a half-done TLS
handshake 24 KiB. Kotlin/Native's heap starts small and grows once, by up to some 200 MiB, under the first attack that
makes many coroutines, so a native server's bounds take 192 MiB more. `ATTACK_ROUNDS` runs each attack that many times
on the same server: the heap grows in the first round only. uring-native answers rapid reset at a tenth of the JVM's
rate, 6 million requests against 63 million in 10 s. CI runs every attack on each server, and on the JVM's with
checked memory. There the four rings share half the runner's CPUs, one on a private repository's, with the JVM's
threads, and a probe may wait for 3 s, 5 s with checked memory.

`LongChecks`, which `LONG=1 scripts/check-uring.sh` runs, keeps connections for long with the JDK's client. One
connection each over HTTP/2 and HTTP/1.1 with TLS, and over HTTP/1.1 without, takes two bodies of 5 GiB, with a length
and without, and gives two, every byte checked, so that each count of a stream's or a connection's bytes passes 32
bits. A million requests on one HTTP/2 connection each add a field to its HPACK table and use the one the request before
added, so that the table of some 90 entries turns over 11,000 times. Then for 10 s handlers leave the ring for
`Dispatchers.Default` and come back, from four kept connections and two that make a new one for each request, while the
certificate is loaded again every 10 ms, and last the server stops amid requests: each is answered or its connection
ends, and the stop takes 11 ms. Run alone on 16 CPUs, each connection's 20 GiB took 17 s in cleartext, 24 s over TLS
and 26 s with HTTP/2 over TLS, the million requests 3 s, and some 900,000 requests went to the other dispatcher and
back beside 900 reloads: 80 s in all, 130 s with checked memory. HTTP/2's checks start a connection at stream 2^31 - 3 and go on to the last.

`scripts/interop.sh` puts real proxies and clients in front of a server. nginx 1.31, Envoy 1.38, HAProxy 3.3 and Caddy
2.11 each reach it as HTTP/1.1, as h2c (all but nginx, which proxies HTTP/1.1 alone) and over TLS with ALPN, and curl
and oha speak HTTP/1.1 and h2c to each of them. They check GET and HEAD, kept connections, uploads of 1 MiB with a
length, without one and after 100 Continue, a 413, a streamed response and its trailers, 4.5 MiB down, 50 requests at
once, and requests after the server closed an idle connection under the proxy. Go 1.26's net/http and Node 24's http,
https, http2 and fetch do much the same straight to the server. Last, SIGTERM stops the server amid a slow request on
each of the 26 paths, and each is answered. Both servers pass all 413 checks. nginx does not pass on the trailers of a
server it proxies, which the check allows. For it the app stops on SIGTERM or SIGINT, giving the requests in flight 5
s, and takes the idle timeout from `IDLE_SECONDS`.

The same port serves HTTP/2 over cleartext to clients that start with its preface (prior knowledge, RFC 9113). Each
stream's handler runs in its own coroutine on the connection's ring, and a writer coroutine sends what they write
within the flow-control windows. HPACK (RFC 7541) decodes into native memory; responses are encoded without the
dynamic table or Huffman coding. A connection takes up to 100 streams, and the handlers of reset streams count until
they end. `Server.stop()` sends GOAWAY and lets the streams already started finish. `scripts/h2spec.sh` runs
[h2spec](https://github.com/summerwind/h2spec) 2.6.0 against a server: 145 of its 146 tests pass, and in strict mode
146 of 147. The one failure, http2/3.5/2, sends an HTTP/1.1-like line instead of the preface and expects an HTTP/2
GOAWAY; this port answers it as HTTP/1.1, with 400. The script fails if any other test fails. No Upgrade from HTTP/1.1,
push or priorities.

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

A handler answers with `response.respond(status, contentType, body)`, or streams with
`response.stream(status, contentType, contentLength) { body -> ... }`: `body.write` copies into the connection's output,
which goes out on `body.flush()` and whenever 64 KiB waits, and the response ends when the block returns. Without a
length, HTTP/1.1 sends chunks (RFC 9112, 7.1), HTTP/1.0 closes the connection after the body, and HTTP/2 sends DATA as
the flow-control windows let it, the handler waiting for them, as for at most 256 KiB queued on the connection.
`respond` over HTTP/2 waits for those 256 KiB too, and HTTP/1.1 sends the responses to pipelined requests whenever 64
KiB of them waits, so that neither holds the responses to many requests at once. The `contentType` is a field value, and
one with a CR, LF or NUL throws.
`body.trailers(fields)` ends the body with trailer fields: in the last chunk over HTTP/1.1, in a HEADERS frame over
HTTP/2. HTTP/1.1 has no trailers after a body of a length, and drops them. A write past the Content-Length throws, and
the handler may go on. A handler that throws once the head went out, or writes less than its Content-Length, cuts the
response short: HTTP/1.1 closes the connection without the last chunk, HTTP/2 resets the stream with INTERNAL_ERROR.
Both take `headers`, an `HttpFields` that a handler fills and may keep for the next responses, so that they allocate
nothing: names are lowercase tokens, values have no control characters and no blank at either end, and the fields
the server writes itself (Content-Length, Content-Type, Date, Transfer-Encoding) or that only describe a connection
(Connection, Keep-Alive, Proxy-Connection, Upgrade, TE) are refused. A 204 or 304 has no content and no
Content-Length (RFC 9110, 8.6). The checks cover each of these over HTTP/1.1 and HTTP/2, HEAD and pipelining after a
streamed response.

A client cannot hold a connection by being slow. `HttpTimeouts` closes it, without a response, when a request's head has
not come whole 30 seconds after its first bytes, or after the connection opened, and when no request comes for 60
seconds after the last response. HTTP/2 counts those 60 seconds while no handler runs and no DATA waits or goes out, so
a request left open or a flow-control window kept shut does not hold the connection either, and a GOAWAY ends it. A
handler takes as long as it takes, but a body that stops coming for 60 seconds while the handler waits for it is
answered with 408. `UringConfig.sendTimeout` (60 seconds) ends a connection whose output makes no progress, as to a
client that reads nothing, which also gives back the buffers it held.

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
A client remains unimplemented.

## Running

Needs Docker with a Linux kernel that enables io_uring (Docker Desktop's does) and JDK 25 for the build. The commands
below are for arm64. On x86-64 use `linkReleaseExecutableLinuxX64` for both Native builds: `scripts/servers.sh` runs the
binaries of the machine's architecture. Docker on an arm64 Mac runs x86-64 through Rosetta, which has no io_uring, so
`.github/workflows/x86-64.yml` runs the checks with `LONG=1`, `edge.sh`, `h2spec.sh`, `h1spec.sh`,
`hpack-test-case.sh`, a short `soak.sh`, `attack.sh`, `interop.sh` and each fuzz target on GitHub's x86-64 runners: two
minutes a target after a push, 15 after one whose message says `[long fuzz]`, and as long as a manual run asks, with
each target's corpus kept from run to run.

```sh
scripts/fetch-kron.sh
./gradlew -PkotlinVersion=2.5.0 :uring-app:jvmFatJar :uring-app:linkReleaseExecutableLinuxArm64 \
    :kronos-app:jvmFatJar :kronos-app:linkReleaseExecutableLinuxArm64 :netty-app:fatJar \
    :wasm-app:compileProductionExecutableKotlinWasmWasiOptimize
docker build -t uring-bench bench
scripts/smoke.sh && scripts/edge.sh
scripts/interop.sh                                     # proxies and clients in front, both uring servers
LONG=1 scripts/check-uring.sh                          # the checks, with LongChecks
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

`bench/ab.sh` compares builds of uring-app, the JVM server or the Native one, on one machine: each round starts
every build afresh in an order that rotates, and runs the same four scenarios, each with the server's CPU time, so a
change shows as a ratio measured on one machine. `bench/ab-summary.py` combines machines: the median ratio, each
machine's, and the range of every round's. `.github/workflows/bench.yml` runs it on GitHub's x86-64 runners, three for
each server by default, two CPUs for the server and two for wrk and oha, when asked or after a push whose message says
`[bench]`; its `builds` are refs, the first the reference. Runners differ, from Intel Xeon to AMD EPYC, so their absolute rates do
not compare, but their ratios do: in [the first run](results/20261225T142216Z-gh-baseline/summary.md) the Native
runners agreed within a point. That run compared 8df8048, before TLS, HTTP/2, deadlines, bodies and the hardening
(`bench-baseline` is a branch with its tree), with the build of dea5068. Plaintext and json lost 3% on both servers; the CPU time a request rose 8-13% on Native and
40-53% on the JVM, and pipelined requests lost 33% on Native and 59% on the JVM. [A run over every commit
between](results/20261225T151626Z-gh-bisect/summary.md) put the cost on two. b827873 (HTTP/2, bodies, streamed
responses) cost both servers: 31% of pipelined requests on Native, 15% on the JVM, and some 10% more CPU time for each
plaintext request. 478067f cost only the JVM: its routes grew the app's `serve`, with `serveHttp` inlined into it, to
10,472 bytes of bytecode, past the 8,000 HotSpot compiles at all, so the request loop ran interpreted.
[Inlining only the loop](results/20261225T175522Z-gh-serve/summary.md) (a8b984b) took the JVM's CPU time a pipelined
request from 59% over the baseline to 44%. Profiles then put b827873's cost in reads of memory and arrays, copies and a
clock read per response, not in coroutines, and [07ac591 cut it](results/20261225T182650Z-gh-words/summary.md): pipelined requests
on Native went from 38% under the baseline to 9%, and their CPU time from 61% over to 4%; on the JVM from 50% over to
31%. Plaintext and json still cost Native 5-10% more CPU time, and the JVM 5%.

```sh
mkdir -p /tmp/a && cp uring-app/build/libs/uring-app-all.jar uring-app/build/bin/linuxArm64/releaseExecutable/uring-app.kexe /tmp/a
bench/ab.sh jvm before=/tmp/a after=/tmp/b                       # builds staged so, two or more
gh workflow run bench.yml -f builds="bench-baseline head" -f rounds=5
```

The containers seccomp profile is unconfined, as Docker's default refuses the io_uring system calls.

## Caveats

Docker Desktop's VM on a Mac: the VM's 16 CPUs are the host's cores, shared with macOS, and rounds vary by up to
20%. Compare servers within one run, not across runs. The load generator and the server share one machine and one
loopback. On real Linux hardware the absolute numbers differ; the ranking is what this measures.
