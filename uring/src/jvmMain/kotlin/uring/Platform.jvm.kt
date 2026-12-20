@file:Suppress("NOTHING_TO_INLINE")

package uring

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle

private val linker = Linker.nativeLinker()
private val stateLayout = Linker.Option.captureStateLayout()
private val errnoOffset = stateLayout.byteOffset(MemoryLayout.PathElement.groupElement("errno"))
private val callState = ThreadLocal.withInitial { Arena.ofAuto().allocate(stateLayout) }
private val L = ValueLayout.JAVA_LONG

// long syscall(long number, ...): every argument a full register, as the kernel reads them.
private val SYSCALL: MethodHandle = linker.downcallHandle(
    linker.defaultLookup().find("syscall").orElseThrow(),
    FunctionDescriptor.of(L, L, L, L, L, L, L, L),
    Linker.Option.firstVariadicArg(1),
    Linker.Option.captureCallState("errno"),
)

internal actual fun syscall6(n: Long, a: Long, b: Long, c: Long, d: Long, e: Long, f: Long): Long {
    val state = callState.get()
    val rc = SYSCALL.invokeExact(state, n, a, b, c, d, e, f) as Long
    return if (rc < 0) -state.get(ValueLayout.JAVA_INT, errnoOffset).toLong() else rc
}

internal actual val isX64: Boolean = System.getProperty("os.arch").let { it == "amd64" || it == "x86_64" }

// All of the address space as one segment: an access is a plain load or store once the JIT has compiled it.
@PublishedApi internal val ALL: MemorySegment = MemorySegment.NULL.reinterpret(Long.MAX_VALUE)
@PublishedApi internal val BYTE = ValueLayout.JAVA_BYTE
@PublishedApi internal val SHORT = ValueLayout.JAVA_SHORT_UNALIGNED
@PublishedApi internal val INT = ValueLayout.JAVA_INT_UNALIGNED
@PublishedApi internal val LONG = ValueLayout.JAVA_LONG_UNALIGNED

actual inline fun getByte(addr: Long): Byte = ALL.get(BYTE, addr)
actual inline fun putByte(addr: Long, v: Byte) = ALL.set(BYTE, addr, v)
actual inline fun getShort(addr: Long): Short = ALL.get(SHORT, addr)
actual inline fun putShort(addr: Long, v: Short) = ALL.set(SHORT, addr, v)
actual inline fun getInt(addr: Long): Int = ALL.get(INT, addr)
actual inline fun putInt(addr: Long, v: Int) = ALL.set(INT, addr, v)
actual inline fun getLong(addr: Long): Long = ALL.get(LONG, addr)
actual inline fun putLong(addr: Long, v: Long) = ALL.set(LONG, addr, v)

actual fun copyMemory(src: Long, dst: Long, length: Int) = MemorySegment.copy(ALL, src, ALL, dst, length.toLong())
actual fun copyToNative(src: ByteArray, srcOffset: Int, dst: Long, length: Int) =
    MemorySegment.copy(src, srcOffset, ALL, BYTE, dst, length)
actual fun copyFromNative(src: Long, dst: ByteArray, dstOffset: Int, length: Int) =
    MemorySegment.copy(ALL, BYTE, src, dst, dstOffset, length)

internal actual fun startThread(name: String, block: () -> Unit): ThreadHandle =
    ThreadHandle(Thread.ofPlatform().name(name).start(block))

internal actual class ThreadHandle(private val thread: Thread) {
    actual fun join() = thread.join()
}

private val proactorOfThread = ThreadLocal<Proactor?>()

internal actual var currentProactor: Proactor?
    get() = proactorOfThread.get()
    set(value) = proactorOfThread.set(value)
