package uring

import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * How a [Server] runs: [threads] proactors, each with one ring, one listener and its own receive buffers. All listen on
 * [port], or on one free port when it is 0: [Server.port] says which.
 *
 * A connection holds at most [recvBuffersPerConnection] of its ring's [recvBuffers]: its receive pauses there, and
 * resumes once the handler has released half of them. What the kernel receives for it before the pause takes is copied
 * out of the pool, and its buffers go back at once. So one peer cannot take them all, though that many connections
 * whose handlers do not read still can.
 *
 * A send that makes no progress for [sendTimeout], as to a peer that reads nothing, shuts its connection down: the
 * flush fails with [PeerGoneException], and so does every later one. The ring checks this four times a second.
 *
 * With [tls] every connection is TLS: its handler starts once the handshake is done. Serve cleartext on another port
 * with a second server.
 */
class UringConfig(
  val port: Int = 8080,
  val threads: Int = 1,
  val pin: Boolean = false,
  val ringEntries: Int = 4096,
  val recvBuffers: Int = 4096,
  val recvBufferSize: Int = 8192,
  val recvBuffersPerConnection: Int = minOf(16, recvBuffers),
  val writeBufferSize: Int = 16 * 1024,
  val backlog: Int = 4096,
  val tls: TlsConfig? = null,
  val sendTimeout: Duration = 60.seconds,
) {
  init {
    require(port in 0..65535 && threads > 0 && backlog > 0)
    require(ringEntries in 2..16384) // CQ is four times as large, capped at 65536
    require(recvBuffers in 1..32768 && recvBuffers and (recvBuffers - 1) == 0)
    require(recvBuffersPerConnection in 1..recvBuffers)
    require(recvBufferSize > 0 && writeBufferSize > 0)
    require(sendTimeout.isPositive()) { "sendTimeout must be positive: $sendTimeout" }
  }
}

private val PORT_WAIT = 1.seconds

/**
 * [UringConfig.threads] proactors on one port, each with a listener of its own.
 *
 * ## Lifecycle
 *
 * ```
 *  NEW ------- stop() -------------------------------------------+
 *   |                                                            |
 *   | start()                                                    |
 *   v                                                            |
 *  STARTING -- the port is taken, or a ring fails: it throws ----+
 *   |                                                            |
 *   | every ring takes connections                               |
 *   v                                                            |
 *  RUNNING --- a ring fails --------------------+                |
 *   |                                           |                |
 *   | stop()                                    |                |
 *   v                                           v                |
 *  DRAINING -- the grace period is over, --> CANCELLING          |
 *   |          stop() is cancelled, or a ring   |                |
 *   |          fails                            |                |
 *   |                                           |                |
 *   | all handlers have ended                   | all have ended |
 *   v                                           v                |
 *  STOPPED <------------------------------------+----------------+
 * ```
 *
 * A server only moves forward, and starts once.
 *
 * | State | New connections | Idle connections | Handlers |
 * |---|---|---|---|
 * | RUNNING | accepted | kept | run |
 * | DRAINING | refused | closed | run on, and [TcpConnection.isClosing] is true |
 * | CANCELLING | refused | closed | cancelled, and waited for |
 * | STOPPED | refused | closed | have ended |
 *
 * An idle connection is one that waits in `receive(stopOnShutdown = true)`, as HTTP does between two requests. A plain
 * `receive()` belongs to a handler at work.
 *
 * [stop] walks through the states by the clock. Both of its times count from the call:
 *
 * ```
 *  stop(gracePeriod = 5.seconds, timeout = 10.seconds)
 *
 *  0s                       5s                       10s
 *  |------- DRAINING -------|------ CANCELLING ------|
 *                                                    returns false: a handler still runs.
 *                                                    The server stays in CANCELLING until it ends.
 *  returns true as soon as the server is STOPPED
 * ```
 *
 * ## What is cancelled, and by whom
 *
 * ```
 *  SupervisorJob of a proactor             Job of its own, or none
 *   +- connection: the handler              +- detached coroutine:
 *   |   +- launch { } in the handler            CoroutineScope(dispatcher).launch { }
 *   +- connection ...
 * ```
 *
 * - **Handlers and their children** are below the supervisor. DRAINING calls `complete()` on it, which cancels nothing:
 *   it takes no more children, and completes when the ones it has are done. CANCELLING calls `cancel()` on it, and that
 *   reaches all of them. The server is STOPPED only after they have ended.
 * - **Detached coroutines** only borrow the dispatcher. The supervisor does not know them, so it neither waits for them
 *   nor cancels them, and they run on while there are handlers. When the ring stops, the dispatcher cancels the ones it
 *   can no longer serve: those in `delay` or `withTimeout` at once, any other when it is next dispatched. One that
 *   never suspends is never cancelled.
 *
 * A ring that fails cancels the handlers of all rings, and [start], [join] and [stop] throw what it failed with. Its own
 * handlers are the exception to the rule above: it cannot wait for them, and they end on another dispatcher.
 */
class Server(private val config: UringConfig, handler: suspend (TcpConnection) -> Unit) {
    private val proactors = List(config.threads) { Proactor(it, config, handler) }

    private val started = AtomicBoolean(false)
    private val reloading = Mutex()

    /** The port that the server listens on, once it has started. */
    @Volatile
    var port: Int = config.port
        private set

