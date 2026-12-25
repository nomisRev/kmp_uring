package uring

import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/** How a [Server] runs: [threads] proactors, each with one ring, one listener and its own receive buffers. */
class UringConfig(
  val port: Int = 8080,
  val threads: Int = 1,
  val pin: Boolean = false,
  val ringEntries: Int = 4096,
  val recvBuffers: Int = 4096,
  val recvBufferSize: Int = 8192,
  val writeBufferSize: Int = 16 * 1024,
  val backlog: Int = 4096,
) {
  init {
    require(port in 0..65535 && threads > 0 && backlog > 0)
    require(ringEntries in 2..16384) // CQ is four times as large, capped at 65536
    require(recvBuffers in 1..32768 && recvBuffers and (recvBuffers - 1) == 0)
    require(recvBufferSize > 0 && writeBufferSize > 0)
  }
}

/** [UringConfig.threads] proactors on one port, each with a listener of its own. */
class Server(private val config: UringConfig, handler: suspend (TcpConnection) -> Unit) {
    private val proactors = List(config.threads) { Proactor(it, config, handler) }

    private val started = AtomicBoolean(false)

    fun start(): Server = apply {
        check(started.compareAndSet(false, true))
        proactors.forEach { it.start(::cancel) }
    }

    /** Blocks the calling thread until handlers, their children and ring cleanup finish. Call outside the proactors. */
    fun join() {
        check(started.load()) { "the server was not started" }
        runBlocking { awaitStopped() }
        throwFailure()
    }

    /**
     * Stops gracefully: takes no new connection, gives the handlers [gracePeriod] to finish, cancels the ones that are
     * left and waits for them to end. [timeout] bounds all of it, as in Ktor and Netty.
     *
     * Returns false when a handler still runs at [timeout], which takes one that blocks or refuses cancellation. The
     * server then goes on stopping, and another [stop] or [join] waits for it. Throws what a proactor failed with.
     * A caller that is cancelled while it waits cancels the handlers. Call it outside the handlers: it waits for them.
     */
    suspend fun stop(gracePeriod: Duration = 5.seconds, timeout: Duration = Duration.INFINITE): Boolean {
        require(gracePeriod >= Duration.ZERO && timeout >= gracePeriod) { "0 <= gracePeriod <= timeout" }
        check(currentProactor == null) { "a handler cannot wait for its own server to stop" }
        if (started.compareAndSet(false, true)) return true // never started, and now it cannot be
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

    private fun throwFailure() {
        proactors.firstNotNullOfOrNull { it.failure }?.let { throw it }
    }

    /** Stop accepting connections and let existing handlers finish. [cancel] can interrupt a drain. */
    fun complete() = proactors.forEach { it.shutdown(cancel = false) }

    /** Stop accepting connections and request cooperative cancellation of existing handlers. */
    fun cancel() = proactors.forEach { it.shutdown(cancel = true) }
}