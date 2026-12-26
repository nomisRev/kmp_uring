package uring.http

import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.time.Duration
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.handleCoroutineException
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import uring.NativeMemory
import uring.TcpConnection
import uring.copyMemory
import uring.copyToNative
import uring.getByte
import uring.putByte

// HTTP/2 (RFC 9113) in cleartext, for a client that knows the server speaks it and starts with the preface (3.3).

private val PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".encodeToByteArray()

internal val PREFACE_LENGTH = PREFACE.size

/**
 * How many of the [length] bytes at [address] go on with the preface after the [matched] bytes of it that came before
 * them: as many as it has left, or all of them. -1 when they differ, and this is not HTTP/2.
 */
internal fun prefaceMatched(address: Long, length: Int, matched: Int): Int {
    val n = minOf(length, PREFACE.size - matched)
    for (i in 0 until n) if (getByte(address + i) != PREFACE[matched + i]) return -1
    return n
}

/** Copies the first [length] bytes of the preface to [address]: those an HTTP/1.1 request turned out to start with. */
internal fun copyPreface(address: Long, length: Int) = copyToNative(PREFACE, 0, address, length)

/** Serves HTTP/2 on this connection until it ends. Its first [preface] bytes, the start of the preface, are read. */
@PublishedApi
internal suspend fun TcpConnection.serveHttp2(
    preface: Int,
    timeouts: HttpTimeouts,
    maxBody: Long,
    handler: suspend (HttpRequest, HttpResponse) -> Unit,
) {
    Http2Connection(this, handler, currentCoroutineContext(), preface, timeouts, maxBody).serve()
}

// Frame types (6), flags, settings (6.5.2) and error codes (7).
private const val DATA = 0
private const val HEADERS = 1
private const val PRIORITY = 2
private const val RST_STREAM = 3
private const val SETTINGS = 4
private const val PUSH_PROMISE = 5
private const val PING = 6
private const val GOAWAY = 7
private const val WINDOW_UPDATE = 8
private const val CONTINUATION = 9

private const val END_STREAM = 0x1
private const val ACK = 0x1
private const val END_HEADERS = 0x4
private const val PADDED = 0x8
private const val PRIORITY_FLAG = 0x20

private const val ENABLE_PUSH = 0x2
private const val MAX_CONCURRENT_STREAMS = 0x3
private const val INITIAL_WINDOW_SIZE = 0x4
private const val MAX_FRAME_SIZE = 0x5

private const val NO_ERROR = 0x0
private const val PROTOCOL_ERROR = 0x1
private const val INTERNAL_ERROR = 0x2
private const val FLOW_CONTROL_ERROR = 0x3
private const val STREAM_CLOSED = 0x5
private const val FRAME_SIZE_ERROR = 0x6
private const val REFUSED_STREAM = 0x7
private const val CANCEL = 0x8
private const val COMPRESSION_ERROR = 0x9
private const val ENHANCE_YOUR_CALM = 0xb

private const val FRAME_HEADER = 9
private const val MAX_FRAME = 16384 // SETTINGS_MAX_FRAME_SIZE, left at its default
private const val DEFAULT_WINDOW = 65535L
private const val MAX_WINDOW = 0x7FFFFFFFL
private const val MAX_STREAMS = 100
private const val MAX_BLOCK = 64 * 1024 // a header block, compressed, across its CONTINUATION frames
private const val CARRY_START = 4096 // what holds a frame split across chunks at first, a page
private const val MAX_BACKLOG = 256 * 1024 // output that waits for the peer before input is read again
private const val SIDE_KEPT = 16384 // what a connection keeps of the buffer for output written while it sends
private const val SIDE_MAX = MAX_BACKLOG + 65536 // what that buffer doubles to at most, past which it grows by need
// Frames that answer the client's (SETTINGS and PING acknowledgements, RST_STREAM) in the output that waits for the
// client: past this many when the output is full, the client floods the connection with frames that need them, and the
// connection ends (CVE-2019-9512, 9514 and 9515). Go's server has the same limit.
private const val MAX_QUEUED_CONTROL = 10_000
private const val IDLE_KEPT = 4 // streams a connection keeps for the next ones once it has none open
// Chunks read one after the other before the reader lets the ring's other connections go first: input that has queued
// up, as from a client that floods, is not all handled in one turn of the ring, while new connections wait.
private const val CHUNKS_A_TURN = 4
private const val CONNECTION_WINDOW = MAX_STREAMS * DEFAULT_WINDOW // as much as all streams may keep at once
private const val REFUND_AT = 16384 // what a handler reads of a body before the windows are opened by as much
private const val CHUNK = 16384 // what a stream keeps of a body is taken in chunks of this size, as DATA comes
private const val FREE_CHUNKS = 4 // chunks a connection keeps for its streams' next bodies
private const val MAX_STREAM_WINDOW = (1L shl 24) - 1 // what a stream's window grows to at most, 16 MiB
private const val MAX_GROWTH = 1L shl 24 // what the windows of a connection's streams grow by at most in all
private const val PROBE = 0x75726E67 // "urng", the first half of the PING that measures a round trip

private val METHOD = ":method".encodeToByteArray()
private val SCHEME = ":scheme".encodeToByteArray()
private val PATH = ":path".encodeToByteArray()
private val AUTHORITY = ":authority".encodeToByteArray()
private val HOST = "host".encodeToByteArray()
private val CONTENT_LENGTH = "content-length".encodeToByteArray()
private val TE = "te".encodeToByteArray()
private val TRAILERS = "trailers".encodeToByteArray()
private val CONNECT = "CONNECT".encodeToByteArray()
private val HEAD = "HEAD".encodeToByteArray()

// Fields that HTTP/2 leaves to the connection itself (8.2.2).
private val CONNECTION_SPECIFIC = listOf("connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade")
    .map { it.encodeToByteArray() }.toTypedArray()

// How a request head turned out: served, malformed (8.1.1), or larger than the server takes.
private const val WELL_FORMED = 0
private const val MALFORMED = 1
private const val TOO_LARGE = 2

/**
 * One request and its response. A connection keeps those it is done with for its next streams. It is the continuation
 * its handler ends in, when the handler suspended on its way.
 */
internal class Http2Stream(val owner: Http2Connection, connection: TcpConnection) : BodySource(), Continuation<Unit> {
    var id = 0
    val fields = HeaderList()
    val request = HttpRequest().also { it.body = this }
    val response = HttpResponse(connection).also { it.stream = this }

    /** The client has ended its side (END_STREAM). */
    var remoteClosed = false

    /** The server has ended its side: the response is sent. */
    var localClosed = false

    /** The stream left the connection: answered, or reset by either side. */
    var closed = false

    /** Its handler still runs, so it does not serve another stream yet. */
    var running = false

    // The handler's Job, and its context: the connection's with that Job.
    var job: CompletableJob? = null
    override var context: CoroutineContext = EmptyCoroutineContext

    override fun resumeWith(result: Result<Unit>) = owner.handled(this, result.exceptionOrNull())

    var head = false
    var contentLength = -1L
    var received = 0L
    var sendWindow = 0L

    // The body as DATA brings it, until the handler reads it: [chunkCount] chunks of CHUNK bytes in a ring from
    // [firstChunk], read from [readAt] in the first and filled up to [fillAt] in the last. The part the handler was
    // given, [taken], is read once it asks for the next. What it has read goes back to the client's windows once there
    // is [REFUND_AT] of it, or nothing left to read.
    var chunks = LongArray(0)
    var firstChunk = 0
    var chunkCount = 0
    var readAt = 0
    var fillAt = 0
    var buffered = 0
    var taken = 0
    var unrefunded = 0
    var receiveWindow = DEFAULT_WINDOW

