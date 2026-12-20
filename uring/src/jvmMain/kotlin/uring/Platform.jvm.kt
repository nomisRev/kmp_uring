package uring

internal actual fun syscall6(n: Long, a: Long, b: Long, c: Long, d: Long, e: Long, f: Long): Long =
    Backend.syscall6(n, a, b, c, d, e, f)

internal actual val isX64: Boolean = when (System.getProperty("os.arch")) {
    "amd64", "x86_64" -> true
    "aarch64", "arm64" -> false
    else -> error("Unsupported CPU")
}.also { check(System.getProperty("os.name") == "Linux") { "io_uring requires Linux" } }

actual fun getByte(addr: Long): Byte = Backend.getByte(addr)
actual fun putByte(addr: Long, v: Byte) = Backend.putByte(addr, v)
actual fun getShort(addr: Long): Short = Backend.getShort(addr)
actual fun putShort(addr: Long, v: Short) = Backend.putShort(addr, v)
actual fun getInt(addr: Long): Int = Backend.getInt(addr)
actual fun putInt(addr: Long, v: Int) = Backend.putInt(addr, v)
actual fun getLong(addr: Long): Long = Backend.getLong(addr)
actual fun putLong(addr: Long, v: Long) = Backend.putLong(addr, v)

internal actual fun acquireInt(addr: Long): Int = Backend.acquireInt(addr)
internal actual fun releaseInt(addr: Long, v: Int) = Backend.releaseInt(addr, v)
internal actual fun releaseShort(addr: Long, v: Short) = Backend.releaseShort(addr, v)

actual fun copyMemory(src: Long, dst: Long, length: Int) = Backend.copyMemory(src, dst, length)
actual fun copyToNative(src: ByteArray, srcOffset: Int, dst: Long, length: Int) =
    Backend.copyToNative(src, srcOffset, dst, length)
actual fun copyFromNative(src: Long, dst: ByteArray, dstOffset: Int, length: Int) =
    Backend.copyFromNative(src, dst, dstOffset, length)

internal actual fun startThread(name: String, block: () -> Unit): ThreadHandle =
    ThreadHandle(Thread(block, name).apply { start() })

internal actual class ThreadHandle(private val thread: Thread) {
    actual fun join() = thread.join()
}

private val proactorOfThread = ThreadLocal<Proactor?>()

internal actual var currentProactor: Proactor?
    get() = proactorOfThread.get()
    set(value) = proactorOfThread.set(value)
