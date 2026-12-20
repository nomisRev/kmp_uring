package uring

import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Delay
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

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
)

/**
 * One thread, one ring, and the coroutine dispatcher of everything that runs on them.
 *
 * The event loop runs the queued coroutines, submits what they asked for and waits in one io_uring_enter, then
 * resumes the coroutines whose operations completed. A coroutine started here stays here: a connection's handler,
 * its `delay` and `withTimeout` (ring timeouts) and its children all run on this core. Other threads hand work in
 * through [dispatch], which wakes the ring through an eventfd.
 */
@OptIn(InternalCoroutinesApi::class)
class Proactor internal constructor(
    private val index: Int,
    private val config: UringConfig,
    private val handler: suspend (TcpConnection) -> Unit,
) : CoroutineDispatcher(), Delay {
    internal lateinit var ring: Ring
    internal lateinit var buffers: BufferRing
    private var listener = -1
    private var wakeFd = -1
    private var wakeBuffer = 0L
    private var thread: ThreadHandle? = null

    private val onThread: Boolean get() = currentProactor === this

    private val tasks = ArrayDeque<Runnable>()
    private val remote = AtomicReference<RemoteTask?>(null)
    private val sleeping = AtomicBoolean(false)
    private val stopping = AtomicBoolean(false)

    private val connections = ArrayList<TcpConnection?>()
    private val freeSlots = ArrayDeque<Int>()
    private val starved = ArrayList<TcpConnection>()
    private val writeBuffers = ArrayDeque<Long>()

    private val timers = ArrayList<Timer?>()
    private val freeTimers = ArrayDeque<Int>()
    private var timespecs = 0L

    private val scope = CoroutineScope(this + SupervisorJob())

    internal fun start() {
        thread = startThread("uring-$index") { run() }
    }

    internal fun join() = thread?.join()

    internal fun stop() {
        stopping.store(true)
        wake()
    }

    private fun run() {
        if (config.pin) Linux.pinToAllowedCpu(index)
        currentProactor = this
        ring = Ring(config.ringEntries)
        buffers = BufferRing(ring, group = 0, count = config.recvBuffers, size = config.recvBufferSize)
        timespecs = Linux.allocate(MAX_TIMERS * 16L)
        listener = Linux.listen(config.port, config.backlog)
        wakeFd = Linux.check(syscall6(Linux.SYS_EVENTFD2, 0, Linux.SOCK_CLOEXEC), "eventfd").toInt()
        wakeBuffer = Linux.allocate(4096)
        armAccept()
        armWake()
        try {
            loop()
        } finally {
            currentProactor = null
            Linux.close(listener)
            ring.close()
        }
    }

    private fun loop() {
        while (!stopping.load()) {
            // Run what is queued now; what those tasks queue waits for the next turn, after the ring.
            var n = tasks.size
            while (n-- > 0) tasks.removeFirst().run()
            takeRemote()
            if (starved.isNotEmpty()) {
                for (c in starved) if (!c.done) armRecv(c)
                starved.clear()
            }
            if (tasks.isEmpty()) {
                sleeping.store(true)
                if (remote.load() != null) {
                    sleeping.store(false)
                    takeRemote()
                }
            }
            ring.enter(if (tasks.isEmpty()) 1 else 0)
            sleeping.store(false)
            ring.drain(::complete)
        }
    }

    // --- Dispatcher -------------------------------------------------------------------------------------------

    override fun isDispatchNeeded(context: CoroutineContext): Boolean = true

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        if (onThread) {
            tasks.addLast(block)
            return
        }
        while (true) {
            val head = remote.load()
            if (remote.compareAndSet(head, RemoteTask(block, head))) break
        }
        if (sleeping.compareAndSet(true, false)) wake()
    }

    private fun takeRemote() {
        var head = remote.exchange(null) ?: return
        // A stack: reverse it into arrival order.
        val start = tasks.size
        while (true) {
            tasks.add(start, head.block)
            head = head.next ?: break
        }
    }

    // Eight bytes holding 1, written to the eventfd by any thread.
    private val wakeValue: Long = Linux.allocate(4096).also { putLong(it, 1) }

    private fun wake() {
        if (wakeFd >= 0) syscall6(Linux.SYS_WRITE, wakeFd.toLong(), wakeValue, 8)
    }

    private fun armWake() {
        val sqe = ring.prepare(Uring.OP_READ, wakeFd, userData(KIND_WAKE, 0, 0))
        putLong(sqe + 16, wakeBuffer)
        putInt(sqe + 24, 8)
    }

    // --- Delay: ring timeouts ---------------------------------------------------------------------------------

    private class Timer(val continuation: CancellableContinuation<Unit>?, val block: Runnable?, val generation: Int)

    private var timerGeneration = 0

    override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
        val generation = ++timerGeneration
        val slot = addTimer(timeMillis, Timer(continuation, null, generation))
        continuation.invokeOnCancellation { cancelTimer(slot, generation) }
    }

    override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle {
        val generation = ++timerGeneration
        val slot = addTimer(timeMillis, Timer(null, block, generation))
        return DisposableHandle { cancelTimer(slot, generation) }
    }

    private fun addTimer(timeMillis: Long, timer: Timer): Int {
        check(onThread) { "a ring timer is set from its own proactor" }
        val slot = freeTimers.removeFirstOrNull() ?: timers.size.also {
            check(it < MAX_TIMERS) { "more than $MAX_TIMERS timers at once" }
            timers.add(null)
        }
        timers[slot] = timer
        val ts = timespecs + slot * 16L
        val ms = timeMillis.coerceAtLeast(0)
        putLong(ts, ms / 1000)
        putLong(ts + 8, (ms % 1000) * 1_000_000)
        val sqe = ring.prepare(Uring.OP_TIMEOUT, -1, userData(KIND_TIMER, slot, timer.generation))
        putLong(sqe + 16, ts)
        putInt(sqe + 24, 1)
        return slot
    }

    private fun cancelTimer(slot: Int, generation: Int) {
        if (!onThread) return dispatch(this, Runnable { cancelTimer(slot, generation) })
        val timer = timers[slot] ?: return
        if (timer.generation != generation) return
        val sqe = ring.prepare(Uring.OP_TIMEOUT_REMOVE, -1, userData(KIND_IGNORE, 0, 0))
        putLong(sqe + 16, userData(KIND_TIMER, slot, generation))
        putByte(sqe + 1, Uring.SQE_CQE_SKIP_SUCCESS)
    }

    private fun timerFired(slot: Int, generation: Int, res: Int) {
        val timer = timers[slot] ?: return
        if (timer.generation != generation) return
        timers[slot] = null
        freeTimers.addLast(slot)
        if (res == -Linux.ETIME) {
            timer.continuation?.resume(Unit)
            timer.block?.let { tasks.addLast(it) }
        }
    }

    // --- TCP --------------------------------------------------------------------------------------------------

    private fun armAccept() {
        val sqe = ring.prepare(Uring.OP_ACCEPT, listener, userData(KIND_ACCEPT, 0, 0))
        putShort(sqe + 2, Uring.ACCEPT_MULTISHOT)
    }

    internal fun armRecv(c: TcpConnection) {
        val sqe = ring.prepare(Uring.OP_RECV, c.fd, userData(KIND_RECV, c.slot, c.generation))
        putShort(sqe + 2, Uring.RECV_MULTISHOT)
        putByte(sqe + 1, Uring.SQE_BUFFER_SELECT)
        putShort(sqe + 40, buffers.group.toShort())
        c.recvArmed = true
    }

    internal fun send(c: TcpConnection, address: Long, length: Int) {
        val sqe = ring.prepare(Uring.OP_SEND, c.fd, userData(KIND_SEND, c.slot, c.generation))
        putLong(sqe + 16, address)
        putInt(sqe + 24, length)
    }

    internal fun takeWriteBuffer(): Long = writeBuffers.removeFirstOrNull() ?: Linux.allocate(config.writeBufferSize.toLong())

    internal fun giveWriteBuffer(address: Long, size: Int) {
        if (size == config.writeBufferSize && writeBuffers.size < 1024) writeBuffers.addLast(address)
        else Linux.free(address, size.toLong())
    }

    internal val writeBufferSize: Int get() = config.writeBufferSize

    private fun accepted(fd: Int) {
        val slot = freeSlots.removeFirstOrNull() ?: connections.size.also { connections.add(null) }
        val c = TcpConnection(this, fd, slot, ++connectionGeneration and 0x7FFFFFFF)
        connections[slot] = c
        armRecv(c)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                handler(c)
            } finally {
                c.finish()
            }
        }
    }

    private var connectionGeneration = 0

    /** The handler is done: stop receiving, and free the connection once its recv has ended. */
    internal fun finished(c: TcpConnection) {
        if (c.recvArmed) syscall6(Linux.SYS_SHUTDOWN, c.fd.toLong(), Linux.SHUT_RDWR)
        else release(c)
    }

    private fun release(c: TcpConnection) {
        c.releaseBuffers()
        Linux.close(c.fd)
        connections[c.slot] = null
        freeSlots.addLast(c.slot)
    }

    private fun complete(userData: Long, res: Int, flags: Int) {
        val kind = (userData ushr 56).toInt()
        val slot = ((userData ushr 32) and 0xFFFFFF).toInt()
        val generation = userData.toInt()
        when (kind) {
            KIND_ACCEPT -> {
                if (res >= 0) accepted(res)
                if (flags and Uring.CQE_F_MORE == 0) armAccept()
            }
            KIND_RECV -> {
                val c = connections.getOrNull(slot)?.takeIf { it.generation == generation }
                if (c == null) {
                    if (flags and Uring.CQE_F_BUFFER != 0) buffers.recycle(flags ushr Uring.CQE_BUFFER_SHIFT)
                    return
                }
                val more = flags and Uring.CQE_F_MORE != 0
                if (!more) c.recvArmed = false
                when {
                    res > 0 -> c.received(flags ushr Uring.CQE_BUFFER_SHIFT, res)
                    res == -Linux.ENOBUFS -> if (!c.done) starved.add(c)
                    else -> c.endOfInput()
                }
                if (!more && c.done) release(c)
            }
            KIND_SEND -> connections.getOrNull(slot)?.takeIf { it.generation == generation }?.sent(res)
            KIND_TIMER -> timerFired(slot, generation, res)
            KIND_WAKE -> armWake()
            KIND_IGNORE -> {}
        }
    }

    private class RemoteTask(val block: Runnable, val next: RemoteTask?)

    internal companion object {
        const val KIND_ACCEPT = 1
        const val KIND_RECV = 2
        const val KIND_SEND = 3
        const val KIND_TIMER = 4
        const val KIND_WAKE = 5
        const val KIND_IGNORE = 6
        const val MAX_TIMERS = 65536

        fun userData(kind: Int, slot: Int, generation: Int): Long =
            (kind.toLong() shl 56) or ((slot.toLong() and 0xFFFFFF) shl 32) or (generation.toLong() and 0xFFFFFFFFL)
    }
}

/** [UringConfig.threads] proactors on one port, each with a listener of its own. */
class Server(private val config: UringConfig, handler: suspend (TcpConnection) -> Unit) {
    private val proactors = List(config.threads) { Proactor(it, config, handler) }

    fun start(): Server = apply { proactors.forEach { it.start() } }

    fun join() = proactors.forEach { it.join() }

    fun stop() = proactors.forEach { it.stop() }
}
