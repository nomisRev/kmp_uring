package uring

import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * A TCP connection of one [Proactor], used only on its thread.
 *
 * Reading: [receive] waits for a chunk the kernel wrote into one of the proactor's provided buffers; [chunkAddress]
 * and [chunkLength] show it where it lies, and [release] hands the buffer back. Nothing is copied on the way.
 *
 * Writing: [write] stages bytes in the connection's native write buffer, and [flush] sends them in one SEND.
 */
class TcpConnection internal constructor(
    private val proactor: Proactor,
    internal val fd: Int,
    internal val slot: Int,
    internal val generation: Int,
) {
    internal var recvArmed = false
    internal var done = false

    // Received chunks not yet released: buffer ids and lengths, a growing ring.
    private var ids = IntArray(16)
    private var lengths = IntArray(16)
    private var head = 0
    private var count = 0
    private var eof = false
    private var reader: CancellableContinuation<Unit>? = null

    private var out = 0L
    private var outCapacity = 0
    private var outLength = 0
    private var outSent = 0
    private var writer: CancellableContinuation<Unit>? = null

    /** Waits for input: true with a chunk at [chunkAddress], false once the peer has closed and all is read. */
    suspend fun receive(): Boolean {
        if (count > 0) return true
        if (eof) return false
        suspendCancellableCoroutine { reader = it }
        return count > 0
    }

    /** Chunks are queued that no [release] has handed back yet. */
    val hasMoreInput: Boolean get() = count > 0

    val chunkAddress: Long get() = proactor.buffers.address(ids[head])
    val chunkLength: Int get() = lengths[head]

    /** Hands the current chunk's buffer back to the kernel; its bytes must not be read after. */
    fun release() {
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

    internal fun endOfInput() {
        eof = true
        wakeReader()
    }

    private fun wakeReader() {
        val r = reader ?: return
        reader = null
        r.resume(Unit)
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
        if (out == 0L) {
            out = proactor.takeWriteBuffer()
            outCapacity = proactor.writeBufferSize
        }
        if (outLength + n > outCapacity) {
            var capacity = outCapacity * 2
            while (capacity < outLength + n) capacity *= 2
            val bigger = Linux.allocate(capacity.toLong())
            copyMemory(out, bigger, outLength)
            proactor.giveWriteBuffer(out, outCapacity)
            out = bigger
            outCapacity = capacity
        }
        return out + outLength
    }

    fun commit(n: Int) {
        outLength += n
    }

    fun write(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        copyToNative(bytes, offset, reserve(length), length)
        outLength += length
    }

    val pendingOutput: Int get() = outLength

    /** Sends what is staged, and returns once the kernel has taken all of it. */
    suspend fun flush() {
        if (outLength == 0) return
        outSent = 0
        proactor.send(this, out, outLength)
        suspendCancellableCoroutine { writer = it }
        outLength = 0
    }

    internal fun sent(res: Int) {
        val w = writer ?: return
        if (res < 0) {
            writer = null
            w.resumeWithException(UringException("send failed: errno ${-res}"))
            return
        }
        outSent += res
        if (outSent < outLength) proactor.send(this, out + outSent, outLength - outSent)
        else {
            writer = null
            w.resume(Unit)
        }
    }

    // --- Lifecycle --------------------------------------------------------------------------------------------

    internal fun finish() {
        done = true
        proactor.finished(this)
    }

    internal fun releaseBuffers() {
        while (count > 0) release()
        if (out != 0L) {
            proactor.giveWriteBuffer(out, outCapacity)
            out = 0
        }
    }
}
