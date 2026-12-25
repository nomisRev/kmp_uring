package uring

// Linux system calls by number, for arm64 (the generic table) and x86-64, and the constants they take.
internal object Linux {
    private fun nr(arm64: Int, x64: Int): Long = (if (isX64) x64 else arm64).toLong()

    const val SYS_IO_URING_SETUP = 425L
    const val SYS_IO_URING_ENTER = 426L
    const val SYS_IO_URING_REGISTER = 427L
    val SYS_SOCKET = nr(198, 41)
    val SYS_BIND = nr(200, 49)
    val SYS_LISTEN = nr(201, 50)
    val SYS_GETSOCKNAME = nr(204, 51)
    val SYS_SETSOCKOPT = nr(208, 54)
    val SYS_SHUTDOWN = nr(210, 48)
    val SYS_IOCTL = nr(29, 16)
    val SYS_CLOSE = nr(57, 3)
    val SYS_WRITE = nr(64, 1)
    val SYS_MMAP = nr(222, 9)
    val SYS_MUNMAP = nr(215, 11)
    val SYS_EVENTFD2 = nr(19, 290)
    val SYS_SCHED_SETAFFINITY = nr(122, 203)
    val SYS_SCHED_GETAFFINITY = nr(123, 204)

    const val EINTR = 4
    const val EAGAIN = 11
    const val EBUSY = 16
    const val EPIPE = 32
    const val ETIME = 62
    const val EADDRINUSE = 98
    const val ENETUNREACH = 101
    const val ECONNRESET = 104
    const val ENOBUFS = 105
    const val ETIMEDOUT = 110
    const val EHOSTUNREACH = 113
    const val ECANCELED = 125

    const val AF_INET = 2L
    const val SOCK_STREAM = 1L
    const val SOCK_CLOEXEC = 0x80000L
    const val SOL_SOCKET = 1L
    const val SO_REUSEADDR = 2L
    const val SO_REUSEPORT = 15L
    const val IPPROTO_TCP = 6L
    const val TCP_NODELAY = 1L
    const val SHUT_WR = 1L
    const val SHUT_RDWR = 2L
    const val SIOCOUTQ = 0x5411L

    const val PROT_NONE = 0L
    const val PROT_RW = 3L
    const val MAP_FIXED = 0x10L
    const val MAP_NORESERVE = 0x4000L
    const val MAP_SHARED = 1L
    const val MAP_PRIVATE = 2L
    const val MAP_ANONYMOUS = 0x20L
    const val MAP_POPULATE = 0x8000L

    fun check(rc: Long, what: String): Long {
        if (rc < 0) throw UringException("$what failed: errno ${-rc}")
        return rc
    }

    /** Anonymous, zeroed, page-aligned memory. */
    fun allocate(size: Long): Long {
        if (!memoryChecked) return check(syscall6(SYS_MMAP, 0, size, PROT_RW, MAP_PRIVATE or MAP_ANONYMOUS or MAP_POPULATE, -1, 0), "mmap")
        // Between guards that nothing maps, so that an access past either end finds no memory, the kernel's too.
        val reserved = guarded(size)
        val base = check(syscall6(SYS_MMAP, 0, reserved, PROT_NONE, MAP_PRIVATE or MAP_ANONYMOUS or MAP_NORESERVE, -1, 0), "mmap")
        val address = base + GUARD
        val rc = syscall6(SYS_MMAP, address, size, PROT_RW, MAP_PRIVATE or MAP_ANONYMOUS or MAP_POPULATE or MAP_FIXED, -1, 0)
        if (rc < 0) syscall6(SYS_MUNMAP, base, reserved)
        check(rc, "mmap")
        memoryAllocated(address, size)
        return address
    }

    /** Gives back what [allocate] gave, with its size. */
    fun free(addr: Long, size: Long) {
        if (!memoryChecked) {
            syscall6(SYS_MUNMAP, addr, size)
            return
        }
        memoryFreed(addr, size)
        // Its pages go, and its addresses stay taken for a while: what still points there finds no memory.
        val reserved = guarded(size)
        check(syscall6(SYS_MMAP, addr - GUARD, reserved, PROT_NONE, MAP_PRIVATE or MAP_ANONYMOUS or MAP_NORESERVE or MAP_FIXED, -1, 0), "mmap")
        memoryQuarantined(addr - GUARD, reserved)
    }

    /** Unmaps what was mapped otherwise than by [allocate], as the ring's queues. */
    fun unmap(addr: Long, size: Long) {
        if (memoryChecked) memoryClosed(addr, size, "unmapped")
        syscall6(SYS_MUNMAP, addr, size)
    }

    // A guard is a multiple of every page size, so that what it guards stays page-aligned.
    private const val GUARD = 65536L

    private fun guarded(size: Long) = GUARD + (size + GUARD - 1) / GUARD * GUARD + GUARD

    fun close(fd: Int) {
        syscall6(SYS_CLOSE, fd.toLong())
    }

