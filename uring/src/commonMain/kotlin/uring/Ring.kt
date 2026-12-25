package uring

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
    const val UNREGISTER_RING_FDS = 21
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
    private var cachedHead: Int
    private var overflow = 0L
    private var overflowCapacity = 0
    private var pending = 0
    private var first = 0
    private val params = Linux.allocate(4096)

    init {
        var opened = -1
        var mapped = 0L
        var bytes = 0L
        try {
            putInt(params + 4, entries * 4) // cq_entries
            putInt(params + 8, Uring.SETUP_SINGLE_ISSUER or Uring.SETUP_DEFER_TASKRUN or Uring.SETUP_SUBMIT_ALL or Uring.SETUP_CQSIZE)
            fd = Linux.check(syscall6(Linux.SYS_IO_URING_SETUP, entries.toLong(), params), "io_uring_setup").toInt()
            opened = fd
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
            mapped = ringMemory
            bytes = ringSize
            if (memoryChecked) memoryOpened(ringMemory, ringSize, "the submission and completion queues")
            sqesSize = sqEntries.toLong() * Uring.SQE_SIZE
            sqes = Linux.check(
                syscall6(Linux.SYS_MMAP, 0, sqesSize, Linux.PROT_RW, Linux.MAP_SHARED or Linux.MAP_POPULATE, fd.toLong(), Uring.OFF_SQES),
                "mmap of the SQEs",
            )
            if (memoryChecked) memoryOpened(sqes, sqesSize, "the SQEs")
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
            cachedHead = tail
        } catch (failure: Throwable) {
            if (mapped != 0L) Linux.unmap(mapped, bytes)
            if (opened >= 0) Linux.close(opened)
            Linux.free(params, 4096)
            throw failure
        }

        // Retain the update structure to undo this thread's registration on close.
        putLong(params, 0xFFFFFFFFL)
        putLong(params + 8, fd.toLong())
        if (syscall6(Linux.SYS_IO_URING_REGISTER, fd.toLong(), Uring.REGISTER_RING_FDS.toLong(), params, 1) == 1L) {
            enterFd = getInt(params)
            enterFlags = enterFlags or Uring.ENTER_REGISTERED_RING
        }
    }

    // Never overwrite an unconsumed SQE on EBUSY, EAGAIN or a short submit.
    // Once spilling, append in FIFO order until the real SQ has room again.
    private fun spill(): Long {
        if (first + pending == overflowCapacity && first > pending) {
            copyMemory(overflow + first * 64L, overflow, pending * 64)
            first = 0
        }
        if (first + pending == overflowCapacity) {
            check(overflowCapacity < (1 shl 24)) { "SQ overflow exceeds 1 GiB" }
            val capacity = maxOf(64, overflowCapacity * 2)
            val next = Linux.allocate(capacity * 64L)
            if (overflow != 0L) {
                copyMemory(overflow + first * 64L, next, pending * 64)
                Linux.free(overflow, overflowCapacity * 64L)
            }
            overflow = next
            overflowCapacity = capacity
            first = 0
        }
        return overflow + (first + pending++) * 64L
    }

    fun prepare(opcode: Byte, fd: Int, userData: Long): Long {
        if (tail - cachedHead == sqEntries && pending == 0) enter(0)
        val sqe = if (pending != 0 || tail - cachedHead == sqEntries) spill()
        else sqes + (tail++ and sqMask).toLong() * Uring.SQE_SIZE

        // Both targets are little-endian. Initialize each word once, including
        // the flags and ioprio between opcode and fd.
        putLong(sqe, (fd.toLong() shl 32) or opcode.toLong())
        putLong(sqe + 8, 0)
        putLong(sqe + 16, 0)
        putLong(sqe + 24, 0)
        putLong(sqe + 32, userData)
        putLong(sqe + 40, 0)
        putLong(sqe + 48, 0)
        putLong(sqe + 56, 0)
        return sqe
    }

    /** Submits what is queued and waits for [minComplete] completions. */
    fun enter(minComplete: Int) {
        while (pending > 0 && tail - cachedHead < sqEntries) {
            copyMemory(overflow + first++ * 64L, sqes + (tail and sqMask) * 64L, 64)
            tail++
            if (--pending == 0) first = 0
        }
        val toSubmit = tail - cachedHead
        if (toSubmit != 0) releaseInt(sqTail, tail)
        while (true) {
            val rc = syscall6(
                Linux.SYS_IO_URING_ENTER, enterFd.toLong(), toSubmit.toLong(),
                if (pending == 0) minComplete.toLong() else 0, enterFlags.toLong(),
            )
            if (rc == -Linux.EINTR.toLong()) continue
            if (toSubmit != 0) cachedHead = acquireInt(sqHead)
            if (rc >= 0 || rc == -Linux.EAGAIN.toLong() || rc == -Linux.EBUSY.toLong()) return
            throw UringException("io_uring_enter failed: errno ${-rc}")
        }
    }

    /** Calls [block] with each completion, then hands their slots back to the kernel. */
    inline fun drain(block: (userData: Long, res: Int, flags: Int) -> Unit): Int {
        var head = getInt(cqHead)
        val end = acquireInt(cqTail)
        val count = end - head
        while (head != end) {
            val cqe = cqes + (head and cqMask).toLong() * Uring.CQE_SIZE
            val userData = getLong(cqe)
            val res = getInt(cqe + 8)
            val flags = getInt(cqe + 12)
            head++
            block(userData, res, flags)
        }
        // Nested submits can spill if the CQ fills before we publish the batch.
        if (count != 0) releaseInt(cqHead, head)
        return count
    }

    fun close() {
        if (enterFlags and Uring.ENTER_REGISTERED_RING != 0) {
            putLong(params + 8, 0)
            syscall6(Linux.SYS_IO_URING_REGISTER, fd.toLong(), Uring.UNREGISTER_RING_FDS.toLong(), params, 1)
        }
        Linux.free(params, 4096)
        if (overflow != 0L) Linux.free(overflow, overflowCapacity * 64L)
        Linux.unmap(sqes, sqesSize)
        Linux.unmap(ringMemory, ringSize)
        Linux.close(fd)
    }
}