    // What the window was opened to: DEFAULT_WINDOW, and more once it was seen to hold the body back.
    var capacity = DEFAULT_WINDOW
    var windowLimited = false
    var bodyFailed = 0
    var bodyWaiter: CancellableContinuation<Unit>? = null

    // Body dropped once no handler reads it.
    var dropped = 0L

    override suspend fun next(request: HttpRequest): Boolean = owner.nextBody(this)

    // A streamed body's writer, waiting for a window or for the connection's output to drain.
    var writeWaiter: CancellableContinuation<Unit>? = null

    // A body the windows did not let out yet, from [pendingOffset]. It is copied once it has to wait.
    var pending: ByteArray? = null
    var pendingOffset = 0
    var pendingCopied = false
    var blocked = false

    fun open(id: Int, window: Long) {
        this.id = id
        remoteClosed = false
        localClosed = false
        closed = false
        receiveWindow = DEFAULT_WINDOW
        capacity = DEFAULT_WINDOW
        windowLimited = false
        bodyFailed = 0
        dropped = 0
        job = null
        head = false
        contentLength = -1
        received = 0
        sendWindow = window
        pending = null
        pendingCopied = false
        blocked = false
        writeWaiter = null
        response.written = false
    }
}

/**
 * One HTTP/2 connection. Its coroutine reads and handles frames. Each request runs its handler in a coroutine of its
 * own, started in place: a handler that does not suspend answers while its request is read, one that does lets the
 * others go on. Responses are written where the connection's output lies, and a writer coroutine sends them. While it
 * does, what is written waits in a side buffer, since the connection's buffer cannot change under a send.
 *
 * A handler starts once its request's head has come, and reads the body as DATA brings it: each stream keeps what its
 * handler has not read yet, at most its window, and the windows open again as the handler reads (6.9). A window starts
 * at 64 KiB. When a PING shows that the client sent all the window let it within a round trip, and the handler has
 * read all of it, the window doubles, up to 16 MiB, so that a body is not held to 64 KiB a round trip on a long path;
 * the windows of a connection's streams grow by 16 MiB at most in all. The connection's window has room for all of
 * its streams' windows, so that a handler that does not read holds back its own stream's body only. A body is kept in
 * chunks of 16 KiB as it comes, so that a window takes memory for what is unread only. A body that goes on after the
 * response and the handler's end is dropped while it is small; a larger one is cut short with RST_STREAM NO_ERROR
 * (8.1). When the server stops, a GOAWAY says which streams are still served, and the connection
 * ends after them (6.8).
 *
 * While no handler runs, the connection waits on the client: for a request, the rest of one, or a window for a
 * response. After [HttpTimeouts.idle] of that, counted from the last handler's end or the last DATA sent, a GOAWAY
 * ends the connection.
 */
