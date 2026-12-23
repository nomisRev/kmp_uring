@file:Suppress("NOTHING_TO_INLINE")

package uring

import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.TransferMode
import kotlin.native.concurrent.Worker
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.LongVar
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

actual inline fun getByte(addr: Long): Byte = interpretPointed<ByteVar>(nativeNullPtr + addr).value
actual inline fun putByte(addr: Long, v: Byte) { interpretPointed<ByteVar>(nativeNullPtr + addr).value = v }
actual inline fun getShort(addr: Long): Short = interpretPointed<ShortVar>(nativeNullPtr + addr).value
actual inline fun putShort(addr: Long, v: Short) { interpretPointed<ShortVar>(nativeNullPtr + addr).value = v }
actual inline fun getInt(addr: Long): Int = interpretPointed<IntVar>(nativeNullPtr + addr).value
actual inline fun putInt(addr: Long, v: Int) { interpretPointed<IntVar>(nativeNullPtr + addr).value = v }
actual inline fun getLong(addr: Long): Long = interpretPointed<LongVar>(nativeNullPtr + addr).value
actual inline fun putLong(addr: Long, v: Long) { interpretPointed<LongVar>(nativeNullPtr + addr).value = v }

// Below this a copy stays in Kotlin: a call into C switches the thread's GC state, which costs more than a few words.
private const val C_COPY_MIN = 128

actual fun copyMemory(src: Long, dst: Long, length: Int) {
    require(length >= 0)
    if (length >= C_COPY_MIN || (dst > src && dst < src + length)) {
        if (length > 0) u_memmove(dst, src, length.toLong())
    } else for (i in 0 until length) putByte(dst + i, getByte(src + i))
}

actual fun copyToNative(src: ByteArray, srcOffset: Int, dst: Long, length: Int) {
    require(length >= 0 && srcOffset >= 0 && srcOffset <= src.size - length)
    if (length < C_COPY_MIN) {
        for (i in 0 until length) putByte(dst + i, src[srcOffset + i])
        return
    }
    src.usePinned { u_memmove(dst, it.addressOf(srcOffset).toLong(), length.toLong()) }
}

actual fun copyFromNative(src: Long, dst: ByteArray, dstOffset: Int, length: Int) {
    require(length >= 0 && dstOffset >= 0 && dstOffset <= dst.size - length)
    if (length < C_COPY_MIN) {
        for (i in 0 until length) dst[dstOffset + i] = getByte(src + i)
        return
    }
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
