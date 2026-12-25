package uring

import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.intercepted
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration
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
 *
 * Deadlines: [setInputDeadline] ends a wait for input that takes too long, as for a request that does not come, and
 * [UringConfig.sendTimeout] a send that makes no progress.
 *
 * On a server with [UringConfig.tls] the handler starts after the handshake, and sees plaintext: a chunk is a record's
 * worth, decrypted into a buffer of the ring's, and [flush] encrypts. When the handler returns, close_notify is sent.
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

    /** Receiving stops while the handler holds [UringConfig.recvBuffersPerConnection] chunks; [release] resumes it. */
    internal var paused = false

    /** The handler has ended and our side is shut, but input is still read and dropped: see [Proactor.finished]. */
    internal var lingering = false
    private var handshaking = false

    // On the ring's clock (Proactor.now): when input ends, when the send under way must have completed, and when the
    // connection ends whatever happens, its handshake or its linger.
    internal var inputDeadline = Long.MAX_VALUE
    internal var sendDeadline = Long.MAX_VALUE
    internal var endDeadline = Long.MAX_VALUE

    /** The input deadline has passed: [receive] returns false, and does from now on. */
    var inputExpired: Boolean = false
        private set

    // Received chunks not yet released: buffer ids and lengths, a growing ring. An id below 0 is a chunk copied out of
    // the pool, to memory of its own at [copies].
    private var ids = IntArray(16)
    private var lengths = IntArray(16)
    private var copies = LongArray(16)
    private var head = 0
    private var count = 0

    // Chunks past the connection's share of the pool, copied out (see received).
    private var spilled = 0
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
    // The send under way is of what OpenSSL wrote on a read, and no flush waits for it. Its errno if it failed.
    private var backgroundSend = false
    private var backgroundSendError = -1

    // The handler ended during a background send: the connection ends once it is sent (see finish).
    internal var endsAfterSend = false

    // With checked memory, what the send under way reads.
    internal var pinned = 0L
    internal var pinnedLength = 0

    internal var tls: TlsSession? = null

    /** The connection is TLS: its handshake is done. */
    val isTls: Boolean get() = tls != null

    /** The protocol that ALPN agreed on: one of [TlsConfig.applicationProtocols], or null. */
    val applicationProtocol: String? get() = tls?.protocol

    /** Waits for input: true with a chunk at [chunkAddress], false once the peer has closed and all is read. */
    suspend inline fun receive(): Boolean = receive(stopOnShutdown = false)

    /**
     * With [stopOnShutdown], a wait for the next request also ends on [Server.complete]. What has arrived is still read.
     * Once the input deadline has passed ([setInputDeadline]), false, though input may have arrived.
     */
    suspend inline fun receive(stopOnShutdown: Boolean): Boolean {
        if (needsInput()) {
            // Over TLS, what arrived may not complete a record.
            do {
                if (stopOnShutdown && isClosing || inputExpired) return false
                try {
                    awaitIo(write = false, stopOnShutdown)
                } finally {
                    clearReader()
                }
            } while (needsMoreInput())
        }
        if (stopOnShutdown && isClosing && !hasMoreInput || inputExpired) return false
        return inputReady()
    }

    /**
     * Input ends [after] from now, unless this is called again first: a wait for it then ends, [receive] returns false
     * from then on, as when the peer has closed, and [inputExpired] says why. Output can still be sent. [Duration.INFINITE]
     * removes the deadline. Checked four times a second, so it passes up to a quarter of a second late. Setting one is a
     * write to a field, cheap enough for every request.
     */
    fun setInputDeadline(after: Duration) {
        checkOwner()
        inputDeadline = proactor.deadline(after.inWholeMilliseconds)
    }

    internal fun expireInput() {
        inputDeadline = Long.MAX_VALUE
        inputExpired = true
        wakeReader()
    }

    /**
     * The wall clock in milliseconds since the epoch, as the ring read it when it last woke: free to read, and behind by
     * as long as the ring has been busy since, as the Date of a response may be.
     */
    val epochMillis: Long get() = proactor.epochMillis

    /** The server has requested shutdown. Finish the current request before returning from the handler. */
    val isClosing: Boolean get() = proactor.closing

    @PublishedApi
    internal fun inputReady(): Boolean {
        val t = tls
        if (t != null) {
            if (t.plainLength > 0) return true
            t.failure?.let { throw TlsException(it) }
            if (readError != 0 && !t.closed) throw ioFailure("recv", readError)
            return false
        }
        if (count > 0) return true
        if (readError != 0) throw ioFailure("recv", readError)
        return false
    }

    @PublishedApi
    internal fun needsInput(): Boolean {
        checkOwner()
        check(!done && !reading) { "receive requires one active reader" }
        val t = tls ?: return count == 0 && !eof
        return !tlsInput(t)
    }

    @PublishedApi
    internal fun needsMoreInput(): Boolean = tls != null && needsInput()

    // Decrypts what has arrived, a record at a time: true with plaintext, or when no more will come.
    private fun tlsInput(t: TlsSession): Boolean {
        if (t.plainLength > 0 || t.inputEnded) return true
        while (true) {
            while (count > 0 && !t.absorbedEnough) {
                t.absorb(headAddress(), lengths[head])
                releaseChunk()
            }
            val decrypted = t.decrypt()
            sendReadOutput(t)
            if (decrypted) return true
            if (count == 0) return eof
        }
    }

    // What OpenSSL wrote on a read, as an alert or the answer to a key update, goes out even when the handler writes
    // nothing. A send under way takes it along (see sent). Otherwise it goes in the background, from the TLS session's
    // own buffer, so the handler can still write to its output, and a flush meanwhile joins that send.
    private fun sendReadOutput(t: TlsSession) {
        if (sending || flushing || done || writeFailed || !t.hasOutput || !t.collectOutput()) return
        outSent = 0
        backgroundSend = true
        sending = true
        writer = null
        proactor.send(this, t.cipher, t.cipherLength)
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
            writer = continuation
            if (backgroundSend) {
                // The flush joins it: sent() sends what the flush added, then resumes the flush.
                backgroundSend = false
                return
            }
            val t = tls
            if (t == null) proactor.send(this, out, outLength) else proactor.send(this, t.cipher, t.cipherLength)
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

    /** A chunk can be read without waiting: one is queued that no [release] has handed back yet. */
    val hasMoreInput: Boolean get() {
        val t = tls ?: return count > 0
        checkOwner()
        if (t.plainLength > 0) return true
        if (count == 0 && !t.hasPendingInput()) return false
        return tlsInput(t) && t.plainLength > 0
    }

    val chunkAddress: Long get() {
        checkOwner()
        tls?.let {
            check(it.plainLength > 0)
            return it.plain
        }
        check(count > 0)
        return headAddress()
    }

    private fun headAddress(): Long {
        val id = ids[head]
        return if (id >= 0) proactor.buffers.address(id) else copies[head]
    }
    val chunkLength: Int get() {
        checkOwner()
        tls?.let {
            check(it.plainLength > 0)
            return it.plainLength
        }
        check(count > 0)
        return lengths[head]
    }

    /** Hands the current chunk's buffer back to the kernel; its bytes must not be read after. */
    fun release() {
        checkOwner()
        val t = tls
        if (t == null) return releaseChunk()
        check(t.plainLength > 0)
        t.releasePlain()
    }

    private fun releaseChunk() {
        check(count > 0)
        val id = ids[head]
        if (id >= 0) proactor.buffers.recycle(id)
        else {
            Linux.free(copies[head], lengths[head].toLong())
            spilled--
        }
        head = (head + 1) and (ids.size - 1)
        count--
        if (paused && count <= proactor.recvBuffersPerConnection / 2) {
            paused = false
            // Otherwise the cancel is still under way, and its completion arms the receive again.
            if (!recvArmed && !done && !eof) proactor.armRecv(this)
        }
    }

    internal val queued: Int get() = count

    // The receive pauses once the connection holds its share, but the kernel goes on filling buffers until the cancel
    // takes: many, while the ring's thread waits for a processor. Those are copied out, and go back to the pool at once.
    // Each copy has memory of its own, which does not move while a handler holds its address, and is freed with it.
    internal fun received(id: Int, length: Int) {
        if (count == ids.size) grow()
        val at = (head + count) and (ids.size - 1)
        if (count - spilled < proactor.recvBuffersPerConnection) ids[at] = id
        else {
            val copy = Linux.allocate(length.toLong())
            copyMemory(proactor.buffers.address(id), copy, length)
            proactor.buffers.recycle(id)
            ids[at] = -1
            copies[at] = copy
            spilled++
        }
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
        val newCopies = LongArray(ids.size * 2)
        for (i in 0 until count) {
            newIds[i] = ids[(head + i) and (ids.size - 1)]
            newLengths[i] = lengths[(head + i) and (ids.size - 1)]
            newCopies[i] = copies[(head + i) and (ids.size - 1)]
        }
        ids = newIds
        lengths = newLengths
        copies = newCopies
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
        if (backgroundSendError >= 0) {
            failFlush()
            throw ioFailure("send", backgroundSendError)
        }
        check(!done && !flushing && !writeFailed)
        reserved = 0
        val t = tls
        if (t == null) {
            outSent = 0
            flushing = outLength != 0
            return flushing
        }
        if (outLength > 0) {
            try {
                t.encrypt(out, outLength)
            } catch (failure: Throwable) {
                failFlush()
                throw failure
            }
            outLength = 0
        }
        if (backgroundSend) {
            flushing = true
            return true
        }
        outSent = 0
        flushing = t.collectOutput()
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
        val active = if (backgroundSend) !done || endsAfterSend else w?.isActive ?: job.isActive
        if (res > 0) outSent += res
        val t = tls
        if (res > 0 && active && (!done || endsAfterSend)) {
            val length = t?.cipherLength ?: outLength
            if (outSent < length) {
                proactor.send(this, (t?.cipher ?: out) + outSent, length - outSent)
                return
            }
            // What OpenSSL wrote while this was sent, as on a read that brought a key update, goes before the flush ends.
            if (t != null && t.nextOutput()) {
                outSent = 0
                proactor.send(this, t.cipher, t.cipherLength)
                return
            }
        }
        sending = false
        writer = null
        t?.sent()
        if (backgroundSend) {
            // Nobody waits for it, and the handler may be writing: a failure is for the next flush.
            backgroundSend = false
            if (res <= 0) backgroundSendError = -res
            return
        }
        outLength = 0
        // The buffer goes back to the ring, so that a connection that waits holds none: one that grew is freed there.
        // Over TLS, a flush may have sent only what OpenSSL wrote, with no buffer taken.
        if (out != 0L) {
            proactor.giveWriteBuffer(out, outCapacity)
            out = 0
            outCapacity = 0
        }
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

    // A wait for input does not show that the peer has read the output before it. So a handler that ends after one, as
    // at a stop or a timeout, lingers too while the peer has not acknowledged all of it (RFC 9112, 9.6).
    //
    // What OpenSSL wrote on a read may still be on its way, as the alert for a record that did not decrypt, which ends
    // the handler with a TlsException. A shutdown now would cut it off, so the connection ends after it is sent, and
    // lingers as after an answer. UringConfig.sendTimeout bounds the wait, and a stop that cancels ends it.
    internal fun finish(completed: Boolean) {
        done = true
        while (count > 0) releaseChunk()
        tls?.releasePlain()
        if (backgroundSend && !proactor.cancelling) {
            endsAfterSend = true
            return
        }
        val linger = completed && !eof && !sending && !writeFailed && (answered || proactor.unacknowledged(fd) > 0)
        proactor.finished(this, linger)
    }

    /** Whether the connection, whose end waited for a background send, lingers: what it sent is an answer. */
    internal fun lingersAfterSend(): Boolean = !eof && !writeFailed && backgroundSendError < 0

    internal fun releaseBuffers() {
        if (out != 0L) {
            proactor.giveWriteBuffer(out, outCapacity)
            out = 0
        }
        tls?.free()
        tls = null
    }

    // --- TLS --------------------------------------------------------------------------------------------------

    /**
     * The body of a connection on a TLS server: the handshake, [handler], then close_notify (RFC 8446, 6.1). OpenSSL's
     * SSL object, some 40 KiB, waits for the first bytes of the ClientHello, so that a connection that sends nothing
     * costs about what it does without TLS. It takes the server's [context] of then, which a reload may have replaced.
     */
    internal suspend fun serveTls(context: () -> TlsContext, handler: suspend (TcpConnection) -> Unit) {
        endDeadline = proactor.deadline(context().handshakeMillis)
        handshaking = true
        val ready = try {
            firstInput() && handshake(TlsSession(context(), proactor).also { tls = it })
        } finally {
            handshaking = false
            endDeadline = Long.MAX_VALUE
        }
        if (!ready) return
        val t = tls!!
        handler(this)
        if (done || writeFailed || flushing || t.failure != null || backgroundSendError >= 0) return
        // As without TLS, output the handler did not flush is not sent.
        outLength = 0
        t.closeNotify()
        try {
            flush()
        } catch (_: UringException) {
            // The peer has gone: nobody is left to tell.
        }
    }

    /** The handshake has taken too long: the reads and sends it waits for end, and so does it. */
    internal fun handshakeExpired() {
        endDeadline = Long.MAX_VALUE
        if (handshaking && !done) abort()
    }

    // False when the peer went first, or took too long, or the server stops.
    private suspend fun firstInput(): Boolean {
        while (count == 0) {
            if (eof || isClosing) return false
            checkOwner()
            check(!reading)
            try {
                awaitIo(write = false, stopOnShutdown = true)
            } finally {
                clearReader()
            }
        }
        return true
    }

    // False when the peer failed it or went, or took too long, or the server stops first. Its alert is sent then too.
    private suspend fun handshake(t: TlsSession): Boolean {
        while (true) {
            while (count > 0 && !t.absorbedEnough) {
                t.absorb(headAddress(), lengths[head])
                releaseChunk()
            }
            val state = t.handshake()
            if (state == TlsSession.HANDSHAKE_WANTS_INPUT && count > 0) continue
            if (t.hasOutput) {
                try {
                    flush()
                } catch (_: UringException) {
                    return false
                }
            }
            when {
                state == TlsSession.HANDSHAKE_DONE -> return true
                state == TlsSession.HANDSHAKE_FAILED || isClosing -> return false
                // The peer's answer can arrive while the flight goes out, and no read waits for it then.
                count > 0 -> continue
                eof -> return false
            }
            checkOwner()
            check(!reading)
            try {
                awaitIo(write = false, stopOnShutdown = true)
            } finally {
                clearReader()
            }
        }
    }
}