    /** Pins the calling thread to the [index]-th CPU it may run on; false when there are fewer. */
    fun pinToAllowedCpu(index: Int): Boolean {
        val mask = allocate(4096)
        try {
            check(syscall6(SYS_SCHED_GETAFFINITY, 0, 128, mask), "sched_getaffinity")
            var seen = 0
            for (cpu in 0 until 1024) {
                if ((getByte(mask + cpu / 8).toInt() shr (cpu % 8)) and 1 == 0) continue
                if (seen++ == index) {
                    for (i in 0 until 128 step 8) putLong(mask + i, 0)
                    putByte(mask + cpu / 8, (1 shl (cpu % 8)).toByte())
                    check(syscall6(SYS_SCHED_SETAFFINITY, 0, 128, mask), "sched_setaffinity")
                    return true
                }
            }
            return false
        } finally {
            free(mask, 4096)
        }
    }

    /**
     * [count] TCP listeners on every IPv4 address, one for each ring, all on [port] or on the free port that 0 asks for.
     * SO_REUSEPORT lets them share it. The first one takes the option only once it listens, and it cannot listen when
     * somebody else listens there, or does so first while both are bound. So two servers that start at once do not
     * share the port. Another socket of this user that sets the option itself still can.
     */
    fun listen(port: Int, backlog: Int, count: Int): IntArray {
        val fds = IntArray(count) { -1 }
        val scratch = allocate(4096)
        try {
            putInt(scratch, 1)
            var bound = port
            for (i in 0 until count) {
                fds[i] = bind(bound, shared = i > 0, scratch)
                val listening = syscall6(SYS_LISTEN, fds[i].toLong(), backlog.toLong())
                if (listening == -EADDRINUSE.toLong()) throw PortTakenException("port $bound is in use")
                check(listening, "listen")
                if (i == 0 && count > 1) check(syscall6(SYS_SETSOCKOPT, fds[0].toLong(), SOL_SOCKET, SO_REUSEPORT, scratch, 4), "setsockopt")
                bound = portOf(fds[i])
            }
            return fds
        } catch (failure: Throwable) {
            for (fd in fds) if (fd >= 0) close(fd)
            throw failure
        } finally {
            free(scratch, 4096)
        }
    }

    fun portOf(fd: Int): Int {
        val scratch = allocate(4096)
        try {
            putInt(scratch, 16)
            check(syscall6(SYS_GETSOCKNAME, fd.toLong(), scratch + 64, scratch), "getsockname")
            return ((getByte(scratch + 66).toInt() and 0xFF) shl 8) or (getByte(scratch + 67).toInt() and 0xFF)
        } finally {
            free(scratch, 4096)
        }
    }

    // [scratch] holds the int 1 at 0, and room for an address at 64.
    private fun bind(port: Int, shared: Boolean, scratch: Long): Int {
        val fd = check(syscall6(SYS_SOCKET, AF_INET, SOCK_STREAM or SOCK_CLOEXEC, 0), "socket").toInt()
        try {
            for ([level, option] in listOf(SOL_SOCKET to SO_REUSEADDR, SOL_SOCKET to SO_REUSEPORT, IPPROTO_TCP to TCP_NODELAY)) {
                if (option == SO_REUSEPORT && !shared) continue
                check(syscall6(SYS_SETSOCKOPT, fd.toLong(), level, option, scratch, 4), "setsockopt")
            }
            val addr = scratch + 64
            putShort(addr, AF_INET.toShort())
            putShort(addr + 2, (((port and 0xFF) shl 8) or ((port shr 8) and 0xFF)).toShort())
            putInt(addr + 4, 0)
            putLong(addr + 8, 0)
            val bound = syscall6(SYS_BIND, fd.toLong(), addr, 16)
            if (bound == -EADDRINUSE.toLong()) throw PortTakenException("port $port is in use")
            check(bound, "bind to port $port")
        } catch (failure: Throwable) {
            close(fd)
            throw failure
        }
        return fd
    }
}

open class UringException(message: String) : RuntimeException(message)

/** Somebody else listens on the port that a [Server] was to start on. */
class PortTakenException(message: String) : UringException(message)

/** The peer reset the connection or can no longer be reached. A handler that ends with it is not reported. */
open class PeerGoneException(message: String) : UringException(message)

/** The peer broke the TLS protocol, or OpenSSL failed on what it sent. Not reported either. */
class TlsException(message: String) : PeerGoneException(message)

internal fun ioFailure(what: String, errno: Int): UringException {
    val message = "$what failed: errno $errno"
    return when (errno) {
        Linux.ECONNRESET, Linux.EPIPE, Linux.ETIMEDOUT, Linux.EHOSTUNREACH, Linux.ENETUNREACH -> PeerGoneException(message)
        else -> UringException(message)
    }
}

/** Page-aligned native memory outside the heap, from mmap. */
object NativeMemory {
    fun allocate(size: Long): Long = Linux.allocate(size)
    fun free(address: Long, size: Long) = Linux.free(address, size)

    /**
     * Whether this process checks its native memory: on the JVM with `-During.checkMemory=true`, for the checks. A pool
     * then frees what it is given back, so that a use after the release is caught.
     */
    val checked: Boolean get() = memoryChecked
}
