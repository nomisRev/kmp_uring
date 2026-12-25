package uring

import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.ExperimentalTime
import kotlin.time.TimeSource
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
import kotlinx.coroutines.handleCoroutineException
import kotlinx.coroutines.launch

/**
 * One thread, one ring, and the coroutine dispatcher of everything that runs on them.
 *
 * The event loop runs the queued coroutines, submits what they asked for and waits in one io_uring_enter, then
 * resumes the coroutines whose operations completed. A coroutine started here stays here: a connection's handler,
 * its `delay` and `withTimeout` (ring timeouts) and its children all run on this core. Other threads hand work in
 * through [dispatch], which wakes the ring through an eventfd.
 *
 * The proactor stops after its connections' handlers and their children, and waits for no other coroutine. One that is
 * dispatched here later is cancelled, as with a closed executor of kotlinx.coroutines: a suspension in its cleanup is
 * cancelled too. What is left of such coroutines runs on [Dispatchers.Default], one at a time.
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

    // A reference to the server's TLS context, given back when the loop ends.
    private var tls: TlsContext? = null
    private val currentTls: () -> TlsContext = { tls!! }
    private val tlsHandler: suspend (TcpConnection) -> Unit = { it.serveTls(currentTls, handler) }

    // One page for what the kernel reads or writes on the side: the eventfd's read (0) and write (8) values, the
    // timespec of an accept retry (16) and the result of an ioctl (32). OpenSSL writes the ALPN choice at 48. The
    // timespec of the deadline check is at 64.
    private var scratch = 0L
    private var wakeValue = 0L
    private var acceptRetry = 0L
    private var deadlineCheck = 0L

    // The ring's clocks, in milliseconds: read once per turn of the loop, after the wait. The monotonic one is for
    // deadlines and timers, the wall clock for what time a connection says it is (TcpConnection.epochMillis).
    private val start = TimeSource.Monotonic.markNow()
    internal var now = 0L
        private set
    internal var epochMillis = 0L
        private set
    private val sendTimeout = config.sendTimeout.inWholeMilliseconds
    private var checkingDeadlines = false

    private val onThread: Boolean get() = currentProactor === this

    private val tasks = ArrayDeque<Runnable>()
    private val remote = AtomicReference<RemoteTask?>(null)
    private val sleeping = AtomicBoolean(false)

    // Runs what this thread no longer does, and like it one task at a time.
    private val afterwards = Dispatchers.Default.limitedParallelism(1)
    private val requested = AtomicInt(RUNNING)
    internal val closing: Boolean get() = requested.load() != RUNNING
    private var shutdown = RUNNING

    /** A stop cancels the handlers, and ends connections at once. */
    internal val cancelling: Boolean get() = shutdown == CANCELLING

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
        if (cause !is PeerGoneException) cause.printStackTrace()
    })
    private var wakeArmed = false
    private var accepting = false
    private var active = 0
    private val waking = AtomicBoolean(false)

    /** Completes when the thread has given back everything it had; [failure] is what ended it early. */
    internal val stopped = Job()
    internal var failure: Throwable? = null
        private set

    /** Completes when the ring takes connections, or when it never will: then [failure] or a stop is the reason. */
    internal val ready = Job()

    /** Serves the connections of [listener], which is this proactor's to close from here on. */
    internal fun start(listener: Int, tls: TlsContext?, stopAll: () -> Unit) {
        this.listener = listener
        this.tls = tls
        try {
            startThread("uring-$index") {
                try {
                    run()
                } catch (cause: Throwable) {
                    failure = cause
                    stopAll()
                } finally {
                    neverRuns()
                }
            }
        } catch (cause: Throwable) {
            Linux.close(listener)
            this.tls = null
            tls?.release()
            failure = cause
            neverRuns()
            stopAll()
        }
    }

    /**
     * New handshakes use [next] from now on, whose reference the ring takes over. Completes once they do, or once the
     * ring runs no more, which then releases it. Not an [OwnTask]: a stopped ring hands it on to [afterwards], since it
     * has to end.
     */
    internal fun replaceTls(next: TlsContext): Job {
        val replaced = Job()
        val replace = Runnable {
            val current = tls
            if (onThread && current != null) {
                tls = next
                current.release()
            } else next.release()
            replaced.complete()
        }
        if (stopped.isCompleted || !post(replace)) {
            next.release()
            replaced.complete()
        }
        return replaced
    }

    /**
     * There is no thread, or no longer one: nobody has to wait for it. What was posted to a ring that never ran, as a
     * reload of the certificate during a start that failed, ends on [afterwards], as at a stop, and [post] refuses from
     * here on.
     */
    internal fun neverRuns() {
        val late = remote.exchange(CLOSED)
        if (late !== CLOSED) {
            var task = inOrder(late)
            while (task != null) {
                runAfterwards(task.block)
                task = task.next
            }
        }
        ready.complete()
        stopped.complete()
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
            scratch = Linux.allocate(4096)
            wakeValue = scratch + 8
            putLong(wakeValue, 1)
            acceptRetry = scratch + 16
            putLong(acceptRetry + 8, ACCEPT_RETRY_MILLIS * 1_000_000)
            deadlineCheck = scratch + 64
            putLong(deadlineCheck, DEADLINE_CHECK_MILLIS / 1000)
            putLong(deadlineCheck + 8, DEADLINE_CHECK_MILLIS % 1000 * 1_000_000)
            readClocks()
            wakeFd = Linux.check(syscall6(Linux.SYS_EVENTFD2, 0, Linux.SOCK_CLOEXEC), "eventfd").toInt()
            armAccept()
            armWake()
            ready.complete()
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
            if (!wakeArmed && scratch != 0L) Linux.free(scratch, 4096)
            tls?.release()
            tls = null
        }
    }

    /**
     * From here on [post] refuses. A drained ring has nothing left but the work of coroutines that are no children of a
     * connection. A ring that failed also has handlers waiting for it: they are cancelled. All of them end on
     * [afterwards], and so does the code that their cancellation calls. This thread runs none of it any more.
     *
     * A task that was queued runs as it is, since it does not say whose it is: its coroutine is cancelled when it is
     * dispatched again.
     */
    private fun refuseWork() {
        currentProactor = null
        for (c in connections) c?.done = true // its descriptor is about to be closed: nothing may use it
        val late = inOrder(remote.exchange(CLOSED))
        runAfterwards {
            supervisor.cancel()
            for (c in connections) c?.ringFailed()
            for (timer in timers) {
                timer?.continuation?.cancel(rejection())
                timer?.job?.cancel(rejection())
            }
        }
        for (block in tasks) runAfterwards(block)
        var task = late
        while (task != null) {
            runAfterwards(task.block)
            task = task.next
        }
    }

    private fun runAfterwards(block: Runnable) {
        if (block !is OwnTask) afterwards.dispatch(afterwards, block)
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
        if (next == CANCELLING) {
            supervisor.cancel()
            for (connection in connections) {
                if (connection == null) continue
                endLinger(connection)
                if (connection.endsAfterSend) connection.abort()
            }
        } else {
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
            while (n-- > 0) runTask(tasks.removeFirst())
            takeRemote()
            buffers.publish()
            if (starved.isNotEmpty() && buffers.available > 0) {
                for (c in starved) if (!c.recvArmed && !c.paused && (!c.done || c.lingering)) armRecv(c)
                starved.clear()
            }
            // What is still queued belongs to detached coroutines. They can queue for ever, so nothing waits for them.
            if (shutdown != RUNNING && !accepting && active == 0 && supervisor.isCompleted) {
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
            readClocks()
            ring.drain(::complete)
        }
    }

    // The proactor's own task fails it. Any other one is the application's: as on Dispatchers.Default, its failure is
    // reported and the ring serves on.
    private fun runTask(task: Runnable) {
        if (task is OwnTask) return task.run()
        try {
            task.run()
        } catch (failure: Throwable) {
            handleCoroutineException(scope.coroutineContext, failure)
        }
    }

    // --- Dispatcher -------------------------------------------------------------------------------------------

    override fun isDispatchNeeded(context: CoroutineContext): Boolean = true

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        if (post(block)) return
        context[Job]?.cancel(rejection())
        afterwards.dispatch(context, block)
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
        putLong(sqe + 16, scratch)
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
        if (!onThread || timersFull()) {
            val elsewhere = delayElsewhere(timeMillis) { continuation.resume(Unit) }
            continuation.invokeOnCancellation { elsewhere.cancel() }
            return
        }
        val generation = ++timerGeneration
        val slot = addTimer(timeMillis, Timer(continuation, null, null, generation))
        continuation.invokeOnCancellation { cancelTimer(slot, generation) }
    }

    override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle {
        // It must not throw: kotlinx.coroutines has made withTimeout's coroutine a child by then, which would never end.
        if (!onThread || timersFull()) {
            val elsewhere = delayElsewhere(timeMillis) { block.run() }
            return DisposableHandle { elsewhere.cancel() }
        }
        val generation = ++timerGeneration
        val slot = addTimer(timeMillis, Timer(null, block, context[Job], generation))
        return DisposableHandle { cancelTimer(slot, generation) }
    }

    // Off the thread there is no ring to ask: the cleanup of a coroutine that was refused, or one started undispatched.
    // And past MAX_TIMERS the ring has no room: kotlinx.coroutines' own timer takes the rest, and they resume on the ring
    // all the same.
    private fun timersFull() = freeTimers.isEmpty() && timers.size >= MAX_TIMERS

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

    // A failed accept is tried again later. Not with delay: the retry may not depend on a free slot of the timer table.
    private fun retryAccept() {
        val sqe = ring.prepare(Uring.OP_TIMEOUT, -1, userData(KIND_ACCEPT_RETRY, 0, 0))
        putLong(sqe + 16, acceptRetry)
        putInt(sqe + 24, 1)
    }

    internal fun armRecv(c: TcpConnection) {
        val sqe = ring.prepare(Uring.OP_RECV, c.fd, userData(KIND_RECV, c.slot, c.generation))
        putShort(sqe + 2, Uring.RECV_MULTISHOT)
        putByte(sqe + 1, Uring.SQE_BUFFER_SELECT)
        putShort(sqe + 40, buffers.group.toShort())
        c.recvArmed = true
    }

    internal val recvBuffersPerConnection: Int get() = config.recvBuffersPerConnection

    /** [c] holds as many chunks as a connection may: its receive stops until [TcpConnection.release] resumes it. */
    private fun pauseRecv(c: TcpConnection) {
        c.paused = true
        val cancel = ring.prepare(Uring.OP_ASYNC_CANCEL, -1, userData(KIND_IGNORE, 0, 0))
        putLong(cancel + 16, userData(KIND_RECV, c.slot, c.generation))
    }

    /** The bytes of output that the peer has not acknowledged yet. */
    internal fun unacknowledged(fd: Int): Int {
        val rc = syscall6(Linux.SYS_IOCTL, fd.toLong(), Linux.SIOCOUTQ, scratch + 32)
        return if (rc < 0) 0 else getInt(scratch + 32)
    }

    internal fun send(c: TcpConnection, address: Long, length: Int) {
        // Each send is progress: the one before it has completed.
        c.sendDeadline = deadline(sendTimeout)
        if (memoryChecked) {
            memoryPinned(address, length.toLong())
            c.pinned = address
            c.pinnedLength = length
        }
        val sqe = ring.prepare(Uring.OP_SEND, c.fd, userData(KIND_SEND, c.slot, c.generation))
        putLong(sqe + 16, address)
        putInt(sqe + 24, length)
        putInt(sqe + 28, 0x4000) // MSG_NOSIGNAL
    }

    internal fun takeWriteBuffer(): Long = writeBuffers.removeFirstOrNull() ?: Linux.allocate(config.writeBufferSize.toLong())

    // Checked memory pools none: a buffer used after it was given back is then caught.
    internal fun giveWriteBuffer(address: Long, size: Int) {
        // The last given is the next taken, while its lines may still be in a cache.
        if (size == config.writeBufferSize && writeBuffers.size < 1024 && !memoryChecked) writeBuffers.addFirst(address)
        else Linux.free(address, size.toLong())
    }

    internal val writeBufferSize: Int get() = config.writeBufferSize

    /** 16 bytes for OpenSSL's out-parameters. */
    internal val tlsScratch: Long get() = scratch + 48

    private fun accepted(fd: Int) {
        val slot = freeSlots.removeFirstOrNull() ?: connections.size.also { connections.add(null) }
        val c = TcpConnection(this, fd, slot, ++connectionGeneration and 0x7FFFFFFF, scope.coroutineContext)
        connections[slot] = c
        active++
        if (!checkingDeadlines) checkDeadlines()
        armRecv(c)
        c.job.start(CoroutineStart.UNDISPATCHED, c, if (tls == null) handler else tlsHandler)
    }

    private var connectionGeneration = 0

    /**
     * The handler is done: stop receiving, and free the connection after both terminal CQEs.
     *
     * With [linger] the peer may still be reading the last output. Closing a socket with unread input, or one that gets
     * input later, resets the connection, and a reset can destroy what the peer has not read. So only our side is shut,
     * and input is dropped until the peer closes too, or until [LINGER_MILLIS] have passed (RFC 9112, 9.6).
     */
    internal fun finished(c: TcpConnection, linger: Boolean) {
        if (linger && shutdown != CANCELLING) {
            c.lingering = true
            c.endDeadline = deadline(LINGER_MILLIS)
            c.shutdownOutput()
            // Its receive was paused, or found no buffer. Input is dropped from here on, so it can take one again.
            if (!c.recvArmed) armRecv(c)
        } else if (c.recvArmed || c.sending) c.abort()
        else release(c)
    }

    // --- Deadlines -------------------------------------------------------------------------------------------

    @OptIn(ExperimentalTime::class)
    private fun readClocks() {
        now = start.elapsedNow().inWholeMilliseconds
        epochMillis = Clock.System.now().toEpochMilliseconds()
    }

    /** The time on the ring's clock [millis] from now, or [Long.MAX_VALUE] for never. */
    internal fun deadline(millis: Long): Long = if (millis >= Long.MAX_VALUE - now) Long.MAX_VALUE else now + millis

    // While there are connections, every DEADLINE_CHECK_MILLIS, with a timeout of its own: setting a deadline is then
    // only a write, and so is moving it.
    private fun checkDeadlines() {
        val sqe = ring.prepare(Uring.OP_TIMEOUT, -1, userData(KIND_DEADLINES, 0, 0))
        putLong(sqe + 16, deadlineCheck)
        putInt(sqe + 24, 1)
        checkingDeadlines = true
    }

    // What has waited too long ends: a linger, a handshake, input past its deadline, a send that made no progress for
    // UringConfig.sendTimeout.
    private fun deadlinesChecked() {
        checkingDeadlines = false
        for (i in 0 until connections.size) {
            val c = connections[i] ?: continue
            if (c.lingering) {
                if (c.endDeadline <= now) endLinger(c)
                continue
            }
            if (c.done) {
                // Its end waits for a send, which ends it all the same when it makes no progress.
                if (c.endsAfterSend && c.sendDeadline <= now) {
                    c.sendDeadline = Long.MAX_VALUE
                    c.abort()
                }
                continue
            }
            if (c.endDeadline <= now) c.handshakeExpired()
            if (c.inputDeadline <= now) c.expireInput()
            if (c.sending && c.sendDeadline <= now) {
                c.sendDeadline = Long.MAX_VALUE
                c.abort()
            }
        }
        if (active > 0) checkDeadlines()
    }

    private fun endLinger(c: TcpConnection) {
        if (!c.lingering) return
        c.lingering = false
        c.endDeadline = Long.MAX_VALUE
        if (c.recvArmed) c.abort() else release(c)
    }

    private fun release(c: TcpConnection) {
        c.lingering = false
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
                    if (res >= 0) armAccept() else retryAccept()
                }
            }
            KIND_RECV -> {
                val c = connections.getOrNull(slot)?.takeIf { it.generation == generation }
                val selected = flags and Uring.CQE_F_BUFFER != 0
                val id = flags ushr Uring.CQE_BUFFER_SHIFT
                if (selected) {
                    buffers.selected(id, res)
                    if (c == null || c.done || res <= 0) buffers.recycle(id)
                }
                if (c == null) return
                val more = flags and Uring.CQE_F_MORE != 0
                c.recvArmed = more
                if (c.done && !c.lingering) {
                    if (!more && !c.sending) release(c)
                    return
                }
                if (res > 0 && !c.done) {
                    check(selected && res <= buffers.size)
                    c.received(id, res)
                    if (more && !c.paused && c.queued >= config.recvBuffersPerConnection) pauseRecv(c)
                }
                // A successful CQE without MORE ends the operation, not the stream, and so does the cancel of a pause.
                if (!more) when {
                    res == -Linux.ENOBUFS -> starved.add(c)
                    res > 0 || res == -Linux.EAGAIN || res == -Linux.EINTR || res == -Linux.ECANCELED -> if (!c.paused) armRecv(c)
                    c.lingering -> release(c)
                    else -> c.endOfInput(res)
                }
            }
            KIND_SEND -> {
                val c = connections.getOrNull(slot)?.takeIf { it.generation == generation } ?: return
                if (memoryChecked) memoryUnpinned(c.pinned, c.pinnedLength.toLong())
                c.sent(res)
                if (c.endsAfterSend && !c.sending) {
                    c.endsAfterSend = false
                    finished(c, c.lingersAfterSend())
                } else if (c.done && !c.recvArmed && !c.sending) release(c)
            }
            KIND_TIMER -> timerFired(slot, generation, res)
            KIND_ACCEPT_RETRY -> armAccept()
            KIND_DEADLINES -> deadlinesChecked()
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
        const val KIND_ACCEPT_RETRY = 7
        const val KIND_DEADLINES = 8
        const val MAX_TIMERS = 65536
        const val LINGER_MILLIS = 2000L
        const val ACCEPT_RETRY_MILLIS = 10L
        const val DEADLINE_CHECK_MILLIS = 250L

        fun userData(kind: Int, slot: Int, generation: Int): Long =
            (kind.toLong() shl 56) or ((slot.toLong() and 0xFFFFFF) shl 32) or (generation.toLong() and 0xFFFFFFFFL)
    }
}
