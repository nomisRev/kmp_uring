package uring

import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.intercepted
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * A TCP connection of one [Proactor], used only on its thread.
 *
 * Reading: [receive] waits for a chunk the kernel wrote into one of the proactor's provided buffers; [chunkAddress]
 * and [chunkLength] show it where it lies, and [release] hands the buffer back. Nothing is copied on the way.
 *
 * Writing: [write] stages bytes in the native write buffer. [flush] retries partial sends.
 */
class TcpConnection internal constructor(
    private val proactor: Proactor,
    internal val fd: Int,
    internal val slot: Int,
    internal val generation: Int,
    parent: CoroutineContext,
) {
    internal val job = ConnectionCoroutine(parent, proactor, this)
    internal var recvArmed = false
    internal var done = false

    /** The handler has ended and our side is shut, but input is still read and dropped: see [Proactor.finished]. */
    internal var lingering = false
    internal var lingerTimer = 0
    internal var lingerGeneration = 0

    // Received chunks not yet released: buffer ids and lengths, a growing ring.
    private var ids = IntArray(16)
    private var lengths = IntArray(16)
    private var head = 0
    private var count = 0
    private var eof = false
    private var readError = 0
    // A null reader/writer during an active operation means the connection Job owns
    // the wait. Keep the operation flags until reader cleanup or the terminal send CQE.
    private var reading = false
    private var reader: CancellableContinuation<Unit>? = null
    private var stopReaderOnShutdown = false

    private var out = 0L
    private var outCapacity = 0
    private var outLength = 0
    private var reserved = 0
    private var outSent = 0
    private var flushing = false
    private var writeFailed = false

    // Output was sent since the last wait for input, so the peer may not have read it yet.
    private var answered = false
    internal var sending = false
        private set
    private var writer: CancellableContinuation<Unit>? = null

    /** Waits for input: true with a chunk at [chunkAddress], false once the peer has closed and all is read. */
    suspend inline fun receive(): Boolean = receive(stopOnShutdown = false)

    /** With [stopOnShutdown], a wait for the next request also ends on [Server.complete]. What has arrived is still read. */
    suspend inline fun receive(stopOnShutdown: Boolean): Boolean {
        if (needsInput()) {
            if (stopOnShutdown && isClosing) return false
            try {
                awaitIo(write = false, stopOnShutdown)
            } finally {
                clearReader()
            }
        }
        if (stopOnShutdown && isClosing && !hasMoreInput) return false
        return inputReady()
    }

    /** The server has requested shutdown. Finish the current request before returning from the handler. */
    val isClosing: Boolean get() = proactor.closing

    @PublishedApi
    internal fun inputReady(): Boolean {
        if (count > 0) return true
        if (readError != 0) throw ioFailure("recv", readError)
        return false
    }

    @PublishedApi
    internal fun needsInput(): Boolean {
        checkOwner()
        check(!done && !reading) { "receive requires one active reader" }
        return count == 0 && !eof
    }

    // The proactor never drains completions or runs cancellation callbacks inline
    // while registering a wait. Keep the intrinsic in the caller's state machine.
    @PublishedApi
    internal suspend inline fun awaitIo(write: Boolean, stopOnShutdown: Boolean) {
        if (usesConnectionJob(currentCoroutineContext())) {
            suspendCoroutineUninterceptedOrReturn {
                park(it.intercepted(), write, stopOnShutdown)
                COROUTINE_SUSPENDED
            }
            checkActive()
        } else {
            suspendCancellableCoroutine { register(it, write, stopOnShutdown) }
        }
    }

    @PublishedApi
    internal fun usesConnectionJob(context: CoroutineContext): Boolean = context === job.context

    @PublishedApi
    internal fun checkActive() = job.checkActive()

    @PublishedApi
    internal fun park(continuation: Continuation<Unit>, write: Boolean, stopOnShutdown: Boolean) {
        checkActive()
        register(null, write, stopOnShutdown)
        job.park(continuation)
    }

    @PublishedApi
    internal fun register(continuation: CancellableContinuation<Unit>?, write: Boolean, stopOnShutdown: Boolean) {
        if (write) {
            if (continuation?.isActive == false) return
            proactor.send(this, out, outLength)
            writer = continuation
            sending = true
        } else {
            answered = false
            stopReaderOnShutdown = stopOnShutdown
            reader = continuation
            reading = true
        }
    }

    internal fun drain() {
        if (stopReaderOnShutdown) wakeReader()
    }

    @PublishedApi
    internal fun clearReader() {
        reading = false
        reader = null
    }

    /** Chunks are queued that no [release] has handed back yet. */
    val hasMoreInput: Boolean get() = count > 0

    val chunkAddress: Long get() {
        checkOwner()
        check(count > 0)
        return proactor.buffers.address(ids[head])
    }
    val chunkLength: Int get() {
        checkOwner()
        check(count > 0)
        return lengths[head]
    }

    /** Hands the current chunk's buffer back to the kernel; its bytes must not be read after. */
    fun release() {
        checkOwner()
        check(count > 0)
        proactor.buffers.recycle(ids[head])
        head = (head + 1) and (ids.size - 1)
        count--
    }

    internal fun received(id: Int, length: Int) {
        if (count == ids.size) grow()
        val at = (head + count) and (ids.size - 1)
        ids[at] = id
        lengths[at] = length
        count++
        wakeReader()
    }

    internal fun endOfInput(result: Int) {
        readError = -result
        eof = true
        wakeReader()
    }

    private fun wakeReader() {
        if (!reading) return
        val r = reader
        if (r == null) job.wake(Result.success(Unit))
        else if (r.isActive) r.resume(Unit)
    }

    private fun grow() {
        val newIds = IntArray(ids.size * 2)
        val newLengths = IntArray(ids.size * 2)
        for (i in 0 until count) {
            newIds[i] = ids[(head + i) and (ids.size - 1)]
            newLengths[i] = lengths[(head + i) and (ids.size - 1)]
        }
        ids = newIds
        lengths = newLengths
        head = 0
    }

    // --- Writing ----------------------------------------------------------------------------------------------

    /** Room for [n] more bytes: the address to write them at, then [commit]. */
    fun reserve(n: Int): Long {
        checkOwner()
        check(!done && !flushing && !writeFailed) { "output closed or flush in progress" }
        require(n >= 0 && n <= Int.MAX_VALUE - outLength)
        if (out == 0L) {
            out = proactor.takeWriteBuffer()
            outCapacity = proactor.writeBufferSize
        }
        if (outLength + n > outCapacity) {
            val capacity = maxOf(outCapacity * 2L, (outLength + n).toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val bigger = Linux.allocate(capacity.toLong())
            copyMemory(out, bigger, outLength)
            proactor.giveWriteBuffer(out, outCapacity)
            out = bigger
            outCapacity = capacity
        }
        reserved = n
        return out + outLength
    }

    fun commit(n: Int) {
        checkOwner()
        check(!done)
        require(n in 0..reserved)
        reserved = 0
        outLength += n
    }

    fun write(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        require(offset >= 0 && length >= 0 && offset <= bytes.size - length)
        copyToNative(bytes, offset, reserve(length), length)
        reserved = 0
        outLength += length
    }

    val pendingOutput: Int get() = outLength

    /** A cancelled flush aborts the socket. A prefix may already have reached the peer. */
    suspend inline fun flush() {
        if (beginFlush()) {
            try {
                awaitIo(write = true, stopOnShutdown = false)
                endFlush()
            } catch (failure: Throwable) {
                failFlush()
                throw failure
            }
        }
    }

    @PublishedApi
    internal fun beginFlush(): Boolean {
        checkOwner()
        check(!done && !flushing && !writeFailed)
        reserved = 0
        outSent = 0
        flushing = outLength != 0
        return flushing
    }

    @PublishedApi
    internal fun endFlush() { flushing = false }

    @PublishedApi
    internal fun failFlush() {
        writeFailed = true
        if (!done) abort()
    }

    internal fun sent(res: Int) {
        check(sending)
        val w = writer
        val active = w?.isActive ?: job.isActive
        if (res > 0) outSent += res
        if (res > 0 && outSent < outLength && active && !done) {
            proactor.send(this, out + outSent, outLength - outSent)
            return
        }
        sending = false
        writer = null
        outLength = 0
        if (res <= 0 || !active) writeFailed = true else answered = true
        if (!active) return
        val result = if (res > 0) Result.success(Unit) else Result.failure(ioFailure("send", -res))
        if (w == null) job.wake(result) else w.resumeWith(result)
    }

    private fun checkOwner() {
        check(currentProactor === proactor) { "TCP operations must run on the owning proactor" }
    }

    /** The ring is gone, so no completion will come: what waits for one fails. The connection's Job is cancelled. */
    internal fun ringFailed() {
        job.wake(Result.success(Unit))
        for (waiting in listOf(reader, writer)) {
            if (waiting?.isActive == true) waiting.resumeWithException(UringException("the ring has failed"))
        }
    }

    internal fun shutdownOutput() {
        syscall6(Linux.SYS_SHUTDOWN, fd.toLong(), Linux.SHUT_WR)
    }

    internal fun abort() {
        syscall6(Linux.SYS_SHUTDOWN, fd.toLong(), Linux.SHUT_RDWR)
    }

    // --- Lifecycle --------------------------------------------------------------------------------------------

    internal fun finish(completed: Boolean) {
        done = true
        while (count > 0) release()
        proactor.finished(this, linger = completed && answered && !eof && !sending && !writeFailed)
    }

    internal fun releaseBuffers() {
        if (out != 0L) {
            proactor.giveWriteBuffer(out, outCapacity)
            out = 0
        }
    }
}
