package uring

// The two things each platform supplies. Everything else - sockets, memory maps, rings - is a system call made from
// common code with the architecture's number.

/** A raw Linux system call: its result, or minus the errno. */
internal expect fun syscall6(n: Long, a: Long = 0, b: Long = 0, c: Long = 0, d: Long = 0, e: Long = 0, f: Long = 0): Long

internal expect val isX64: Boolean

// Native memory by address: plain loads and stores. The ring indices need no fences with SINGLE_ISSUER and
// DEFER_TASKRUN and no SQPOLL: the kernel touches the rings only inside this thread's own io_uring_enter.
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

/** Runs [block] on a new platform thread. */
internal expect fun startThread(name: String, block: () -> Unit): ThreadHandle

internal expect class ThreadHandle {
    fun join()
}

/** The proactor whose loop runs on the calling thread, if any: a thread-local. */
internal expect var currentProactor: Proactor?
