package uring

import kotlin.concurrent.atomics.AtomicBoolean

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
        proactors.forEach { it.start(::stop) }
    }

    /** Blocks the calling thread until handlers, their children and ring cleanup finish. Call outside the proactors. */
    fun join() {
        var failure: Throwable? = null
        for (proactor in proactors) proactor.join()?.let { failure = it }
        failure?.let { throw it }
    }

    /** Stop accepting connections and let existing handlers finish. [cancel] can interrupt a drain. */
    fun complete() = proactors.forEach { it.shutdown(cancel = false) }

    /** Stop accepting connections and request cooperative cancellation of existing handlers. */
    fun cancel() = proactors.forEach { it.shutdown(cancel = true) }

    fun stop() = cancel()
}