package uring

// The two things each platform supplies. Everything else - sockets, memory maps, rings - is a system call made from
// common code with the architecture's number.

/** A raw Linux system call: its result, or minus the errno. */
internal expect fun syscall6(n: Long, a: Long = 0, b: Long = 0, c: Long = 0, d: Long = 0, e: Long = 0, f: Long = 0): Long

internal expect val isX64: Boolean

// Aligned kernel-shared indices. Payload accesses below may be unaligned.
internal expect fun acquireInt(addr: Long): Int
internal expect fun releaseInt(addr: Long, v: Int)
internal expect fun releaseShort(addr: Long, v: Short)

expect fun getByte(addr: Long): Byte
expect fun putByte(addr: Long, v: Byte)
expect fun getShort(addr: Long): Short
expect fun putShort(addr: Long, v: Short)
expect fun getInt(addr: Long): Int
expect fun putInt(addr: Long, v: Int)
expect fun getLong(addr: Long): Long
expect fun putLong(addr: Long, v: Long)

/** Copies between native addresses; the ranges may overlap. */
expect fun copyMemory(src: Long, dst: Long, length: Int)
expect fun copyToNative(src: ByteArray, srcOffset: Int, dst: Long, length: Int)
expect fun copyFromNative(src: Long, dst: ByteArray, dstOffset: Int, length: Int)

// Checked memory, for the checks (MemoryCheck on the JVM): what of native memory the code may use, so that each access
// and each range handed to the kernel or OpenSSL can be checked against it. Native never checks: these do nothing.
internal expect val memoryChecked: Boolean
internal expect fun memoryAllocated(address: Long, size: Long)
internal expect fun memoryFreed(address: Long, size: Long)
/** [size] bytes at [address] may be used from now on, as [what]. */
internal expect fun memoryOpened(address: Long, size: Long, what: String)
/** What is open within [size] bytes at [address] may no longer be used: [how] says why. */
internal expect fun memoryClosed(address: Long, size: Long, how: String)
/** The kernel or OpenSSL reads, or writes, [size] bytes at [address] for the code. */
internal expect fun memoryUsed(address: Long, size: Long, write: Boolean)
/** A send reads [size] bytes at [address] until it completes: they may be neither written nor freed meanwhile. */
internal expect fun memoryPinned(address: Long, size: Long)
internal expect fun memoryUnpinned(address: Long, size: Long)
/** A freed allocation's reservation, [size] bytes at [base]: unmapped once enough others are freed after it. */
internal expect fun memoryQuarantined(base: Long, size: Long)

/** Runs [block] on a new platform thread. */
internal expect fun startThread(name: String, block: () -> Unit)

/** The proactor whose loop runs on the calling thread, if any: a thread-local. */
internal expect var currentProactor: Proactor?
