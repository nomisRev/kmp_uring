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
* A received address expires at `release()`. A write reservation lasts until the
  next write operation. Commit at most the reserved length. Raw addresses are unsafe
  and cannot be checked after they escape.
* Cancelled reads can be retried. Queued bytes are delivered before EOF or a receive
  failure. A successful [multishot CQE](https://man7.org/linux/man-pages/man3/io_uring_prep_recv_multishot.3.html)
  without MORE requires another receive. Buffer exhaustion waits for recycled buffers.
* Cancelling a flush aborts the connection. A prefix might have reached the peer.
  The output mapping and descriptor stay owned until the terminal send and receive
  completions arrive. Retry a partial send only while its writer is active.
* `Server.stop(gracePeriod, timeout)` is the graceful stop: `complete()`, then `cancel()` for
  the handlers left after `gracePeriod`, then a wait for them to end. `timeout` bounds the
  whole of it, and `stop` returns false when a handler still runs by then. It suspends;
  call it outside the handlers.
* `Server.complete()` stops accepting and lets existing handlers finish. HTTP stops
  waiting for requests and closes idle keep-alive connections. The next response says
  `Connection: close` and no request is taken after it (RFC 9112, 9.6); one that arrived
  behind a response without it is still answered. TCP protocols can use
  `receive(stopOnShutdown = true)` at their request boundary: it delivers what has
  arrived, then returns false. A plain `receive()`
  can keep the server open indefinitely.
* `Server.cancel()` requests cooperative cancellation, including during a drain.
  Use `withContext(NonCancellable)` for suspending cleanup
  in a cancelled handler's `finally` block.
* After either operation call `Server.stop()` or the blocking `Server.join()`. They wait until
  handlers, attached children, and ring cleanup finish. Detached work is outside
  this guarantee. A fatal ring error is reported by both and may prevent cleanup.
  Mappings still in use by the kernel are then retained until process exit.
* Work dispatched to a proactor that has stopped is cancelled and resumed on
  `Dispatchers.Default`, as with a closed executor of kotlinx.coroutines. Only detached
  work can get there. Its `finally` blocks run, but a suspension in them is cancelled,
  `NonCancellable` or not.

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
scripts/uring-allocations.sh                  # optional argument is an older app fat JAR
SERVERS_TO_RUN="uring-jvm uring-native" bench/run.sh
```

The checks boot the packaged code on Java 22 and 25. They cover CQ pressure, overlapping
copies, bind failure, timeout cancellation, a stalled send, two receive buffers,
dispatcher handoff, cancellation after a queued resume, graceful drain, escalation
to cancellation, suspending finalizers, restart, `stop` with its grace period and timeout, and
work posted to a proactor that stops or has failed. HTTP checks cover how connections end.

On Linux ARM64 with Temurin 25, the plaintext probe measured approximately 376
bytes per request at the original revision (67dcf9f), 200 before the coroutine
changes and 0.00 after warmup on a persistent connection. The probe checks one
request at a time, batches of 16, and reconnecting for each request. It excludes
native memory, client allocations and other threads. See the [allocation and
throughput comparison](../results/20261220T201505Z-uring-coroutines/summary.md) for the Native
measurements and limitations. A slow handler can still monopolize a ring's provided
buffers, and the application must bound its own staged output and concurrency.
