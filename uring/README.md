# Coroutine io_uring core

One proactor owns one OS thread, listener, ring, receive pool and coroutine dispatcher.
Use Linux on little-endian x86-64 or AArch64 with io_uring enabled, multishot receive,
provided buffer rings, SINGLE_ISSUER and DEFER_TASKRUN. The kernel and container policy
must allow setup, registration and enter. The library has no epoll fallback.

## Packaging

Build with JDK 25; the JVM library runs on Java 22 and later.

```sh
./gradlew -PkotlinVersion=2.5.0 :uring:jvmJar :uring-app:jvmFatJar
```

| Runtime | System calls | Memory |
| --- | --- | --- |
| Java 22+ | [Final FFM API](https://openjdk.org/jeps/454) downcall to libc | MemorySegment and aligned VarHandles |
| Kotlin/Native | C interop | Kotlin pointer loads and stores, C atomics for shared indices |

Grant native access, e.g. `--enable-native-access=ALL-UNNAMED` on the classpath. The benchmark
fat JAR sets the equivalent manifest attribute.

## Ownership and cancellation

* Use the connection only during its handler, on its proactor. Keep one reader and
  one writer. Return to the proactor after doing blocking work on another dispatcher.
  Long-running CPU work on the proactor delays all connections and timers there.
  A ring holds 65536 timers (`delay`, `withTimeout`) at once. Past that, and off the ring's thread,
  kotlinx.coroutines' own timer takes them, and they resume on the proactor all the same.
  Connections take none.
* A received address expires at `release()`. A write reservation lasts until the
  next write operation. Commit at most the reserved length. Raw addresses are unsafe,
  and are checked only with checked memory (below).
* Cancelled reads can be retried. Queued bytes are delivered before EOF or a receive
  failure. A successful [multishot CQE](https://man7.org/linux/man-pages/man3/io_uring_prep_recv_multishot.3.html)
  without MORE requires another receive. Buffer exhaustion waits for recycled buffers.
  A connection holds at most `recvBuffersPerConnection` of them: its receive pauses there,
  and resumes once the handler has released half. What the kernel receives for it before the
  pause takes effect is copied out, so its buffers go back to the pool at once. Each copy has
  memory of its own, which stays where it is until `release()` frees it.
* Cancelling a flush aborts the connection. A prefix might have reached the peer.
  The output mapping and descriptor stay owned until the terminal send and receive
  completions arrive. Retry a partial send only while its writer is active. Once a flush
  has gone out, the write buffer goes back to the ring's pool, so a connection that waits
  holds none of its own.
* `Server.start()` returns when the server listens, with `Server.port` as the port it got
  (`port = 0` asks for any free one, the same for all rings). It throws when a ring cannot
  be set up, or when the port stays taken for a second. The kernel closes the listener of a
  killed process a little late, so a restart has to wait for it.
* `Server.stop(gracePeriod, timeout)` is the graceful stop: it lets the handlers finish, cancels
  the ones left after `gracePeriod`, then waits for them to end. `timeout` bounds the
  whole of it, and `stop` returns false when a handler still runs by then. Leave some time
  between the two for cancelled handlers to end in. It suspends; call it outside the server's own handlers.
* A handler that returns after sending output shuts only our side of the connection. Input is
  dropped until the peer closes, for about two seconds, since closing at once can reset the
  connection and cut off output the peer has not read (RFC 9112, 9.6). So does one that ends after
  a wait for input, as at a stop or a timeout, while the peer has not acknowledged all of its
  output. A stop waits for this within its grace period, and cancels it after that.
* A handler that ends with a `PeerGoneException` (reset, broken pipe) is not reported.
* `setInputDeadline(after)` ends a wait for input that takes too long: `receive` returns false
  from then on, as at the end of input, and `inputExpired` says why. Output still goes out. A
  send that makes no progress for `UringConfig.sendTimeout` (60 seconds), as to a peer that
  reads nothing, shuts the connection down, and its flush throws a `PeerGoneException`. One
  timeout per ring checks these four times a second, and so the ends of handshakes and lingers:
  a deadline is a field to write, with no timer of its own, and passes up to a quarter of a
  second late.
* During the grace period nothing is accepted and existing handlers finish. HTTP stops
  waiting for requests and closes idle keep-alive connections. The next response says
  `Connection: close` and no request is taken after it (RFC 9112, 9.6); one that arrived
  behind a response without it is still answered. TCP protocols can use
  `receive(stopOnShutdown = true)` at their request boundary: it delivers what has
  arrived, then returns false. A plain `receive()`
  holds the server up until the grace period is over.
* Cancelling the coroutine that is in `stop` ends the grace period at once, and so does a
  second `stop(Duration.ZERO)`. Handlers are cancelled cooperatively.
  Use `withContext(NonCancellable)` for suspending cleanup
  in a cancelled handler's `finally` block.
* `Server.join()` only waits: it is how an app learns that a ring failed. It and `stop` suspend until
  handlers, attached children, and ring cleanup finish. Detached work is outside
  this guarantee. A fatal ring error is reported by both and may prevent cleanup.
  Mappings still in use by the kernel are then retained until process exit.
* A proactor does not wait for detached coroutines, not even for one that always has work
  queued. Once it has stopped, they are cancelled at their next dispatch, as with a closed
  executor of kotlinx.coroutines, and end on `Dispatchers.Default`, one at a time. Their
  `finally` blocks run, but a suspension in them is cancelled, `NonCancellable` or not.

## TLS

With `UringConfig.tls`, every connection of the server is TLS: its handler starts after the
handshake and reads and writes plaintext, and `applicationProtocol` says what ALPN agreed on.
Serve cleartext with a second server on another port. OpenSSL 3 is loaded at the first such
start, by name (`TlsConfig.library`, `libssl.so.3`), and one process uses one library. A
start throws when the library, the certificate chain or the key does not load. Each
connection has an SSL object and two memory BIOs, made when its first bytes arrive: OpenSSL's
some 40 KiB are not spent on a connection that sends nothing. What the ring receives goes into OpenSSL,
plaintext comes out into a pool buffer, and records go out from a buffer of their own, so
TLS needs no system call of its own. What OpenSSL writes on a read, as an alert, is sent even
when the handler writes nothing, and when the read failed and ended the handler: the connection
ends once it is out. A handler that returns sends close_notify. The server takes
TLS 1.2 and 1.3 with ECDHE and AEAD ciphers, without renegotiation or compression, exchanges
keys over X25519, P-256 or P-384 (and X25519MLKEM768 where OpenSSL has it), and resumes
sessions with tickets. A peer that breaks the protocol throws `TlsException`, a
`PeerGoneException`, which is not reported. A connection whose handshake has not ended after
`TlsConfig.handshakeTimeout` (10 seconds) is closed without a word: the handler never starts.
`Server.reloadCertificate()` loads the chain and key again from the same files, as after a renewal,
and returns once every ring makes its new handshakes with them, also on connections accepted
before that had sent nothing yet. Connections made before keep theirs, files that do not load leave the server with what it had, and sessions from before do not
resume: the new context has ticket keys of its own.

## Running suspend handlers

For a sequential `suspend () -> A`, call `block()` directly. It shares the caller's
Job and dispatcher. To give work an independent cancellation handle and return its
result, use `scope.async(start = CoroutineStart.UNDISPATCHED) { block() }` on the
owner thread. Use `await()` for the value or failure. Use `join()` to wait only.
A `SupervisorJob()` at the scope root is a `CompletableJob`. Stop admitting work
before calling `complete()` or `cancel()` on that root, then suspend in `root.join()`.
An ordinary Job installed in a hand-built continuation has no knowledge of the
body. Cancelling it can complete the Job while the body's cleanup is still queued.

Each proactor owns one supervisor. Each accepted connection starts a single
`AbstractCoroutine<Unit>` child with the connection as receiver. The child is
both the Job in the handler context and the completion passed to the handler.
Its completion callbacks release the connection after attached children finish.
This uses `InternalCoroutinesApi` and should be retested on kotlinx.coroutines upgrades.
Keeping the child separate lets `TcpConnection` expose a concrete socket API without
inheriting coroutine internals. The cost is one object per accepted connection,
shared by all keep-alive requests.

`serveHttp` inlines the handler into the connection state machine. In the exact
connection context, the sequential body can wait on only one operation at a time.
The owner stores the intercepted continuation in one slot. I/O completion and
cancellation compete to consume that slot on the owner thread. Resumption always
queues through the dispatcher, and the Job is checked before parking and again
after dispatch. Timeouts, child jobs, and changed contexts use
`suspendCancellableCoroutine` for their own cancellation and cleanup. Recompile
clients when updating the inline I/O methods.

## Performance review and verification

Cross-thread producers push onto a stack, which the owner reverses in linear
time. CQ head and provided-buffer tail publication are batched.
If a full SQ cannot advance, a FIFO holds additional SQEs until the kernel has consumed
earlier entries. Generation tags protect recycled connection and timer slots.

From the repository root, with Docker and the benchmark image available, run

```sh
scripts/check-uring.sh
EDGE="uring-native uring-jvm" scripts/edge.sh
H2SPEC="uring-native uring-jvm" scripts/h2spec.sh  # extra arguments go to h2spec, -S for strict
GARDEN=../http-garden scripts/garden.sh       # or: fuzz -n 1000 --rng-seed 1
scripts/uring-allocations.sh                  # optional argument is an older app fat JAR
SERVERS_TO_RUN="uring-jvm uring-native" bench/run.sh
```

The checks boot the packaged code on Java 22 and 25; `.github/workflows/x86-64.yml` runs them,
`edge.sh` and `h2spec.sh` on x86-64 too. They run with checked memory as well, and so do the
fuzzers that connect to a server (`scripts/fuzz.sh`). They cover CQ pressure, overlapping copies, bind
failure, timeout cancellation, a stalled send, two receive buffers, dispatcher handoff,
cancellation after a queued resume, graceful drain, escalation to cancellation, suspending
finalizers, restart, `start` on a taken port, `stop` with its grace period and timeout, clients
that reset, and detached work on a proactor that stops or has failed. They also cover a
connection whose handler does not read, one that holds chunks copied out of the pool while more
come, two servers that start at once on one port, output not yet acknowledged when a handler
ends after a wait, large output on a kept connection, input deadlines, a send that stalls for
longer than its timeout and a slow one that does not, an accept that fails while all timers are
taken, and `withTimeout` and `delay` then, a task of the application that throws, and a handler
that stops another server. HTTP checks cover the Date of responses, what HTTP Garden found
(Host, the forms of a target, later versions, empty lines before a request), heads split across
receives or larger than the limit in one, how connections end, request bodies (Content-Length
and chunked split at every byte, the framings refused, the limit, 100-continue, what a handler
leaves, and 96 MiB on one connection), pipelined requests whose large responses add up, a
Content-Type that would add a field, and the timeouts: for a client that sends nothing, a head
that trickles in, half a preface, a connection left idle, a slow handler and a body that stops.
HTTP/2 checks cover the HPACK examples of RFC 7541, streams that run at once, a response that
waits for the flow-control windows, a handler that fails or whose stream is reset, handlers
that outlive their reset, request bodies (padded, past the windows, above the limit, left by
the handler, or sent past a stream's window), a handler that does not read, which holds back no
other stream, windows that grow while a handler reads, within their limits, and not for a
client that does not answer PING, more responses at once than the output holds, a body that
ends after its response, frames for a stream the server reset, a second GOAWAY, frames split
byte by byte, HEAD, stopping with GOAWAY, and the GOAWAY of an idle connection, also with a
request left open, a body that stops or a window kept shut, and none while a slow handler runs,
windows open slowly or a client reads a large body slowly. TLS checks, with the JDK as the
client and the image's OpenSSL in the server (3.0 with Java 22, 3.5 with 25), cover ALPN and
its refusal, the groups of key exchange, a megabyte both ways, records split every 7 bytes,
close_notify, key updates, the alert that refuses a renegotiation while the handler waits for
input, the fatal alert for a record that does not decrypt, 100 handshakes at once, cleartext
sent to the TLS port, the handshake timeout for a silent client and for a partial ClientHello,
a handshake and a linger while all of the ring's timers are taken, a certificate reloaded on
two rings, also from a handler and from files that do not load, a stop during a handshake, and
what `start` says about a missing library, chain or matching key. HTTPS checks run the JDK's
HTTP client over HTTP/2 and HTTP/1.1: many streams, large bodies, uploads with a length and
without, at once and above the limit, HEAD and a graceful stop.

With `-During.checkMemory=true` the JVM checks native memory (`MemoryCheck`). Each read, write
and copy, and each range handed to the kernel or OpenSSL, must lie within memory the code has:
an allocation until its free, a receive buffer from the completion that fills it until its
recycle, and only for the bytes received, and memory OpenSSL lends while the code reads it.
Allocations lie between guards that nothing maps, freed ones keep their addresses for a
while without their pages, and the pools free what they are given back, so that an access past
an end, or after a release or a free, finds no memory. What a send reads may be neither written
nor freed until it completes. A violation prints what it found, with the stack, and halts the
process with status 66, as nothing could catch it then. `scripts/check-uring.sh` runs each
suite this way on Java 25, and `MemoryCheckProbe` makes each misuse once, to see it caught.
Native code is the same common code and is not checked: Kotlin/Native has no such hook.

On Linux ARM64 with Temurin 25, the plaintext probe measured approximately 376
bytes per request at the original revision (67dcf9f), 200 before the coroutine
changes and 0.00 after warmup on a persistent connection; since responses have a Date,
0.01 to 0.03 one request at a time, from formatting it once a second. The probe checks one
request at a time, batches of 16, and reconnecting for each request. It excludes
native memory, client allocations and other threads. See the [allocation and
throughput comparison](../results/20261220T201505Z-uring-coroutines/summary.md) for the Native
measurements and limitations. Handlers that do not read can still take all of a ring's provided
buffers, `recvBuffers / recvBuffersPerConnection` connections of them, and the application must
bound its own staged output and concurrency. A new connection allocates about 2030 bytes on the
JVM: 1980 before streamed responses, 1744 before TLS.
