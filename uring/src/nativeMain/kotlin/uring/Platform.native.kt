@file:Suppress("NOTHING_TO_INLINE")

package uring

import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.TransferMode
import kotlin.native.concurrent.Worker
import kotlin.native.getLongAt
import kotlin.native.setLongAt
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.NativePtr
import kotlinx.cinterop.ShortVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.interpretPointed
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeNullPtr
import kotlinx.cinterop.plus
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toLong
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.posix.SIGINT
import platform.posix.SIGTERM
import platform.posix.SIG_BLOCK
import platform.posix.pthread_sigmask
import platform.posix.sigaddset
import platform.posix.sigemptyset
import platform.posix.sigset_t
import uring.sys.u_memmove
import uring.sys.u_syscall6

internal actual inline fun syscall6(n: Long, a: Long, b: Long, c: Long, d: Long, e: Long, f: Long): Long =
    u_syscall6(n, a, b, c, d, e, f)

internal actual val isX64: Boolean = Platform.cpuArchitecture == CpuArchitecture.X64

// Addresses are offsets from this. nativeNullPtr is a field of an object, which each access would load, check for
// initialization and keep in a GC slot: enough to give every function that reads or writes memory a GC frame. This
// one is a value of the file's own.
@PublishedApi internal val ZERO: NativePtr = nativeNullPtr

actual inline fun getByte(addr: Long): Byte = interpretPointed<ByteVar>(ZERO + addr).value
actual inline fun putByte(addr: Long, v: Byte) { interpretPointed<ByteVar>(ZERO + addr).value = v }
actual inline fun getShort(addr: Long): Short = interpretPointed<ShortVar>(ZERO + addr).value
actual inline fun putShort(addr: Long, v: Short) { interpretPointed<ShortVar>(ZERO + addr).value = v }
actual inline fun getInt(addr: Long): Int = interpretPointed<IntVar>(ZERO + addr).value
actual inline fun putInt(addr: Long, v: Int) { interpretPointed<IntVar>(ZERO + addr).value = v }
actual inline fun getLong(addr: Long): Long = interpretPointed<LongVar>(ZERO + addr).value
actual inline fun putLong(addr: Long, v: Long) { interpretPointed<LongVar>(ZERO + addr).value = v }

// Below this a copy stays in Kotlin: a call into C switches the thread's GC state, which costs more than a few words.
// Kotlin copies a word at a time, with a last word that overlaps the one before. Each read of an array is a call into
// the runtime, a word at a time too; the pinned copy has a function of its own, so that a small one needs no GC frame.
private const val C_COPY_MIN = 128

actual fun copyMemory(src: Long, dst: Long, length: Int) {
    require(length >= 0)
    // Forward is right unless the destination starts inside the source.
    if (length >= C_COPY_MIN || (dst > src && dst < src + length)) {
        if (length > 0) u_memmove(dst, src, length.toLong())
        return
    }
    if (length < 8) {
        for (i in 0 until length) putByte(dst + i, getByte(src + i))
        return
    }
    val last = getLong(src + length - 8)
    var i = 0
    while (i < length - 8) {
        putLong(dst + i, getLong(src + i))
        i += 8
    }
    putLong(dst + length - 8, last)
}

actual fun copyToNative(src: ByteArray, srcOffset: Int, dst: Long, length: Int) {
    if (length < 0 || srcOffset < 0 || srcOffset > src.size - length) badCopy(src.size, srcOffset, length)
    if (length >= C_COPY_MIN) {
        copyPinned(src, srcOffset, dst, length)
        return
    }
    if (length < 8) {
        for (i in 0 until length) putByte(dst + i, src[srcOffset + i])
        return
    }
    var i = 0
    while (i < length - 8) {
        putLong(dst + i, src.getLongAt(srcOffset + i))
        i += 8
    }
    putLong(dst + length - 8, src.getLongAt(srcOffset + length - 8))
}

private fun copyPinned(src: ByteArray, srcOffset: Int, dst: Long, length: Int) {
    src.usePinned { u_memmove(dst, it.addressOf(srcOffset).toLong(), length.toLong()) }
}

// Apart, so that the copy itself holds no object.
private fun badCopy(size: Int, offset: Int, length: Int): Nothing =
    throw IllegalArgumentException("$length bytes at $offset of an array of $size")

actual fun copyFromNative(src: Long, dst: ByteArray, dstOffset: Int, length: Int) {
    if (length < 0 || dstOffset < 0 || dstOffset > dst.size - length) badCopy(dst.size, dstOffset, length)
    if (length >= C_COPY_MIN) {
        copyPinned(src, dst, dstOffset, length)
        return
    }
    if (length < 8) {
        for (i in 0 until length) dst[dstOffset + i] = getByte(src + i)
        return
    }
    val last = getLong(src + length - 8)
    var i = 0
    while (i < length - 8) {
        dst.setLongAt(dstOffset + i, getLong(src + i))
        i += 8
    }
    dst.setLongAt(dstOffset + length - 8, last)
}

private fun copyPinned(src: Long, dst: ByteArray, dstOffset: Int, length: Int) {
    dst.usePinned { u_memmove(it.addressOf(dstOffset).toLong(), src, length.toLong()) }
}

@OptIn(ObsoleteWorkersApi::class)
internal actual val memoryChecked: Boolean = false
internal actual inline fun memoryAllocated(address: Long, size: Long) {}
internal actual inline fun memoryFreed(address: Long, size: Long) {}
internal actual inline fun memoryOpened(address: Long, size: Long, what: String) {}
internal actual inline fun memoryClosed(address: Long, size: Long, how: String) {}
internal actual inline fun memoryUsed(address: Long, size: Long, write: Boolean) {}
internal actual inline fun memoryPinned(address: Long, size: Long) {}
internal actual inline fun memoryUnpinned(address: Long, size: Long) {}
internal actual inline fun memoryQuarantined(base: Long, size: Long) {}

internal actual fun startThread(name: String, block: () -> Unit) {
    val worker = Worker.start(name = name)
    val _ = worker.execute(TransferMode.SAFE, { block }) {
        blockShutdownSignals()
        it()
    }
    val _ = worker.requestTermination() // once the block has returned
}

// A signal is handled on any thread that does not block it, and its handler can stay for the whole of a shutdown, as
// that of Arrow's SuspendApp does. On a ring's thread that would hold up the connections the shutdown waits for.
private fun blockShutdownSignals() = memScoped {
    val signals = alloc<sigset_t>()
    sigemptyset(signals.ptr)
    sigaddset(signals.ptr, SIGINT)
    sigaddset(signals.ptr, SIGTERM)
    check(pthread_sigmask(SIG_BLOCK, signals.ptr, null) == 0) { "pthread_sigmask failed" }
}

@kotlin.native.concurrent.ThreadLocal
private object ProactorOfThread {
    var proactor: Proactor? = null
}

internal actual var currentProactor: Proactor?
    get() = ProactorOfThread.proactor
    set(value) { ProactorOfThread.proactor = value }

internal actual fun acquireInt(addr: Long): Int = uring.sys.u_acquire(addr)
internal actual fun releaseInt(addr: Long, v: Int) = uring.sys.u_release(addr, v)
internal actual fun releaseShort(addr: Long, v: Short) = uring.sys.u_release_short(addr, v)
