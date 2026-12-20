@file:OptIn(UnsafeWasmMemoryApi::class, ExperimentalWasmInterop::class)

package bench

import kotlin.wasm.ExperimentalWasmInterop
import kotlin.wasm.WasmExport
import kotlin.wasm.WasmImport
import kotlin.wasm.unsafe.MemoryAllocator
import kotlin.wasm.unsafe.Pointer
import kotlin.wasm.unsafe.UnsafeWasmMemoryApi
import kotlin.wasm.unsafe.withScopedMemoryAllocator
import kronos.glyph11.Glyph11
import kronos.glyph11.HttpParseException
import kronos.glyph11.RequestHead

// The workload of shared/src/bench/Workload.kt on WASI preview 1 sockets: one thread, as WASI has none, and one
// poll_oneoff per turn of the loop over the listener and every connection. The host (wasmtime) owns the sockets and
// waits on them with its own poller; nothing here reaches io_uring.
//
//   wasmtime run -W gc=y,function-references=y,exceptions=y -S tcplisten=0.0.0.0:8080 --invoke serve wasm-app.wasm

@WasmImport("wasi_snapshot_preview1", "poll_oneoff")
private external fun pollOneoff(subscriptions: Int, events: Int, count: Int, eventCount: Int): Int

@WasmImport("wasi_snapshot_preview1", "sock_accept")
private external fun sockAccept(fd: Int, flags: Int, newFd: Int): Int

@WasmImport("wasi_snapshot_preview1", "sock_recv")
private external fun sockRecv(fd: Int, iovs: Int, iovCount: Int, flags: Int, length: Int, outFlags: Int): Int

@WasmImport("wasi_snapshot_preview1", "sock_send")
private external fun sockSend(fd: Int, iovs: Int, iovCount: Int, flags: Int, length: Int): Int

@WasmImport("wasi_snapshot_preview1", "fd_close")
private external fun fdClose(fd: Int): Int

private const val LISTENER = 3 // the first preopen, after stdin, stdout and stderr
private const val SUCCESS = 0
private const val EAGAIN = 6
private const val FDFLAGS_NONBLOCK = 4
private const val EVENT_FD_READ = 1
private const val EVENT_FD_WRITE = 2
private const val SUBSCRIPTION_SIZE = 48
private const val EVENT_SIZE = 32
private const val MAX_CONNECTIONS = 4096
private const val NET_BUFFER = 64 * 1024

private val Pointer.int: Int get() = address.toInt()

private class Connection(val fd: Int) {
    val input = ByteArray(8192)
    var used = 0
    var output = ByteArray(16 * 1024)
    var outputLength = 0
    var sent = 0
    var closed = false

    val pending: Boolean get() = sent < outputLength

    fun write(bytes: ByteArray) {
        if (outputLength + bytes.size > output.size) output = output.copyOf(maxOf(output.size * 2, outputLength + bytes.size))
        bytes.copyInto(output, outputLength)
        outputLength += bytes.size
    }
}

private class Loop(allocator: MemoryAllocator) {
    private val subscriptions = allocator.allocate(SUBSCRIPTION_SIZE * (MAX_CONNECTIONS + 1))
    private val events = allocator.allocate(EVENT_SIZE * (MAX_CONNECTIONS + 1))
    private val results = allocator.allocate(16)
    private val iov = allocator.allocate(8)
    private val net = allocator.allocate(NET_BUFFER)
    private val connections = ArrayList<Connection>()
    private val head = RequestHead()

    fun run() {
        while (true) {
            var count = 0
            fun subscribe(userdata: Long, type: Int, fd: Int) {
                val at = subscriptions + SUBSCRIPTION_SIZE * count++
                for (i in 0 until SUBSCRIPTION_SIZE step 8) (at + i).storeLong(0)
                at.storeLong(userdata)
                (at + 8).storeByte(type.toByte())
                (at + 16).storeInt(fd)
            }
            if (connections.size < MAX_CONNECTIONS) subscribe(-1, EVENT_FD_READ, LISTENER)
            for (i in connections.indices) {
                val c = connections[i]
                subscribe(i.toLong(), if (c.pending) EVENT_FD_WRITE else EVENT_FD_READ, c.fd)
            }
            check(pollOneoff(subscriptions.int, events.int, count, results.int) == SUCCESS)
            val ready = results.loadInt()
            for (e in 0 until ready) {
                val at = events + EVENT_SIZE * e
                val userdata = at.loadLong()
                val error = (at + 8).loadShort().toInt()
                if (userdata == -1L) acceptAll()
                else {
                    val c = connections[userdata.toInt()]
                    when {
                        error != 0 -> c.closed = true
                        c.pending -> send(c)
                        else -> receive(c)
                    }
                }
            }
            if (connections.any { it.closed }) {
                connections.removeAll { c -> c.closed.also { if (it) fdClose(c.fd) } }
            }
        }
    }

    private fun acceptAll() {
        while (connections.size < MAX_CONNECTIONS) {
            when (val rc = sockAccept(LISTENER, FDFLAGS_NONBLOCK, results.int)) {
                SUCCESS -> connections += Connection(results.loadInt())
                EAGAIN -> return
                else -> error("sock_accept: errno $rc")
            }
        }
    }

    private fun receive(c: Connection) {
        iov.storeInt(net.int)
        (iov + 4).storeInt(NET_BUFFER)
        when (sockRecv(c.fd, iov.int, 1, 0, results.int, (results + 4).int)) {
            SUCCESS -> {}
            EAGAIN -> return
            else -> { c.closed = true; return }
        }
        val length = results.loadInt()
        if (length == 0) { c.closed = true; return }
        var off = 0
        while (off < length) {
            val count = minOf(c.input.size - c.used, length - off)
            // Linear memory to a GC array, a byte at a time: Kotlin/Wasm has no bulk copy between the two.
            for (i in 0 until count) c.input[c.used + i] = (net + off + i).loadByte()
            c.used += count
            off += count
            var start = 0
            while (start < c.used) {
                val consumed = try {
                    Glyph11.parse(c.input, start, c.used - start, head)
                } catch (_: HttpParseException) {
                    c.write(BAD_REQUEST); send(c); c.closed = true; return
                }
                if (consumed == 0) break
                respond(c.input, head.pathStart, head.pathLength) { c.write(it) }
                start += consumed
            }
            if (start == 0 && c.used == c.input.size) {
                c.write(BAD_REQUEST); send(c); c.closed = true; return
            }
            c.input.copyInto(c.input, 0, start, c.used)
            c.used -= start
        }
        send(c)
    }

    private fun send(c: Connection) {
        while (c.pending) {
            val count = minOf(NET_BUFFER, c.outputLength - c.sent)
            for (i in 0 until count) (net + i).storeByte(c.output[c.sent + i])
            iov.storeInt(net.int)
            (iov + 4).storeInt(count)
            when (sockSend(c.fd, iov.int, 1, 0, results.int)) {
                SUCCESS -> c.sent += results.loadInt()
                EAGAIN -> return
                else -> { c.closed = true; return }
            }
        }
        c.sent = 0
        c.outputLength = 0
    }
}

fun main() {}

@WasmExport
fun serve() {
    println("wasm-wasi: 1 thread on the preopened listener")
    withScopedMemoryAllocator { Loop(it).run() }
}
