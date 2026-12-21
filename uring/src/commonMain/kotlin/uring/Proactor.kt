package uring

import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * One thread, one ring, and the coroutine dispatcher of everything that runs on them.
 *
 * The event loop runs the queued coroutines, submits what they asked for and waits in one io_uring_enter, then
 * resumes the coroutines whose operations completed. A coroutine started here stays here: a connection's handler,
 * its `delay` and `withTimeout` (ring timeouts) and its children all run on this core. Other threads hand work in
 * through [dispatch], which wakes the ring through an eventfd.
 *
 * A coroutine that is dispatched here after the proactor has stopped is cancelled and ends on [Dispatchers.Default],
 * as with a closed executor of kotlinx.coroutines: a suspension in its cleanup is cancelled too. A connection's
 * handler and its children never get there, since the proactor stops after them.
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

    private val onThread: Boolean get() = currentProactor === this

    private val tasks = ArrayDeque<Runnable>()
    private val remote = AtomicReference<RemoteTask?>(null)
    private val sleeping = AtomicBoolean(false)
    private val requested = AtomicInt(RUNNING)
    internal val closing: Boolean get() = requested.load() != RUNNING
    private var shutdown = RUNNING

    private val connections = ArrayList<TcpConnection?>()
    private val freeSlots = ArrayDeque<Int>()
    private val starved = ArrayList<TcpConnection>()
    private val writeBuffers = ArrayDeque<Long>()

    private val timers = ArrayList<Timer?>()
    private val freeTimers = ArrayDeque<Int>()
    private var timespecs = 0L

    private val supervisor = SupervisorJob()
    // Uncaught launch exceptions would otherwise terminate Kotlin/Native.
    private val scope = CoroutineScope(this + supervisor + CoroutineExceptionHandler { _, cause ->
        cause.printStackTrace()
    })
    private var wakeArmed = false
    private var accepting = false
    private var active = 0
    private val waking = AtomicBoolean(false)
    private var wakeValue = 0L

    /** Completes when the thread has given back everything it had; [failure] is what ended it early. */
    internal val stopped = Job()
    internal var failure: Throwable? = null
        private set

    internal fun start(stopAll: () -> Unit) {
        startThread("uring-$index") {
            try {
                run()
            } catch (cause: Throwable) {
                failure = cause
                stopAll()
            } finally {
                stopped.complete()
            }
        }
    }

    internal fun shutdown(cancel: Boolean) {
        if (cancel) requested.store(CANCELLING)
        else if (!requested.compareAndSet(RUNNING, DRAINING)) return
        if (sleeping.compareAndSet(true, false)) wake()
    }

    private fun run() {
        currentProactor = this
        try {
            if (config.pin) Linux.pinToAllowedCpu(index)
            ring = Ring(config.ringEntries)
            buffers = BufferRing(ring, group = 0, count = config.recvBuffers, size = config.recvBufferSize)
            timespecs = Linux.allocate(MAX_TIMERS * 16L)
            listener = Linux.listen(config.port, config.backlog)
            wakeBuffer = Linux.allocate(4096)
            wakeValue = wakeBuffer + 8
            putLong(wakeValue, 1)
            wakeFd = Linux.check(syscall6(Linux.SYS_EVENTFD2, 0, Linux.SOCK_CLOEXEC), "eventfd").toInt()
            armAccept()
            armWake()
            loop()
        } finally {
            refuseWork()
            sleeping.store(false)
            while (!waking.compareAndSet(false, true)) { /* wait for eventfd write */ }
            if (wakeFd >= 0) Linux.close(wakeFd)
            wakeFd = -1
            waking.store(false)
            if (listener >= 0) Linux.close(listener)
            if (::ring.isInitialized) ring.close()
            for (addr in writeBuffers) Linux.free(addr, writeBufferSize.toLong())
            for (c in connections) if (c != null) Linux.close(c.fd)
            // A fatal enter failure can leave outstanding kernel references.
            if (active == 0 && ::buffers.isInitialized) buffers.close()
            if (timespecs != 0L) Linux.free(timespecs, MAX_TIMERS * 16L)
            if (!wakeArmed && wakeBuffer != 0L) Linux.free(wakeBuffer, 4096)
        }
    }

    /**
     * From here on [post] refuses. A drained ring has nothing left but the timers of coroutines that are no children
     * of a connection. A ring that failed also has handlers waiting for it: they are cancelled, and end elsewhere.
     */
    private fun refuseWork() {
        currentProactor = null
        val late = inOrder(remote.exchange(CLOSED))
        for (c in connections) c?.done = true // its descriptor is about to be closed: nothing may use it
        supervisor.cancel()
        for (c in connections) c?.job?.wake(Result.success(Unit))
        for (timer in timers) {
            timer?.continuation?.cancel(rejection())
            timer?.job?.cancel(rejection())
        }
        for (block in tasks) if (block !is OwnTask) Dispatchers.Default.dispatch(Dispatchers.Default, block)
        var task = late
        while (task != null) {
            if (task.block !is OwnTask) Dispatchers.Default.dispatch(Dispatchers.Default, task.block)
            task = task.next
        }
    }

    private fun rejection() = CancellationException("The proactor has stopped")

    private fun beginShutdown(next: Int) {
        if (shutdown == RUNNING) {
            if (accepting) {
                val cancel = ring.prepare(Uring.OP_ASYNC_CANCEL, -1, userData(KIND_IGNORE, 0, 0))
                putLong(cancel + 16, userData(KIND_ACCEPT, 0, 0))
            }
            // The last child can finish on a different dispatcher while the ring is asleep.
            supervisor.invokeOnCompletion {
                if (!onThread) post(OwnTask {})
            }
        }
        shutdown = next
        if (next == CANCELLING) supervisor.cancel()
        else {
            supervisor.complete()
            for (connection in connections) connection?.drain()
        }
    }

    private fun loop() {
        while (true) {
            val next = requested.load()
            if (next != shutdown) beginShutdown(next)
            if (shutdown != RUNNING && !accepting && listener >= 0) {
                Linux.close(listener)
                listener = -1
            }
            // Run what is queued now; what those tasks queue waits for the next turn, after the ring.
            var n = tasks.size
            while (n-- > 0) tasks.removeFirst().run()
            takeRemote()
            buffers.publish()
            if (starved.isNotEmpty() && buffers.available > 0) {
                for (c in starved) if (!c.done) armRecv(c)
                starved.clear()
            }
            if (shutdown != RUNNING && !accepting && active == 0 && supervisor.isCompleted && tasks.isEmpty()) {
                // What was posted before this runs; what comes after is refused.
                if (!remote.compareAndSet(null, CLOSED)) continue
                // Complete the eventfd read before unmapping its destination.
                wake()
                while (wakeArmed) {
                    ring.enter(1)
                    ring.drain { data, _, _ ->
                        if (data == userData(KIND_WAKE, 0, 0)) wakeArmed = false
                    }
                }
                return
            }
            if (tasks.isEmpty()) {
                sleeping.store(true)
                if (remote.load() != null || requested.load() != shutdown) {
                    sleeping.store(false)
                    continue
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
        if (post(block)) return
        context[Job]?.cancel(rejection())
        Dispatchers.Default.dispatch(context, block)
    }

    /** Queues [block] for this thread, or returns false when the proactor has stopped and will not run it. */
    internal fun post(block: Runnable): Boolean {
        if (onThread) {
            tasks.addLast(block)
            return true
        }
        val task = RemoteTask(block, null)
        while (true) {
            val head = remote.load()
            if (head === CLOSED) return false
            task.next = head
            if (remote.compareAndSet(head, task)) break
        }
        if (sleeping.compareAndSet(true, false)) wake()
        return true
    }

    private fun takeRemote() {
        if (remote.load() == null) return
        var task = inOrder(remote.exchange(null))
        while (task != null) {
            tasks.addLast(task.block)
            task = task.next
        }
    }

    // The stack has the last one on top.
    private fun inOrder(stack: RemoteTask?): RemoteTask? {
        var head = stack
        var ordered: RemoteTask? = null
        while (head != null) {
            val next = head.next
            head.next = ordered
            ordered = head
            head = next
        }
        return ordered
    }

    private fun wake() {
        while (!waking.compareAndSet(false, true)) { /* serialize with close */ }
        try {
            if (wakeFd >= 0) {
                while (syscall6(Linux.SYS_WRITE, wakeFd.toLong(), wakeValue, 8) == -Linux.EINTR.toLong()) continue
            }
        } finally {
            waking.store(false)
        }
    }

    private fun armWake() {
        val sqe = ring.prepare(Uring.OP_READ, wakeFd, userData(KIND_WAKE, 0, 0))
        wakeArmed = true
        putLong(sqe + 16, wakeBuffer)
        putInt(sqe + 24, 8)
    }

    // --- Delay: ring timeouts ---------------------------------------------------------------------------------

    // [job] is the coroutine that [block] times out.
    private class Timer(
        val continuation: CancellableContinuation<Unit>?,
        val block: Runnable?,
        val job: Job?,
        val generation: Int,
    )

    private var timerGeneration = 0

    override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
        if (!onThread) {
            val elsewhere = delayElsewhere(timeMillis) { continuation.resume(Unit) }
            continuation.invokeOnCancellation { elsewhere.cancel() }
            return
        }
        val generation = ++timerGeneration
        val slot = addTimer(timeMillis, Timer(continuation, null, null, generation))
        continuation.invokeOnCancellation { cancelTimer(slot, generation) }
    }

    override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle {
        if (!onThread) {
            val elsewhere = delayElsewhere(timeMillis) { block.run() }
            return DisposableHandle { elsewhere.cancel() }
        }
        val generation = ++timerGeneration
        val slot = addTimer(timeMillis, Timer(null, block, context[Job], generation))
        return DisposableHandle { cancelTimer(slot, generation) }
    }

    // Off the thread there is no ring to ask: the cleanup of a coroutine that was refused, or one started undispatched.
    private fun delayElsewhere(timeMillis: Long, block: () -> Unit): Job =
        CoroutineScope(Dispatchers.Default).launch {
            delay(timeMillis.milliseconds)
            block()
        }

    private fun addTimer(timeMillis: Long, timer: Timer): Int {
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
        if (!onThread) {
            post(OwnTask { cancelTimer(slot, generation) })
            return
        }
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
        if (res != -Linux.ECANCELED) {
            check(res == -Linux.ETIME) { "io_uring timeout failed: $res" }
            timer.continuation?.resume(Unit)
            timer.block?.let { tasks.addLast(it) }
        }
    }

    // --- TCP --------------------------------------------------------------------------------------------------

    private fun armAccept() {
        if (closing) return
        val sqe = ring.prepare(Uring.OP_ACCEPT, listener, userData(KIND_ACCEPT, 0, 0))
        putShort(sqe + 2, Uring.ACCEPT_MULTISHOT)
        putInt(sqe + 28, Linux.SOCK_CLOEXEC.toInt())
        accepting = true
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
        putInt(sqe + 28, 0x4000) // MSG_NOSIGNAL
    }

    internal fun takeWriteBuffer(): Long = writeBuffers.removeFirstOrNull() ?: Linux.allocate(config.writeBufferSize.toLong())

    internal fun giveWriteBuffer(address: Long, size: Int) {
        if (size == config.writeBufferSize && writeBuffers.size < 1024) writeBuffers.addLast(address)
        else Linux.free(address, size.toLong())
    }

    internal val writeBufferSize: Int get() = config.writeBufferSize

    private fun accepted(fd: Int) {
        val slot = freeSlots.removeFirstOrNull() ?: connections.size.also { connections.add(null) }
        val c = TcpConnection(this, fd, slot, ++connectionGeneration and 0x7FFFFFFF, scope.coroutineContext)
        connections[slot] = c
        active++
        armRecv(c)
        c.job.start(CoroutineStart.UNDISPATCHED, c, handler)
    }

    private var connectionGeneration = 0

    /** The handler is done: stop receiving, and free the connection after both terminal CQEs. */
    internal fun finished(c: TcpConnection) {
        if (c.recvArmed || c.sending) c.abort()
        else release(c)
    }

    private fun release(c: TcpConnection) {
        active--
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
                accepting = flags and Uring.CQE_F_MORE != 0
                if (res >= 0) {
                    if (closing) Linux.close(res) else accepted(res)
                }
                if (!accepting && !closing) {
                    if (res >= 0) armAccept()
                    else scope.launch {
                        delay(10.milliseconds)
                        armAccept()
                    }
                }
            }
            KIND_RECV -> {
                val c = connections.getOrNull(slot)?.takeIf { it.generation == generation }
                val selected = flags and Uring.CQE_F_BUFFER != 0
                val id = flags ushr Uring.CQE_BUFFER_SHIFT
                if (selected) {
                    buffers.selected()
                    if (c == null || c.done || res <= 0) buffers.recycle(id)
                }
                if (c == null) return
                val more = flags and Uring.CQE_F_MORE != 0
                c.recvArmed = more
                if (c.done) {
                    if (!more && !c.sending) release(c)
                    return
                }
                if (res > 0) {
                    check(selected && res <= buffers.size)
                    c.received(id, res)
                }
                // A successful CQE without MORE ends the operation, not the stream.
                if (!more) when {
                    res == -Linux.ENOBUFS -> starved.add(c)
                    res > 0 || res == -Linux.EAGAIN || res == -Linux.EINTR -> armRecv(c)
                    else -> c.endOfInput(res)
                }
            }
            KIND_SEND -> {
                val c = connections.getOrNull(slot)?.takeIf { it.generation == generation } ?: return
                c.sent(res)
                if (c.done && !c.recvArmed && !c.sending) release(c)
            }
            KIND_TIMER -> timerFired(slot, generation, res)
            KIND_WAKE -> {
                check(res == 8) { "eventfd read failed: $res" }
                armWake()
            }
            KIND_IGNORE -> {}
        }
    }

    private class RemoteTask(val block: Runnable, var next: RemoteTask?)

    /** Work on the proactor's own state: it runs on this thread or not at all. */
    internal fun interface OwnTask : Runnable

    internal companion object {
        private const val RUNNING = 0
        private const val DRAINING = 1
        private const val CANCELLING = 2

        // On top of the stack of a proactor that takes no more work.
        private val CLOSED = RemoteTask(Runnable {}, null)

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