    /**
     * Returns when the server listens and every ring takes connections. Throws when the port stays taken for a second, a
     * [PortTakenException], when a ring cannot be set up, or when [UringConfig.tls] cannot be loaded. When it throws, or
     * its caller is cancelled, nothing is left running.
     */
    suspend fun start(): Server = apply {
        check(started.compareAndSet(false, true)) { "a server starts once" }
        var tls: TlsContext? = null
        try {
            // Before the port: a certificate that does not load leaves nothing to undo.
            tls = config.tls?.let { TlsContext.create(it) }
            val listeners = listen()
            port = try {
                Linux.portOf(listeners[0])
            } catch (failure: Throwable) {
                listeners.forEach { Linux.close(it) }
                throw failure
            }
            proactors.forEachIndexed { i, proactor -> proactor.start(listeners[i], tls?.retain(), ::cancel) }
        } catch (failure: Throwable) {
            proactors.forEach { it.neverRuns() }
            throw failure
        } finally {
            tls?.release()
        }
        try {
            proactors.map { it.ready }.joinAll()
            throwFailure()
        } catch (failure: Throwable) {
            // The caller gets no server to stop, so nothing may be left running.
            cancel()
            withContext(NonCancellable) { awaitStopped() }
            throw failure
        }
    }

    /**
     * Loads the certificate chain and private key of [UringConfig.tls] again, from the same files, as after a renewal.
     * Returns once every ring makes its new handshakes with them. A connection that has made its handshake keeps the
     * certificate it was made with. Throws a [UringException] with OpenSSL's reasons when they do not load, and the
     * server goes on with the ones it had. Sessions from before do not resume, since the new context has ticket keys of
     * its own: their clients make a full handshake once. A handler can call it.
     */
    suspend fun reloadCertificate() {
        val tls = checkNotNull(config.tls) { "the server has no TLS" }
        check(started.load()) { "the server was not started" }
        reloading.withLock {
            val next = TlsContext.create(tls)
            try {
                proactors.map { it.replaceTls(next.retain()) }.joinAll()
            } finally {
                next.release()
            }
        }
    }

    // The kernel takes a ring down after its process has ended, and the listener with it. So a server that is started
    // again at once finds its port taken by the one before it, for some milliseconds.
    private suspend fun listen(): IntArray {
        val begin = TimeSource.Monotonic.markNow()
        while (true) {
            try {
                return Linux.listen(config.port, config.backlog, config.threads)
            } catch (taken: PortTakenException) {
                if (begin.elapsedNow() >= PORT_WAIT) throw taken
                delay(10.milliseconds)
            }
        }
    }

    /**
     * Waits until the server is STOPPED, and throws what a proactor failed with. It asks for nothing: a caller that is
     * cancelled stops waiting, and the server runs on. Call it outside the handlers, which it waits for.
     */
    suspend fun join() {
        check(started.load()) { "the server was not started" }
        check(!onOwnRing) { "a handler cannot wait for its own server to stop" }
        awaitStopped()
        throwFailure()
    }

    /**
     * Stops gracefully: takes no new connection, gives the handlers [gracePeriod] to finish, cancels the ones that are
     * left and waits for them to end. [timeout] bounds all of it, [gracePeriod] included. When the two are equal, no time
     * is left for a cancelled handler to end in, and the answer is false even for one that ends at once.
     *
     * Returns false when a handler still runs at [timeout], which takes one that blocks or refuses cancellation. The
     * server then goes on stopping, and another [stop] or [join] waits for it. Its thread keeps a JVM alive, so a process
     * that does not want to wait has to exit explicitly. Throws what a proactor failed with.
     *
     * Cancelling the caller during the grace period cancels the handlers at once, and so does a second [stop] with none.
     * With `gracePeriod = Duration.INFINITE` the handlers have all the time they need. Call it outside the handlers: it
     * waits for them. A handler of another server can call it.
     */
    suspend fun stop(gracePeriod: Duration = 5.seconds, timeout: Duration = gracePeriod + 5.seconds): Boolean {
        require(gracePeriod >= Duration.ZERO && timeout >= gracePeriod) { "0 <= gracePeriod <= timeout" }
        check(!onOwnRing) { "a handler cannot wait for its own server to stop" }
        // Never started, and now it cannot be.
        if (started.compareAndSet(false, true)) proactors.forEach { it.neverRuns() }
        val begin = TimeSource.Monotonic.markNow()
        complete()
        try {
            withTimeoutOrNull(gracePeriod) { awaitStopped() }
        } finally {
            cancel()
        }
        withTimeoutOrNull(timeout - begin.elapsedNow()) { awaitStopped() }
        if (proactors.any { !it.stopped.isCompleted }) return false
        throwFailure()
        return true
    }

    private suspend fun awaitStopped() = proactors.map { it.stopped }.joinAll()

    // A handler of another server may wait for this one.
    private val onOwnRing: Boolean get() = currentProactor.let { current -> proactors.any { it === current } }

    private fun throwFailure() {
        proactors.firstNotNullOfOrNull { it.failure }?.let { throw it }
    }

    /** To DRAINING, without waiting for it. */
    internal fun complete() = proactors.forEach { it.shutdown(cancel = false) }

    /** To CANCELLING, without waiting for it. */
    internal fun cancel() = proactors.forEach { it.shutdown(cancel = true) }
}