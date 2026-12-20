package uring

// One io_uring instance, owned by one thread: SINGLE_ISSUER | DEFER_TASKRUN, so completions are posted only inside
// that thread's io_uring_enter and the rings need no fences (see Platform.kt).

internal object Uring {
    // Setup flags.
    const val SETUP_CQSIZE = 1 shl 3
    const val SETUP_SUBMIT_ALL = 1 shl 7
    const val SETUP_SINGLE_ISSUER = 1 shl 12
    const val SETUP_DEFER_TASKRUN = 1 shl 13
    const val FEAT_SINGLE_MMAP = 1

    // Enter flags.
    const val ENTER_GETEVENTS = 1
    const val ENTER_REGISTERED_RING = 16

    // Register opcodes.
    const val REGISTER_RING_FDS = 20
    const val REGISTER_PBUF_RING = 22

    // Opcodes.
    const val OP_NOP: Byte = 0
    const val OP_TIMEOUT: Byte = 11
    const val OP_TIMEOUT_REMOVE: Byte = 12
    const val OP_ACCEPT: Byte = 13
    const val OP_ASYNC_CANCEL: Byte = 14
    const val OP_CLOSE: Byte = 19
    const val OP_READ: Byte = 22
    const val OP_SEND: Byte = 26
    const val OP_RECV: Byte = 27

    // SQE flags.
    const val SQE_BUFFER_SELECT: Byte = 32
    const val SQE_CQE_SKIP_SUCCESS: Byte = 64

    // ioprio bits of accept and recv.
    const val ACCEPT_MULTISHOT: Short = 1
    const val RECV_MULTISHOT: Short = 2

    // CQE flags.
    const val CQE_F_BUFFER = 1
    const val CQE_F_MORE = 2
    const val CQE_BUFFER_SHIFT = 16

    const val SQE_SIZE = 64
    const val CQE_SIZE = 16
    const val OFF_SQES = 0x10000000L
}

internal class Ring(entries: Int) {
    val fd: Int
    private var enterFd: Int
    private var enterFlags = Uring.ENTER_GETEVENTS

    private val ringMemory: Long
    private val ringSize: Long
    private val sqes: Long
    private val sqesSize: Long

    private val sqHead: Long
    private val sqTail: Long
    private val sqMask: Int
    private val sqEntries: Int
    internal val cqHead: Long
    internal val cqTail: Long
    internal val cqMask: Int
    internal val cqes: Long

    // Our copy of the SQ tail; published to the kernel just before io_uring_enter.
    private var tail: Int
    private var submitted: Int

    init {
        val params = Linux.allocate(4096)
        putInt(params + 4, entries * 4) // cq_entries
        putInt(params + 8, Uring.SETUP_SINGLE_ISSUER or Uring.SETUP_DEFER_TASKRUN or Uring.SETUP_SUBMIT_ALL or Uring.SETUP_CQSIZE)
        fd = Linux.check(syscall6(Linux.SYS_IO_URING_SETUP, entries.toLong(), params), "io_uring_setup").toInt()
        enterFd = fd
        check(getInt(params + 20) and Uring.FEAT_SINGLE_MMAP != 0) { "the kernel lacks IORING_FEAT_SINGLE_MMAP" }
        sqEntries = getInt(params)
        val cqEntries = getInt(params + 4)
        val sqOff = params + 40
        val cqOff = params + 80
        val sqArray = getInt(sqOff + 24)
        val sqRingSize = sqArray + sqEntries * 4L
        val cqRingSize = getInt(cqOff + 20) + cqEntries.toLong() * Uring.CQE_SIZE
        ringSize = maxOf(sqRingSize, cqRingSize)
        ringMemory = Linux.check(
            syscall6(Linux.SYS_MMAP, 0, ringSize, Linux.PROT_RW, Linux.MAP_SHARED or Linux.MAP_POPULATE, fd.toLong(), 0),
            "mmap of the rings",
        )
        sqesSize = sqEntries.toLong() * Uring.SQE_SIZE
        sqes = Linux.check(
            syscall6(Linux.SYS_MMAP, 0, sqesSize, Linux.PROT_RW, Linux.MAP_SHARED or Linux.MAP_POPULATE, fd.toLong(), Uring.OFF_SQES),
            "mmap of the SQEs",
        )
        sqHead = ringMemory + getInt(sqOff)
        sqTail = ringMemory + getInt(sqOff + 4)
        sqMask = getInt(ringMemory + getInt(sqOff + 8))
        cqHead = ringMemory + getInt(cqOff)
        cqTail = ringMemory + getInt(cqOff + 4)
        cqMask = getInt(ringMemory + getInt(cqOff + 8))
        cqes = ringMemory + getInt(cqOff + 20)
        // The index array maps slot i to SQE i once and for all.
        for (i in 0 until sqEntries) putInt(ringMemory + sqArray + 4L * i, i)
        tail = getInt(sqTail)
        submitted = tail
        Linux.free(params, 4096)

        // A registered ring fd saves the kernel a file lookup on every enter.
        val update = Linux.allocate(4096)
        putInt(update, -1)
        putLong(update + 8, fd.toLong())
        if (syscall6(Linux.SYS_IO_URING_REGISTER, fd.toLong(), Uring.REGISTER_RING_FDS.toLong(), update, 1) == 1L) {
            enterFd = getInt(update)
            enterFlags = enterFlags or Uring.ENTER_REGISTERED_RING
        }
        Linux.free(update, 4096)
    }

