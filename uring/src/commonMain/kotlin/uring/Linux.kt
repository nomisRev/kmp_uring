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
    val SYS_SETSOCKOPT = nr(208, 54)
    val SYS_SHUTDOWN = nr(210, 48)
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
    const val ETIME = 62
    const val ENOBUFS = 105
    const val ECANCELED = 125

    const val AF_INET = 2L
    const val SOCK_STREAM = 1L
    const val SOCK_CLOEXEC = 0x80000L
    const val SOL_SOCKET = 1L
    const val SO_REUSEADDR = 2L
    const val SO_REUSEPORT = 15L
    const val IPPROTO_TCP = 6L
    const val TCP_NODELAY = 1L
    const val SHUT_RDWR = 2L

    const val PROT_RW = 3L
    const val MAP_SHARED = 1L
    const val MAP_PRIVATE = 2L
    const val MAP_ANONYMOUS = 0x20L
    const val MAP_POPULATE = 0x8000L

    fun check(rc: Long, what: String): Long {
        if (rc < 0) throw UringException("$what failed: errno ${-rc}")
        return rc
    }

    /** Anonymous, zeroed, page-aligned memory. */
    fun allocate(size: Long): Long =
        check(syscall6(SYS_MMAP, 0, size, PROT_RW, MAP_PRIVATE or MAP_ANONYMOUS or MAP_POPULATE, -1, 0), "mmap")

    fun free(addr: Long, size: Long) {
        syscall6(SYS_MUNMAP, addr, size)
    }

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

    /** A TCP listener on every IPv4 address, with SO_REUSEPORT so that each ring has one of its own. */
    fun listen(port: Int, backlog: Int): Int {
        val fd = check(syscall6(SYS_SOCKET, AF_INET, SOCK_STREAM or SOCK_CLOEXEC, 0), "socket").toInt()
        var scratch = 0L
        try {
            scratch = allocate(4096)
            putInt(scratch, 1)
            for ([level, option] in listOf(SOL_SOCKET to SO_REUSEADDR, SOL_SOCKET to SO_REUSEPORT, IPPROTO_TCP to TCP_NODELAY)) {
                check(syscall6(SYS_SETSOCKOPT, fd.toLong(), level, option, scratch, 4), "setsockopt")
            }
            val addr = scratch + 64
            putShort(addr, AF_INET.toShort())
            putShort(addr + 2, (((port and 0xFF) shl 8) or ((port shr 8) and 0xFF)).toShort())
            putInt(addr + 4, 0)
            putLong(addr + 8, 0)
            check(syscall6(SYS_BIND, fd.toLong(), addr, 16), "bind to port $port")
            check(syscall6(SYS_LISTEN, fd.toLong(), backlog.toLong()), "listen")
        } catch (failure: Throwable) {
            close(fd)
            throw failure
        } finally {
            if (scratch != 0L) free(scratch, 4096)
        }
        return fd
    }
}

class UringException(message: String) : RuntimeException(message)

/** Page-aligned native memory outside the heap, from mmap. */
object NativeMemory {
    fun allocate(size: Long): Long = Linux.allocate(size)
    fun free(address: Long, size: Long) = Linux.free(address, size)
}