@OptIn(InternalCoroutinesApi::class)
internal class Http2Connection(
    private val connection: TcpConnection,
    private val handler: suspend (HttpRequest, HttpResponse) -> Unit,
    private val context: CoroutineContext,
    private var prefaceRead: Int,
    private val timeouts: HttpTimeouts,
    private val maxBody: Long,
) {
    private val children = SupervisorJob(context.job)
    private val scope = CoroutineScope(context + children)

    // A handler's context, but for its Job, and its start.
    private val handlerContext = context.minusKey(Job)
    private val handle: suspend Http2Stream.() -> Unit = { run(this) }

    // The end of the connection, waiting for its last handler to return.
    private var handlersEnded: Continuation<Unit>? = null
    private val decoder = HpackDecoder()

    // The fields of header blocks that serve no request: trailers, and refused or ignored streams. Mapped when one
    // comes, as most connections have none.
    private var discardedFields: HeaderList? = null
    private val discarded: HeaderList get() = discardedFields ?: HeaderList().also { discardedFields = it }

    // What the client's settings allow (6.5.2), and the connection's window for what the server sends (6.9).
    private var initialWindow = DEFAULT_WINDOW
    private var maxFrame = MAX_FRAME
    private var sendWindow = DEFAULT_WINDOW

    // What the client may still send on the connection, opened to CONNECTION_WINDOW after the server's SETTINGS (6.9.2).
    private var receiveWindow = CONNECTION_WINDOW

    // What the streams' windows have grown by, and what the connection's window has yet to take back of the growth of
    // streams that closed: what the handlers read is given back to it after that.
    private var grown = 0L
    private var debt = 0L

    // The PING out that measures what the stream [probeId] sends in a round trip, from [probeFrom] of its body.
    private var probing = false
    private var probeId = 0
    private var probeFrom = 0L
    private var probes = 0

    // Chunks of bodies that were read, for the next.
    private val freeChunks = LongArray(FREE_CHUNKS)
    private var freeCount = 0

    private var settingsSeen = false
    private var lastStream = 0
    private var goAwayStream = -1
    private var ended = false
    private var reading = false

    private val streams = ArrayList<Http2Stream>()

    // Handlers that have not returned, of open streams or closed ones. While there are none, the input deadline runs.
    private var handling = 0

    // Handlers of closed streams that have not ended yet. They count towards the limit of streams, so that resets do
    // not pile up handlers (CVE-2023-44487).
    private var closedRunning = 0
    private val idle = ArrayList<Http2Stream>()
    private val blocked = ArrayList<Http2Stream>()

    // Streams closed lately, negative when the server reset them: frames for them that are still on their way are
    // not errors (5.1).
    private val closedIds = IntArray(32)
    private var closedNext = 0

    // A header block that CONTINUATION frames add to (6.10).
    private var blockStream = 0
    private var blockEndStream = false
    private var blockSelfDependent = false
    private var block = 0L
    private var blockLength = 0
    private var blockCapacity = 0

    // A frame split across chunks, put together. It grows with what has come of the frame, so that a client that
    // sends a frame's first bytes makes the connection hold no more than a page.
    private var carry = 0L
    private var carryLength = 0
    private var carryCapacity = 0

    // Output written while the writer sends the connection's buffer.
    private var flushing = false
    private var side = 0L
    private var sideLength = 0
    private var sideCapacity = 0
    private var writerIdle: CancellableContinuation<Unit>? = null
    private var readerWaits: CancellableContinuation<Unit>? = null

    // Answers to the client's frames written since the last send began, and whether they went past MAX_QUEUED_CONTROL.
    // A flooded connection ends at once, as the client would not read the GOAWAY, and reads no more.
    private var queuedControl = 0
    private var flooded = false

    // DATA waits in the output or goes out. While it does the connection is not idle, however slowly the client reads:
    // UringConfig.sendTimeout ends one that reads nothing.
    private var dataOut = false

    // Streamed bodies' writers that wait for the output to drain, and a list to swap with as they are woken.
    private var drainWaiters = ArrayList<CancellableContinuation<Unit>>()
    private var wokenWaiters = ArrayList<CancellableContinuation<Unit>>()
    private var outputDone = false
    private var head = ByteArray(64)

    suspend fun serve() {
        val writer = scope.launch(start = CoroutineStart.UNDISPATCHED) { write() }
        var completed = false
        try {
            connection.setInputDeadline(timeouts.idle)
            settings()
            windowUpdate(0, (CONNECTION_WINDOW - DEFAULT_WINDOW).toInt())
            read()
            completed = true
        } finally {
            ended = true
            while (streams.isNotEmpty()) streams.last().let { it.job?.cancel(); close(it, reset = false) }
            try {
                if (completed && !flooded) {
                    outputDone = true
                    wake()
                    writer.join()
                }
            } finally {
                children.cancel()
                withContext(NonCancellable) {
                    // A cancelled handler's Job ends at once, but the handler can run on, as a finally block does,
                    // and it may use its stream's memory until it returns.
                    while (handling > 0) suspendCoroutine<Unit> { handlersEnded = it }
                    children.join()
                }
                free()
                // Ended without a linger, in which the input would be read and dropped.
                if (flooded) context.job.cancel()
            }
        }
    }

    // --- Reading ----------------------------------------------------------------------------------------------

    private suspend fun read() {
        var chunks = 0
        while (true) {
            if (++chunks > CHUNKS_A_TURN) {
                chunks = 1
                yield()
            }
            if (!connection.receive(stopOnShutdown = goAwayStream < 0)) {
                // Idle for too long: the streams still open wait on the client too.
                if (connection.inputExpired) {
                    if (goAwayStream < 0) goAway(NO_ERROR)
                    return
                }
                if (goAwayStream >= 0 || !connection.isClosing) return
                goAway(NO_ERROR)
                if (streams.isEmpty()) return
                continue
            }
            reading = true
            frames(connection.chunkAddress, connection.chunkLength)
            reading = false
            connection.release()
            if (ended || goAwayStream >= 0 && streams.isEmpty()) return
            if (backlogged()) {
                if (queuedControl > MAX_QUEUED_CONTROL) {
                    flooded = true
                    return connectionError(ENHANCE_YOUR_CALM)
                }
                wake()
                suspendCancellableCoroutine { readerWaits = it }
            }
        }
    }

    private fun frames(address: Long, length: Int) {
        var at = 0
        while (prefaceRead < PREFACE.size && at < length) {
            if (getByte(address + at) != PREFACE[prefaceRead]) return connectionError(PROTOCOL_ERROR)
            prefaceRead++
            at++
        }
        while (at < length && !ended) {
            val left = length - at
            if (carryLength == 0 && left >= FRAME_HEADER) {
                val payload = length24(address + at)
                if (payload > MAX_FRAME) return connectionError(FRAME_SIZE_ERROR)
                if (left >= FRAME_HEADER + payload) {
                    frame(address + at, payload)
                    at += FRAME_HEADER + payload
                    continue
                }
            }
            at += assemble(address + at, left)
        }
    }

    // Adds bytes from [from] to the frame in the carry, and handles the frame once it is whole: how many it took.
    private fun assemble(from: Long, available: Int): Int {
        if (carry == 0L) {
            carry = NativeMemory.allocate(CARRY_START.toLong())
            carryCapacity = CARRY_START
        }
        var taken = 0
        if (carryLength < FRAME_HEADER) {
            taken = minOf(FRAME_HEADER - carryLength, available)
            copyMemory(from, carry + carryLength, taken)
            carryLength += taken
            if (carryLength < FRAME_HEADER) return taken
            if (length24(carry) > MAX_FRAME) {
                connectionError(FRAME_SIZE_ERROR)
                return available
            }
        }
        val whole = FRAME_HEADER + length24(carry)
        val n = minOf(whole - carryLength, available - taken)
        if (carryLength + n > carryCapacity) {
            val capacity = minOf(maxOf(2 * carryCapacity, carryLength + n), FRAME_HEADER + MAX_FRAME)
            val bigger = NativeMemory.allocate(capacity.toLong())
            copyMemory(carry, bigger, carryLength)
            NativeMemory.free(carry, carryCapacity.toLong())
            carry = bigger
            carryCapacity = capacity
        }
        copyMemory(from + taken, carry + carryLength, n)
        carryLength += n
        if (carryLength == whole) {
            carryLength = 0
            frame(carry, whole - FRAME_HEADER)
        }
        return taken + n
    }

    private fun frame(at: Long, length: Int) {
        val type = u8(at + 3)
        val flags = u8(at + 4)
        val id = int31(at + 5)
        val payload = at + FRAME_HEADER
        // The preface ends with a SETTINGS frame (3.4).
        if (!settingsSeen) {
            if (type != SETTINGS || flags and ACK != 0) return connectionError(PROTOCOL_ERROR)
            settingsSeen = true
        }
        // A header block is one unit: nothing else comes between its frames (4.3).
        if (blockStream != 0 && (type != CONTINUATION || id != blockStream)) return connectionError(PROTOCOL_ERROR)
        when (type) {
            DATA -> data(flags, id, payload, length)
            HEADERS -> headers(flags, id, payload, length)
            PRIORITY -> priority(id, payload, length)
            RST_STREAM -> rstStream(id, payload, length)
            SETTINGS -> settings(flags, id, payload, length)
            PUSH_PROMISE -> connectionError(PROTOCOL_ERROR)
            PING -> ping(flags, id, payload, length)
            GOAWAY -> if (id != 0) connectionError(PROTOCOL_ERROR) else if (length < 8) connectionError(FRAME_SIZE_ERROR)
                else if (goAwayStream < 0) goAway(NO_ERROR)
            WINDOW_UPDATE -> windowUpdate(id, payload, length)
            CONTINUATION -> continuation(flags, id, payload, length)
            // Unknown types are ignored (5.5).
        }
    }

    // 6.1
    private fun data(flags: Int, id: Int, payload: Long, length: Int) {
        if (id == 0) return connectionError(PROTOCOL_ERROR)
        var at = payload
        var size = length
        if (flags and PADDED != 0) {
            if (length == 0) return connectionError(FRAME_SIZE_ERROR)
            val pad = u8(payload)
            if (pad >= length) return connectionError(PROTOCOL_ERROR)
            at++
            size = length - 1 - pad
        }
        val s = find(id)
        if (s == null && id > lastStream) return connectionError(PROTOCOL_ERROR)
        // Padding counts too (6.9.1). The connection's window covers frames of closed streams as well.
        receiveWindow -= length
        if (receiveWindow < 0) return connectionError(FLOW_CONTROL_ERROR)
        if (s == null) {
            giveBack(length)
            if (closedState(id) != RESET) streamError(id, STREAM_CLOSED)
            return
        }
        if (s.remoteClosed) {
            giveBack(length)
            return streamError(id, STREAM_CLOSED)
        }
        s.receiveWindow -= length
        s.received += size
        if (s.receiveWindow < 0 || s.contentLength >= 0 && s.received > s.contentLength) {
            giveBack(length)
            return streamError(id, if (s.receiveWindow < 0) FLOW_CONTROL_ERROR else PROTOCOL_ERROR)
        }
        // The body is kept while its handler runs, until it reads it. The rest goes back to the windows at once.
        var kept = 0
        if (size > 0) {
            if (s.running && s.bodyFailed == 0) {
                if (s.received > maxBody) s.bodyFailed = 413 else {
                    keep(s, at, size)
                    kept = size
                    // A stream that has sent a window's worth may be held back by it.
                    if (!probing && !s.windowLimited && s.received >= s.capacity && s.capacity < MAX_STREAM_WINDOW &&
                        grown + debt < MAX_GROWTH
                    ) probe(s)
                }
                wakeBody(s)
            } else s.dropped += size
        }
        val back = length - kept
        giveBack(back)
        if (flags and END_STREAM != 0) return remoteEnd(s)
        if (s.localClosed && !s.running && !dropsRest(s)) return cutShort(s)
        if (back > 0) {
            s.receiveWindow += back
            windowUpdate(id, back)
        }
    }

    // The stream's window holds what it keeps to its capacity, so its chunks do too.
    private fun keep(s: Http2Stream, from: Long, n: Int) {
        var at = from
        var left = n
        while (left > 0) {
            if (s.chunkCount == 0 || s.fillAt == CHUNK) addChunk(s)
            val last = s.chunks[(s.firstChunk + s.chunkCount - 1) % s.chunks.size]
            val part = minOf(left, CHUNK - s.fillAt)
            copyMemory(at, last + s.fillAt, part)
            s.fillAt += part
            at += part
            left -= part
        }
        s.buffered += n
    }

    private fun addChunk(s: Http2Stream) {
        if (s.chunkCount == s.chunks.size) {
            val bigger = LongArray(maxOf(8, 2 * s.chunks.size))
            for (i in 0 until s.chunkCount) bigger[i] = s.chunks[(s.firstChunk + i) % s.chunks.size]
            s.chunks = bigger
            s.firstChunk = 0
        }
        if (s.chunkCount == 0) s.readAt = 0
        val chunk = if (freeCount > 0) freeChunks[--freeCount] else NativeMemory.allocate(CHUNK.toLong())
        s.chunks[(s.firstChunk + s.chunkCount) % s.chunks.size] = chunk
        s.chunkCount++
        s.fillAt = 0
    }

    private fun dropFirstChunk(s: Http2Stream) {
        val chunk = s.chunks[s.firstChunk]
        // Checked memory pools none: a chunk used after it was given back is then caught.
        if (freeCount < FREE_CHUNKS && !NativeMemory.checked) freeChunks[freeCount++] = chunk
        else NativeMemory.free(chunk, CHUNK.toLong())
        s.firstChunk = (s.firstChunk + 1) % s.chunks.size
        s.chunkCount--
        s.readAt = 0
    }

    // The connection's window, for what is not kept, once it has taken back what closed streams grew by.
    private fun giveBack(n: Int) {
        if (n <= 0) return
        val owed = minOf(n.toLong(), debt).toInt()
        debt -= owed
        if (n == owed) return
        receiveWindow += n - owed
        windowUpdate(0, n - owed)
    }

    // A PING whose answer says how much of its body [s] sent in a round trip.
    private fun probe(s: Http2Stream) {
        probing = true
        probeId = s.id
        probeFrom = s.received
        probes++
        val out = reserve(FRAME_HEADER + 8)
        frameHeader(out, 8, PING, 0, 0)
        put32(out + FRAME_HEADER, PROBE)
        put32(out + FRAME_HEADER + 4, probes)
        commit(FRAME_HEADER + 8)
    }

    // The answer to [probe]. Two thirds of the window in a round trip, as gRPC estimates it: the client sent what the
    // window let it, and so would send more. The window grows once the handler has read all there is.
    private fun measured() {
        probing = false
        val s = find(probeId) ?: return
        if (3 * (s.received - probeFrom) < 2 * s.capacity) return
        s.windowLimited = true
        if (s.bodyWaiter != null && s.buffered == 0 && !s.remoteClosed) grow(s)
    }

    // Doubles the window of [s], as far as the stream's and the connection's limits let it. The connection's window
    // grows as much, to have room for it.
    private fun grow(s: Http2Stream) {
        s.windowLimited = false
        val by = minOf(s.capacity, MAX_STREAM_WINDOW - s.capacity, MAX_GROWTH - grown - debt)
        if (by <= 0) return
        s.capacity += by
        s.receiveWindow += by
        windowUpdate(s.id, by.toInt())
        grown += by
        receiveWindow += by
        windowUpdate(0, by.toInt())
    }

    // 6.2
    private fun headers(flags: Int, id: Int, payload: Long, length: Int) {
        if (id == 0) return connectionError(PROTOCOL_ERROR)
        var at = payload
        var size = length
        var pad = 0
        if (flags and PADDED != 0) {
            if (size == 0) return connectionError(FRAME_SIZE_ERROR)
            pad = u8(at)
            at++
            size--
        }
        blockSelfDependent = false
        if (flags and PRIORITY_FLAG != 0) {
            if (size < 5) return connectionError(FRAME_SIZE_ERROR)
            blockSelfDependent = int31(at) == id
            at += 5
            size -= 5
        }
        if (pad > size) return connectionError(PROTOCOL_ERROR)
        blockEndStream = flags and END_STREAM != 0
        if (flags and END_HEADERS != 0) return headerBlock(id, at, size - pad)
        blockStream = id
        blockLength = 0
        appendBlock(at, size - pad)
    }

    // 6.10
    private fun continuation(flags: Int, id: Int, payload: Long, length: Int) {
        if (blockStream == 0 || id != blockStream) return connectionError(PROTOCOL_ERROR)
        appendBlock(payload, length)
        if (ended || flags and END_HEADERS == 0) return
        blockStream = 0
        headerBlock(id, block, blockLength)
    }

    private fun appendBlock(from: Long, length: Int) {
        if (blockLength + length > MAX_BLOCK) return connectionError(ENHANCE_YOUR_CALM)
        if (blockLength + length > blockCapacity) {
            val capacity = minOf(MAX_BLOCK, maxOf(2 * blockCapacity, blockLength + length, 4096))
            val bigger = NativeMemory.allocate(capacity.toLong())
            if (block != 0L) {
                copyMemory(block, bigger, blockLength)
                NativeMemory.free(block, blockCapacity.toLong())
            }
            block = bigger
            blockCapacity = capacity
        }
        copyMemory(from, block + blockLength, length)
        blockLength += length
    }

    // Every block is decoded, even one whose stream is refused, since each can change the decoder's table (4.3).
    private fun headerBlock(id: Int, at: Long, length: Int) {
        val endStream = blockEndStream
        val open = find(id)
        if (open != null) {
            // Trailers (8.1): they end the stream and hold no pseudo-header field.
            if (!decoder.decode(at, length, discarded)) return connectionError(COMPRESSION_ERROR)
            return when {
                open.remoteClosed -> streamError(id, STREAM_CLOSED)
                !endStream || blockSelfDependent || !trailersValid() -> streamError(id, PROTOCOL_ERROR)
                else -> remoteEnd(open)
            }
        }
        // A client's streams are odd, and each is above the last (5.1.1).
        if (id and 1 == 0) return connectionError(PROTOCOL_ERROR)
        if (id <= lastStream) {
            val state = closedState(id)
            // Sent before the client had the server's RST_STREAM, as trailers can be: ignored (5.1), once decoded.
            if (state == RESET) {
                if (!decoder.decode(at, length, discarded)) connectionError(COMPRESSION_ERROR)
                return
            }
            return connectionError(if (state == UNKNOWN) PROTOCOL_ERROR else STREAM_CLOSED)
        }
        lastStream = id
        if (goAwayStream >= 0 || streams.size + closedRunning >= MAX_STREAMS) {
            if (!decoder.decode(at, length, discarded)) return connectionError(COMPRESSION_ERROR)
            // After a GOAWAY, a new stream is ignored (6.8); above the limit, refused (5.1.2).
            if (goAwayStream >= 0) remember(id, reset = true) else streamError(id, REFUSED_STREAM)
            return
        }
        val s = if (idle.isEmpty()) Http2Stream(this, connection) else idle.removeAt(idle.size - 1)
        s.open(id, initialWindow)
        streams.add(s)
        if (!decoder.decode(at, length, s.fields)) return connectionError(COMPRESSION_ERROR)
        if (blockSelfDependent) return streamError(id, PROTOCOL_ERROR)
        s.remoteClosed = endStream
        when (requestOf(s)) {
            MALFORMED -> streamError(id, PROTOCOL_ERROR)
            TOO_LARGE -> respond(s, 431, null, EMPTY, null)
            // Without DATA, a content-length above 0 is wrong (8.1.1).
            else -> if (endStream && s.contentLength > 0) streamError(id, PROTOCOL_ERROR)
            else if (s.contentLength > maxBody) {
                s.bodyFailed = 413
                respond(s, 413, null, EMPTY, null)
            } else {
                s.running = true
                start(s)
            }
        }
    }

    // 5.3.1: priorities themselves are not used.
    private fun priority(id: Int, payload: Long, length: Int) {
        if (id == 0) return connectionError(PROTOCOL_ERROR)
        if (length != 5) return streamError(id, FRAME_SIZE_ERROR)
        if (int31(payload) == id) streamError(id, PROTOCOL_ERROR)
    }

    // 6.4
    private fun rstStream(id: Int, payload: Long, length: Int) {
        if (id == 0) return connectionError(PROTOCOL_ERROR)
        if (length != 4) return connectionError(FRAME_SIZE_ERROR)
        val s = find(id)
        if (s == null) {
            if (id > lastStream) connectionError(PROTOCOL_ERROR)
            return
        }
        s.job?.cancel()
        close(s, reset = false)
    }

    // 6.5
    private fun settings(flags: Int, id: Int, payload: Long, length: Int) {
        if (id != 0) return connectionError(PROTOCOL_ERROR)
        if (flags and ACK != 0) {
            if (length != 0) connectionError(FRAME_SIZE_ERROR)
            return
        }
        if (length % 6 != 0) return connectionError(FRAME_SIZE_ERROR)
        for (i in 0 until length / 6) {
            val at = payload + 6 * i
            val value = u32(at + 2)
            when (u16(at)) {
                ENABLE_PUSH -> if (value > 1) return connectionError(PROTOCOL_ERROR)
                INITIAL_WINDOW_SIZE -> {
                    if (value > MAX_WINDOW) return connectionError(FLOW_CONTROL_ERROR)
                    // A change applies to every stream's window, which can go below zero (6.9.2).
                    val delta = value - initialWindow
                    initialWindow = value
                    for (s in streams) {
                        s.sendWindow += delta
                        if (s.sendWindow > MAX_WINDOW) return connectionError(FLOW_CONTROL_ERROR)
                    }
                }
                MAX_FRAME_SIZE -> {
                    if (value !in MAX_FRAME..0xFFFFFF) return connectionError(PROTOCOL_ERROR)
                    maxFrame = value.toInt()
                }
            }
        }
        val out = reserve(FRAME_HEADER)
        frameHeader(out, 0, SETTINGS, ACK, 0)
        commit(FRAME_HEADER)
        queuedControl++
        resume()
    }

    // 6.7
    private fun ping(flags: Int, id: Int, payload: Long, length: Int) {
        if (id != 0) return connectionError(PROTOCOL_ERROR)
        if (length != 8) return connectionError(FRAME_SIZE_ERROR)
        if (flags and ACK != 0) {
            if (probing && u32(payload) == PROBE.toLong() && u32(payload + 4) == (probes.toLong() and 0xFFFFFFFFL)) {
                measured()
            }
            return
        }
        val out = reserve(FRAME_HEADER + 8)
        frameHeader(out, 8, PING, ACK, 0)
        copyMemory(payload, out + FRAME_HEADER, 8)
        commit(FRAME_HEADER + 8)
        queuedControl++
    }

    // 6.9
    private fun windowUpdate(id: Int, payload: Long, length: Int) {
        if (length != 4) return connectionError(FRAME_SIZE_ERROR)
        val increment = int31(payload)
        if (id == 0) {
            if (increment == 0) return connectionError(PROTOCOL_ERROR)
            sendWindow += increment
            if (sendWindow > MAX_WINDOW) return connectionError(FLOW_CONTROL_ERROR)
            return resume()
        }
        val s = find(id)
        if (s == null) {
            if (id > lastStream) connectionError(PROTOCOL_ERROR)
            return
        }
        if (increment == 0) return streamError(id, PROTOCOL_ERROR)
        s.sendWindow += increment
        if (s.sendWindow > MAX_WINDOW) return streamError(id, FLOW_CONTROL_ERROR)
        if (s.blocked && sendWindow > 0) {
            blocked.remove(s)
            s.blocked = false
            unblock(s)
        }
    }

    // --- Requests ---------------------------------------------------------------------------------------------

    // Fills the stream's request from its fields (8.3.1), and checks them (8.2).
    private fun requestOf(s: Http2Stream): Int {
        val f = s.fields
        val r = s.request
        if (f.tooLarge) return TOO_LARGE
        r.base = f.base
        r.headerCount = 0
        r.bodyLength = 0
        var method = -1
        var scheme = -1
        var path = -1
        var authority = -1
        var host = false
        var regular = false
        for (i in 0 until f.count) {
            if (!f.valueValid(i)) return MALFORMED
            if (f.nameLength(i) > 0 && getByte(f.base + f.nameStart(i)) == ':'.code.toByte()) {
                // Pseudo-header fields come first, each once (8.3).
                if (regular) return MALFORMED
                when {
                    nameIs(f, i, METHOD) && method < 0 -> method = i
                    nameIs(f, i, SCHEME) && scheme < 0 -> scheme = i
                    nameIs(f, i, PATH) && path < 0 -> path = i
                    nameIs(f, i, AUTHORITY) && authority < 0 -> authority = i
                    else -> return MALFORMED
                }
                continue
            }
            regular = true
            if (!regularValid(f, i)) return MALFORMED
            if (nameIs(f, i, CONTENT_LENGTH)) {
                val length = contentLength(f, i)
                if (length < 0 || s.contentLength >= 0 && length != s.contentLength) return MALFORMED
                s.contentLength = length
            }
            if (nameIs(f, i, HOST)) host = true
            if (r.headerCount == MAX_HEADERS) return TOO_LARGE
            r.addHeader(f.nameStart(i), f.nameLength(i), f.valueStart(i), f.valueLength(i))
        }
        if (method < 0) return MALFORMED
        if (valueIs(f, method, CONNECT)) {
            if (scheme >= 0 || path >= 0 || authority < 0) return MALFORMED
        } else if (scheme < 0 || path < 0 || f.valueLength(path) == 0) return MALFORMED
        r.methodStart = f.valueStart(method)
        r.methodLength = f.valueLength(method)
        r.targetStart = if (path >= 0) f.valueStart(path) else 0
        r.targetLength = if (path >= 0) f.valueLength(path) else 0
        // A handler finds the authority where an HTTP/1.1 request has it (8.3.1).
        if (authority >= 0 && !host) {
            if (r.headerCount == MAX_HEADERS) return TOO_LARGE
            val name = f.append(HOST)
            if (name < 0) return TOO_LARGE
            r.addHeader(name, HOST.size, f.valueStart(authority), f.valueLength(authority))
        }
        s.head = valueIs(f, method, HEAD)
        r.hasBody = !s.remoteClosed
        r.contentLength = if (s.remoteClosed) 0 else s.contentLength
        return WELL_FORMED
    }

    private fun trailersValid(): Boolean {
        val f = discarded
        if (f.tooLarge) return true
        for (i in 0 until f.count) if (!f.valueValid(i) || !regularValid(f, i)) return false
        return true
    }

    // 8.2.1: a lowercase name of visible characters, without a colon, which the list checked as it added the field;
    // and not one the connection uses (8.2.2).
    private fun regularValid(f: HeaderList, i: Int): Boolean {
        if (!f.nameRegular(i)) return false
        for (name in CONNECTION_SPECIFIC) if (nameIs(f, i, name)) return false
        return !nameIs(f, i, TE) || valueIs(f, i, TRAILERS)
    }

    private fun contentLength(f: HeaderList, i: Int): Long {
        val length = f.valueLength(i)
        if (length == 0 || length > 18) return -1
        var value = 0L
        for (j in 0 until length) {
            val d = getByte(f.base + f.valueStart(i) + j) - '0'.code.toByte()
            if (d !in 0..9) return -1
            value = value * 10 + d
        }
        return value
    }

    private fun nameIs(f: HeaderList, i: Int, name: ByteArray) = bytesAre(f.base + f.nameStart(i), f.nameLength(i), name)
    private fun valueIs(f: HeaderList, i: Int, value: ByteArray) = bytesAre(f.base + f.valueStart(i), f.valueLength(i), value)

    private fun bytesAre(at: Long, length: Int, expected: ByteArray): Boolean {
        if (length != expected.size) return false
        var j = 0
        while (j < length) {
            if (getByte(at + j) != expected[j]) return false
            j++
        }
        return true
    }

    // The client has sent the whole request.
    private fun remoteEnd(s: Http2Stream) {
        s.remoteClosed = true
        if (s.contentLength >= 0 && s.received != s.contentLength) return streamError(s.id, PROTOCOL_ERROR)
        if (s.localClosed) return close(s, reset = false)
        wakeBody(s)
    }

    /**
     * Starts the handler of [s] in place, as `launch(start = CoroutineStart.UNDISPATCHED)` would, without what a launch
     * costs: the handler's context is the connection's with a Job of its own, a child of [children] that RST_STREAM and
     * the connection's end cancel. That changes no dispatcher, and no thread context element that the connection's
     * coroutine, which reads the frames that start a handler, has not set already. A handler that suspends resumes on
     * the connection's dispatcher, and ends in [Http2Stream.resumeWith].
     */
    private fun start(s: Http2Stream) {
        val job = Job(children)
        s.job = job
        s.context = handlerContext + job
        val failure = try {
            if (handle.startCoroutineUninterceptedOrReturn(s, s) === COROUTINE_SUSPENDED) return
            null
        } catch (thrown: Throwable) {
            thrown
        }
        handled(s, failure)
    }

    /** The handler of [s] has returned, or thrown [failure]. Its Job ends as a launched coroutine's would. */
    internal fun handled(s: Http2Stream, failure: Throwable?) {
        val job = s.job!!
        if (failure == null) job.complete() else job.completeExceptionally(failure)
        if (failure != null && failure !is CancellationException) handleCoroutineException(s.context, failure)
        if (handling == 0) handlersEnded?.let {
            handlersEnded = null
            it.resume(Unit)
        }
    }

    private suspend fun run(s: Http2Stream) {
        if (handling++ == 0) connection.setInputDeadline(Duration.INFINITE)
        try {
            try {
                handler(s.request, s.response)
            } catch (refused: HttpException) {
                if (!s.response.written) s.response.respond(refused.status, null, EMPTY)
            }
            if (!s.response.written) s.response.respond(500, null, EMPTY)
        } catch (cancelled: CancellationException) {
            // Cancelled because the stream or the connection ended, or ended by a timeout of its own.
            if (!s.closed) streamError(s.id, CANCEL)
            throw cancelled
        } catch (failure: Throwable) {
            if (!s.closed) streamError(s.id, INTERNAL_ERROR)
            handleCoroutineException(context, failure)
        } finally {
            s.running = false
            dropBody(s)
            if (--handling == 0 && !ended && !dataOut) connection.setInputDeadline(timeouts.idle)
            if (s.closed) {
                closedRunning--
                retire(s)
            } else if (s.localClosed && !ended) cutShort(s)
        }
    }

    // --- Bodies -----------------------------------------------------------------------------------------------

    /** The next part of the body of [s], for [HttpRequest.receiveBody]. */
    internal suspend fun nextBody(s: Http2Stream): Boolean {
        val r = s.request
        r.bodyLength = 0
        if (s.taken > 0) {
            s.readAt += s.taken
            s.buffered -= s.taken
            s.unrefunded += s.taken
            s.taken = 0
            // A chunk read to its end goes back. The last, which DATA fills, is filled again from its start.
            if (s.readAt == CHUNK) dropFirstChunk(s) else if (s.buffered == 0) {
                s.readAt = 0
                s.fillAt = 0
            }
        }
        while (true) {
            if (s.bodyFailed != 0) {
                throw HttpException(s.bodyFailed, if (s.bodyFailed == 413) "A body larger than $maxBody bytes" else "The client stopped sending the body")
            }
            if (s.buffered > 0) {
                if (s.unrefunded >= REFUND_AT) refund(s)
                val n = (if (s.chunkCount == 1) s.fillAt else CHUNK) - s.readAt
                r.bodyAddress = s.chunks[s.firstChunk] + s.readAt
                r.bodyLength = n
                s.taken = n
                return true
            }
            refund(s)
            if (s.remoteClosed) return false
            check(!s.closed && !ended) { "The response ended the stream before its body" }
            if (s.windowLimited) grow(s)
            val arrived = try {
                withTimeoutOrNull(timeouts.requestBody) { suspendCancellableCoroutine<Unit> { s.bodyWaiter = it } }
            } finally {
                s.bodyWaiter = null
            }
            if (arrived == null) s.bodyFailed = 408
        }
    }

    private fun wakeBody(s: Http2Stream) {
        val waiter = s.bodyWaiter ?: return
        s.bodyWaiter = null
        waiter.resume(Unit)
    }

    // Opens the windows by what the handler has read of the body: the stream's only while the client can still send.
    private fun refund(s: Http2Stream) {
        val n = s.unrefunded
        if (n == 0) return
        s.unrefunded = 0
        if (ended) return
        giveBack(n)
        if (!s.remoteClosed && !s.closed) {
            s.receiveWindow += n
            windowUpdate(s.id, n)
        }
    }

    // The handler is done: what it has not read of the body is dropped.
    private fun dropBody(s: Http2Stream) {
        s.unrefunded += s.buffered
        s.buffered = 0
        s.taken = 0
        refund(s)
        while (s.chunkCount > 0) dropFirstChunk(s)
        s.fillAt = 0
    }

    // Whether the rest of a body that nobody reads is dropped as it comes, so that the stream ends as the client
    // meant: while it is small, as over HTTP/1.1.
    private fun dropsRest(s: Http2Stream): Boolean = s.bodyFailed == 0 && s.dropped <= DISCARD_LIMIT &&
        (s.contentLength < 0 || s.contentLength - s.received <= DISCARD_LIMIT)

    // The response is sent and its handler done, but the client still sends: it may stop (8.1).
    private fun cutShort(s: Http2Stream) {
        if (dropsRest(s)) return
        rst(s.id, NO_ERROR)
        close(s, reset = true)
    }

    // --- Responses --------------------------------------------------------------------------------------------

    /** Writes the response of [s]: HEADERS, then DATA as far as the flow-control windows let it. */
    internal fun respond(s: Http2Stream, status: Int, contentType: ByteArray?, body: ByteArray, headers: HttpFields?) {
        check(!s.response.written) { "A response was already written" }
        s.response.written = true
        if (s.closed || ended) return
        val noContent = status == 204 || status == 304
        val empty = body.isEmpty() || s.head
        responseHead(s.id, status, contentType, if (noContent) -1 else body.size.toLong(), headers, endStream = empty)
        if (empty) return localEnd(s)
        s.pending = body
        s.pendingOffset = 0
        s.pendingCopied = false
        send(s)
    }

    /** Writes the head of a streamed response of [s]: the body follows with [writeData]. */
    internal fun startStream(s: Http2Stream, status: Int, contentType: ByteArray?, contentLength: Long, headers: HttpFields?, noContent: Boolean) {
        check(!s.response.written) { "A response was already written" }
        s.response.written = true
        if (s.closed || ended) return
        val endStream = s.head || noContent
        responseHead(s.id, status, contentType, contentLength, headers, endStream)
        if (endStream) localEnd(s)
    }

    /**
     * Writes [length] bytes of [bytes] to the body of [s] as DATA frames, as far as the windows let it, and waits for
     * them to open for the rest (6.9.1). It waits too while the connection's output is more than it lets wait.
     */
    internal suspend fun writeData(s: Http2Stream, bytes: ByteArray, offset: Int, length: Int) {
        var at = offset
        val end = offset + length
        while (at < end) {
            if (s.closed || ended) {
                // Reset by the client, or the connection ends: the handler is cancelled.
                currentCoroutineContext().ensureActive()
                throw IllegalStateException("The stream was closed")
            }
            if (backlogged()) {
                wake()
                suspendCancellableCoroutine { drainWaiters.add(it) }
                continue
            }
            val n = minOf((end - at).toLong(), maxFrame.toLong(), s.sendWindow, sendWindow).toInt()
            if (n <= 0) {
                if (!s.blocked) {
                    s.blocked = true
                    blocked.add(s)
                }
                try {
                    suspendCancellableCoroutine { s.writeWaiter = it }
                } finally {
                    s.writeWaiter = null
                }
                continue
            }
            val out = reserve(FRAME_HEADER + n)
            frameHeader(out, n, DATA, 0, s.id)
            copyToNative(bytes, at, out + FRAME_HEADER, n)
            commit(FRAME_HEADER + n)
            dataOut = true
            at += n
            s.sendWindow -= n
            sendWindow -= n
        }
    }

    /** Ends the body of [s]: with HEADERS of the [trailers] (8.1), or an empty DATA frame (END_STREAM). */
    internal fun endData(s: Http2Stream, trailers: HttpFields?) {
        if (s.closed || ended || s.localClosed) return
        if (trailers != null && trailers.size > 0) {
            var room = 0L
            for (i in 0 until trailers.size) room += hpackFieldRoom(trailers.name(i), trailers.value(i))
            require(room <= Int.MAX_VALUE)
            if (head.size < room) head = ByteArray(room.toInt())
            var n = 0
            for (i in 0 until trailers.size) n = hpackField(head, n, trailers.name(i), trailers.value(i))
            headerFrames(s.id, n, endStream = true)
        } else {
            val out = reserve(FRAME_HEADER)
            frameHeader(out, 0, DATA, END_STREAM, s.id)
            commit(FRAME_HEADER)
        }
        dataOut = true
        localEnd(s)
    }

    /** The body of [s] did not end as it should: the stream is reset, so that the client does not take it whole. */
    internal fun abortData(s: Http2Stream) {
        if (!s.closed && !ended) streamError(s.id, INTERNAL_ERROR)
    }

    // :status, date, content-type, the handler's fields and content-length, without indexing, so the encoder keeps no
    // table. No content-length when [contentLength] is negative.
    private fun responseHead(id: Int, status: Int, contentType: ByteArray?, contentLength: Long, headers: HttpFields?, endStream: Boolean) {
        var room = 32L + IMF_FIXDATE_LENGTH + 20 + (contentType?.size ?: 0)
        if (headers != null) for (i in 0 until headers.size) room += hpackFieldRoom(headers.name(i), headers.value(i))
        require(room <= Int.MAX_VALUE)
        if (head.size < room) head = ByteArray(room.toInt())
        var n = when (status) {
            200 -> 8; 204 -> 9; 206 -> 10; 304 -> 11; 400 -> 12; 404 -> 13; 500 -> 14
            else -> 0
        }.let { index -> if (index > 0) hpackInteger(head, 0, 7, 0x80, index) else hpackNumber(head, 0, STATUS_INDEX, status.toLong()) }
        n = hpackLiteral(head, n, DATE_INDEX, httpDate(connection.epochMillis).value)
        if (contentType != null) n = hpackLiteral(head, n, CONTENT_TYPE_INDEX, contentType)
        if (headers != null) for (i in 0 until headers.size) n = hpackField(head, n, headers.name(i), headers.value(i))
        if (contentLength >= 0) n = hpackNumber(head, n, CONTENT_LENGTH_INDEX, contentLength)
        headerFrames(id, n, endStream)
    }

    // The block in [head], [n] bytes, in a HEADERS frame and the CONTINUATION frames it goes on in when larger.
    private fun headerFrames(id: Int, n: Int, endStream: Boolean) {
        var at = 0
        while (true) {
            val size = minOf(n - at, maxFrame)
            val last = at + size == n
            val type = if (at == 0) HEADERS else CONTINUATION
            val flags = (if (last) END_HEADERS else 0) or (if (at == 0 && endStream) END_STREAM else 0)
            val out = reserve(FRAME_HEADER + size)
            frameHeader(out, size, type, flags, id)
            copyToNative(head, at, out + FRAME_HEADER, size)
            commit(FRAME_HEADER + size)
            at += size
            if (last) return
        }
    }

    // Sends what the windows allow of the pending body, and waits in [blocked] for the rest (6.9.1). It waits too while
    // the connection's output is more than it lets wait: a client that opens large windows and asks for many responses
    // in one chunk would otherwise make it hold all of their bodies at once.
    private fun send(s: Http2Stream) {
        val body = s.pending ?: return
        while (true) {
            val left = body.size - s.pendingOffset
            val n = if (backlogged()) 0 else minOf(left.toLong(), maxFrame.toLong(), s.sendWindow, sendWindow).toInt()
            if (n <= 0) {
                if (!s.blocked) {
                    s.blocked = true
                    blocked.add(s)
                }
                // The handler may reuse its array once it has answered.
                if (!s.pendingCopied) {
                    s.pending = body.copyOfRange(s.pendingOffset, body.size)
                    s.pendingOffset = 0
                    s.pendingCopied = true
                }
                return
            }
            val out = reserve(FRAME_HEADER + n)
            frameHeader(out, n, DATA, if (n == left) END_STREAM else 0, s.id)
            copyToNative(body, s.pendingOffset, out + FRAME_HEADER, n)
            commit(FRAME_HEADER + n)
            s.pendingOffset += n
            s.sendWindow -= n
            sendWindow -= n
            dataOut = true
            if (n == left) break
        }
        s.pending = null
        localEnd(s)
    }

    // Lets the blocked streams send again, in the order they were blocked, until the output is full.
    private fun resume() {
        var i = 0
        while (i < blocked.size && sendWindow > 0 && !backlogged()) {
            val s = blocked[i]
            if (s.sendWindow <= 0) {
                i++
                continue
            }
            blocked.removeAt(i)
            s.blocked = false
            unblock(s)
        }
    }

    private fun unblock(s: Http2Stream) {
        val writer = s.writeWaiter ?: return send(s)
        s.writeWaiter = null
        writer.resume(Unit)
    }

    // The server has sent END_STREAM. The response may have come before the whole request (8.1).
    private fun localEnd(s: Http2Stream) {
        s.localClosed = true
        if (s.remoteClosed) return close(s, reset = false)
        if (!s.running) cutShort(s)
    }

    // --- Streams ----------------------------------------------------------------------------------------------

    // A stream done with goes back to [idle]. Once none is open, the connection keeps IDLE_KEPT of them: a burst of
    // streams leaves no more behind for as long as the connection waits.
    private fun retire(s: Http2Stream) {
        idle.add(s)
        if (handling == 0 && streams.isEmpty()) {
            while (idle.size > IDLE_KEPT) idle.removeAt(idle.size - 1).fields.free()
        }
    }

    private fun find(id: Int): Http2Stream? {
        for (s in streams) if (s.id == id) return s
        return null
    }

    private fun close(s: Http2Stream, reset: Boolean) {
        if (s.closed) return
        s.closed = true
        streams.remove(s)
        // What its window grew by goes back as the connection's window is given back.
        val extra = s.capacity - DEFAULT_WINDOW
        if (extra > 0) {
            grown -= extra
            debt += extra
            s.capacity = DEFAULT_WINDOW
        }
        if (s.blocked) {
            blocked.remove(s)
            s.blocked = false
        }
        s.pending = null
        remember(s.id, reset)
        if (s.running) {
            closedRunning++
            // A handler that waits for the body: after the response, the request may end with no DATA left (8.1).
            wakeBody(s)
        } else {
            dropBody(s)
            retire(s)
        }
        // After a GOAWAY, the connection ends with its last stream. The reader may be waiting for input: a PING
        // brings some.
        if (goAwayStream >= 0 && streams.isEmpty() && !reading && !ended) {
            val out = reserve(FRAME_HEADER + 8)
            frameHeader(out, 8, PING, 0, 0)
            for (i in 0 until 8) putByte(out + FRAME_HEADER + i, 0)
            commit(FRAME_HEADER + 8)
        }
    }

    private fun remember(id: Int, reset: Boolean) {
        closedIds[closedNext] = if (reset) -id else id
        closedNext = (closedNext + 1) % closedIds.size
    }

    private fun closedState(id: Int): Int {
        for (closed in closedIds) {
            if (closed == id) return CLOSED
            if (closed == -id) return RESET
        }
        return UNKNOWN
    }

    // 5.4.2
    private fun streamError(id: Int, code: Int) {
        if (!ended) {
            rst(id, code)
            queuedControl++
        }
        val s = find(id)
        if (s == null) return remember(id, reset = true)
        s.job?.cancel()
        close(s, reset = true)
    }

    // 5.4.1: the GOAWAY is the last frame read or written.
    private fun connectionError(code: Int) {
        if (ended) return
        goAway(code)
        ended = true
    }

    // A second GOAWAY, as for an error after a graceful one, keeps the last stream of the first (6.8).
    private fun goAway(code: Int) {
        if (goAwayStream < 0) goAwayStream = lastStream
        val out = reserve(FRAME_HEADER + 8)
        frameHeader(out, 8, GOAWAY, 0, 0)
        put32(out + FRAME_HEADER, goAwayStream)
        put32(out + FRAME_HEADER + 4, code)
        commit(FRAME_HEADER + 8)
    }

    private fun rst(id: Int, code: Int) {
        val out = reserve(FRAME_HEADER + 4)
        frameHeader(out, 4, RST_STREAM, 0, id)
        put32(out + FRAME_HEADER, code)
        commit(FRAME_HEADER + 4)
    }

    private fun windowUpdate(id: Int, increment: Int) {
        val out = reserve(FRAME_HEADER + 4)
        frameHeader(out, 4, WINDOW_UPDATE, 0, id)
        put32(out + FRAME_HEADER, increment)
        commit(FRAME_HEADER + 4)
    }

    // The server's preface (3.4).
    private fun settings() {
        val out = reserve(FRAME_HEADER + 6)
        frameHeader(out, 6, SETTINGS, 0, 0)
        putByte(out + FRAME_HEADER, 0)
        putByte(out + FRAME_HEADER + 1, MAX_CONCURRENT_STREAMS.toByte())
        put32(out + FRAME_HEADER + 2, MAX_STREAMS)
        commit(FRAME_HEADER + 6)
    }

    // --- Writing ----------------------------------------------------------------------------------------------

    private fun reserve(n: Int): Long {
        if (!flushing) return connection.reserve(n)
        require(n >= 0 && n <= Int.MAX_VALUE - sideLength)
        if (sideLength + n > sideCapacity) {
            val capacity = maxOf(minOf(2 * sideCapacity, SIDE_MAX), sideLength + n, SIDE_KEPT)
            val bigger = NativeMemory.allocate(capacity.toLong())
            if (side != 0L) {
                copyMemory(side, bigger, sideLength)
                NativeMemory.free(side, sideCapacity.toLong())
            }
            side = bigger
            sideCapacity = capacity
        }
        return side + sideLength
    }

    // More output waits than the connection lets wait: the reader and the bodies wait for the writer.
    private fun backlogged() = connection.pendingOutput + sideLength > MAX_BACKLOG

    private fun commit(n: Int) {
        if (flushing) sideLength += n else connection.commit(n)
        wake()
    }

    private fun wake() {
        val writer = writerIdle ?: return
        writerIdle = null
        writer.resume(Unit)
    }

    private suspend fun write() {
        try {
            while (true) {
                if (connection.pendingOutput == 0 && sideLength > 0) {
                    val out = connection.reserve(sideLength)
                    copyMemory(side, out, sideLength)
                    connection.commit(sideLength)
                    sideLength = 0
                    // Grown for a burst, it is not kept for the rest of the connection.
                    if (sideCapacity > SIDE_KEPT) {
                        NativeMemory.free(side, sideCapacity.toLong())
                        side = 0
                        sideCapacity = 0
                    }
                }
                if (connection.pendingOutput + sideLength < MAX_BACKLOG / 2) {
                    readerWaits?.let {
                        readerWaits = null
                        it.resume(Unit)
                    }
                    if (drainWaiters.isNotEmpty()) {
                        val waiters = drainWaiters
                        drainWaiters = wokenWaiters
                        wokenWaiters = waiters
                        for (waiter in waiters) waiter.resume(Unit)
                        waiters.clear()
                    }
                    if (blocked.isNotEmpty() && !ended) resume()
                }
                if (connection.pendingOutput == 0) {
                    if (dataOut) {
                        dataOut = false
                        if (handling == 0 && !ended) connection.setInputDeadline(timeouts.idle)
                    }
                    if (outputDone) return
                    suspendCancellableCoroutine { writerIdle = it }
                    continue
                }
                if (dataOut && handling == 0 && !ended) connection.setInputDeadline(Duration.INFINITE)
                flushing = true
                queuedControl = 0
                try {
                    connection.flush()
                } finally {
                    flushing = false
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            // The peer is gone, or the socket failed: the connection cannot go on.
            ended = true
            handleCoroutineException(context, failure)
            context.job.cancel()
        }
    }

    private fun free() {
        for (s in idle) s.fields.free()
        idle.clear()
        discardedFields?.free()
        if (carry != 0L) NativeMemory.free(carry, carryCapacity.toLong())
        if (block != 0L) NativeMemory.free(block, blockCapacity.toLong())
        if (side != 0L) NativeMemory.free(side, sideCapacity.toLong())
        while (freeCount > 0) NativeMemory.free(freeChunks[--freeCount], CHUNK.toLong())
    }

    private companion object {
        const val UNKNOWN = 0
        const val CLOSED = 1
        const val RESET = 2
    }
}

private fun u8(at: Long) = getByte(at).toInt() and 0xFF
private fun u16(at: Long) = (u8(at) shl 8) or u8(at + 1)
private fun u32(at: Long): Long = (u16(at).toLong() shl 16) or u16(at + 2).toLong()
private fun int31(at: Long): Int = (u32(at) and MAX_WINDOW).toInt()
private fun length24(at: Long) = (u8(at) shl 16) or (u8(at + 1) shl 8) or u8(at + 2)

private fun put32(at: Long, value: Int) {
    putByte(at, (value ushr 24).toByte())
    putByte(at + 1, (value ushr 16).toByte())
    putByte(at + 2, (value ushr 8).toByte())
    putByte(at + 3, value.toByte())
}

private fun frameHeader(at: Long, length: Int, type: Int, flags: Int, stream: Int) {
    putByte(at, (length ushr 16).toByte())
    putByte(at + 1, (length ushr 8).toByte())
    putByte(at + 2, length.toByte())
    putByte(at + 3, type.toByte())
    putByte(at + 4, flags.toByte())
    put32(at + 5, stream)
}