/**
 * A provided-buffer ring: [count] buffers of [size] bytes the kernel picks from for a recv, and that are handed back
 * with [recycle] once their bytes are read. A buffer's id is its index.
 */
internal class BufferRing(ring: Ring, val group: Int, val count: Int, val size: Int) {
    private val entries: Long
    val memory: Long
    private var tail = 0
    private var published = 0
    var available = 0
        private set

    init {
        val reg = Linux.allocate(4096)
        try {
            entries = Linux.allocate(count * 16L)
            try {
                memory = Linux.allocate(count.toLong() * size)
                putLong(reg, entries)
                putInt(reg + 8, count)
                putShort(reg + 12, group.toShort())
                val rc = syscall6(Linux.SYS_IO_URING_REGISTER, ring.fd.toLong(), Uring.REGISTER_PBUF_RING.toLong(), reg, 1)
                if (rc < 0) Linux.free(memory, count.toLong() * size)
                Linux.check(rc, "registering a buffer ring")
                // The kernel has the buffers until a completion hands one over (see selected).
                if (memoryChecked) memoryClosed(memory, count.toLong() * size, "lent to the kernel")
            } catch (failure: Throwable) {
                Linux.free(entries, count * 16L)
                throw failure
            }
        } finally {
            Linux.free(reg, 4096)
        }
        for (id in 0 until count) recycle(id)
    }

    fun close() {
        Linux.free(entries, count * 16L)
        Linux.free(memory, count.toLong() * size)
    }

    /** The kernel filled buffer [id] with [length] bytes: the code has them, until [recycle]. */
    fun selected(id: Int, length: Int) {
        available--
        if (memoryChecked) memoryOpened(address(id), length.toLong(), "receive buffer $id")
    }

    fun address(id: Int): Long = memory + id.toLong() * size

    fun recycle(id: Int) {
        if (memoryChecked) memoryClosed(address(id), size.toLong(), "recycled, lent to the kernel")
        val entry = entries + (tail and (count - 1)).toLong() * 16
        putLong(entry, address(id))
        putInt(entry + 8, size)
        putShort(entry + 12, id.toShort())
        tail++
        available++
    }

    // One release per batch, especially important across Kotlin/Native interop.
    fun publish() {
        if (tail == published) return
        releaseShort(entries + 14, tail.toShort())
        published = tail
    }
}