    /** A zeroed SQE to fill; submits what is queued first when the ring is full. */
    fun sqe(): Long {
        if (tail - getInt(sqHead) == sqEntries) enter(0)
        val sqe = sqes + (tail and sqMask).toLong() * Uring.SQE_SIZE
        tail++
        for (i in 0 until Uring.SQE_SIZE step 8) putLong(sqe + i, 0)
        return sqe
    }

    fun prepare(opcode: Byte, fd: Int, userData: Long): Long {
        val sqe = sqe()
        putByte(sqe, opcode)
        putInt(sqe + 4, fd)
        putLong(sqe + 32, userData)
        return sqe
    }

    /** Submits what is queued and waits for [minComplete] completions. */
    fun enter(minComplete: Int) {
        putInt(sqTail, tail)
        while (true) {
            val toSubmit = tail - submitted
            val rc = syscall6(
                Linux.SYS_IO_URING_ENTER, enterFd.toLong(), toSubmit.toLong(), minComplete.toLong(),
                enterFlags.toLong(), 0, 0,
            )
            if (rc >= 0) {
                submitted += rc.toInt()
                return
            }
            when (-rc.toInt()) {
                Linux.EINTR -> continue
                Linux.EAGAIN, Linux.EBUSY -> return // the CQ is full: reap first
                else -> throw UringException("io_uring_enter failed: errno ${-rc}")
            }
        }
    }

    /** Calls [block] with each completion, then hands their slots back to the kernel. */
    inline fun drain(block: (userData: Long, res: Int, flags: Int) -> Unit): Int {
        var head = getInt(cqHead)
        val end = getInt(cqTail)
        val count = end - head
        while (head != end) {
            val cqe = cqes + (head and cqMask).toLong() * Uring.CQE_SIZE
            val userData = getLong(cqe)
            val res = getInt(cqe + 8)
            val flags = getInt(cqe + 12)
            head++
            // Hand the slot back before running the block, which may enter the ring itself.
            putInt(cqHead, head)
            block(userData, res, flags)
        }
        return count
    }

    fun close() {
        Linux.free(sqes, sqesSize)
        Linux.free(ringMemory, ringSize)
        Linux.close(fd)
    }
}

/**
 * A provided-buffer ring: [count] buffers of [size] bytes the kernel picks from for a recv, and that are handed back
 * with [recycle] once their bytes are read. A buffer's id is its index.
 */
internal class BufferRing(ring: Ring, val group: Int, val count: Int, val size: Int) {
    private val entries: Long = Linux.allocate(count * 16L)
    val memory: Long = Linux.allocate(count.toLong() * size)
    private var tail = 0

    init {
        require(count and (count - 1) == 0 && count <= 32768) { "count must be a power of two up to 32768" }
        val reg = Linux.allocate(4096)
        putLong(reg, entries)
        putInt(reg + 8, count)
        putShort(reg + 12, group.toShort())
        Linux.check(syscall6(Linux.SYS_IO_URING_REGISTER, ring.fd.toLong(), Uring.REGISTER_PBUF_RING.toLong(), reg, 1), "registering a buffer ring")
        Linux.free(reg, 4096)
        for (id in 0 until count) recycle(id)
    }

    fun address(id: Int): Long = memory + id.toLong() * size

    fun recycle(id: Int) {
        val entry = entries + (tail and (count - 1)).toLong() * 16
        putLong(entry, address(id))
        putInt(entry + 8, size)
        putShort(entry + 12, id.toShort())
        tail++
        // The ring's tail is the reserved field of entry 0.
        putShort(entries + 14, tail.toShort())
    }
}
