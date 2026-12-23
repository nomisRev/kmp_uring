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

internal actual val memoryChecked: Boolean = MemoryCheck.ON
internal actual fun memoryAllocated(address: Long, size: Long) = MemoryCheck.allocated(address, size)
internal actual fun memoryFreed(address: Long, size: Long) = MemoryCheck.freed(address, size)
internal actual fun memoryOpened(address: Long, size: Long, what: String) = MemoryCheck.opened(address, size, what)
internal actual fun memoryClosed(address: Long, size: Long, how: String) = MemoryCheck.closed(address, size, how)
internal actual fun memoryUsed(address: Long, size: Long, write: Boolean) =
    if (write) MemoryCheck.write(address, size) else MemoryCheck.read(address, size)
internal actual fun memoryPinned(address: Long, size: Long) = MemoryCheck.pin(address, size)
internal actual fun memoryUnpinned(address: Long, size: Long) = MemoryCheck.unpin(address, size)
internal actual fun memoryQuarantined(base: Long, size: Long) {
    val unmapped = MemoryCheck.quarantine(base, size) ?: return
    syscall6(Linux.SYS_MUNMAP, unmapped[0], unmapped[1])
}

internal actual fun startThread(name: String, block: () -> Unit) = Thread(block, name).start()

private val proactorOfThread = ThreadLocal<Proactor?>()

internal actual var currentProactor: Proactor?
    get() = proactorOfThread.get()
    set(value) = proactorOfThread.set(value)
