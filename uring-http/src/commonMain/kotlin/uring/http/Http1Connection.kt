package uring.http

import kotlin.time.Duration
import uring.NativeMemory
import uring.TcpConnection
import uring.copyMemory
import uring.getByte

// Where an HTTP/1.1 request's body is (RFC 9112, 6 and 7.1).
internal const val BODY_DONE = 0
private const val LENGTH = 1 // [left] bytes of content to come
private const val CHUNK_LINE = 2 // chunk-size [ chunk-ext ] CRLF
private const val CHUNK_DATA = 3 // [left] bytes of the chunk to come
private const val CHUNK_CR = 4 // the CRLF after a chunk's data
private const val CHUNK_LF = 5
private const val TRAILERS = 6 // trailer-section CRLF

/** What is left of a body when the handler returns, at most, for the connection to read it and go on. */
internal const val DISCARD_LIMIT = 64 * 1024

private const val CR: Byte = 13
private const val LF: Byte = 10
private val CONTINUE_RESPONSE = "HTTP/1.1 100 Continue\r\n\r\n".encodeToByteArray()

// What the input deadline is for.
private const val NOTHING_DUE = 0
private const val HEAD_DUE = 1
private const val REQUEST_DUE = 2

private val HEAD_METHOD = "HEAD".encodeToByteArray()
private val BAD_REQUEST_RESPONSE = "HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".encodeToByteArray()
private val TOO_LARGE_RESPONSE =
    "HTTP/1.1 431 Request Header Fields Too Large\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".encodeToByteArray()
private val CONTENT_TOO_LARGE_RESPONSE =
    "HTTP/1.1 413 Content Too Large\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".encodeToByteArray()
private val NOT_IMPLEMENTED_RESPONSE =
    "HTTP/1.1 501 Not Implemented\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".encodeToByteArray()

/**
 * An HTTP/1.1 connection as [serveHttp] serves it: the chunk that heads are parsed in, the request its handler has,
 * and that request's body, read where it lies, in that chunk and those after it. Before the chunk with the head goes
 * back to the kernel, the head moves to the carry, so that the handler can still read it.
 *
 * [serveHttp] inlines its loop alone, and the handler, into the caller's code: [nextRequest] gives a request that is
 * here already without suspending, [awaitRequest] does the rest. HotSpot compiles no method of more than 8,000 bytes
 * of bytecode, and the caller's method holds its handler too.
 */
@PublishedApi
internal class Http1Connection(
    private val connection: TcpConnection,
    private val timeouts: HttpTimeouts,
    private val maxBody: Long,
) : BodySource() {
    init {
        require(maxBody >= 0) { "A negative limit: $maxBody" }
    }

    @PublishedApi internal val request = HttpRequest()
    @PublishedApi internal val response = HttpResponse(connection)

    init {
        request.body = this
        response.input = this
    }

    // The chunk taken from the connection, [address, address + length), parsed or read up to [position].
    private var address = 0L
    private var length = 0
    private var position = 0
    private var held = false

    // A head split across chunks, put together, or the head of a request whose body goes on past its chunk.
    private var carry = 0L
    private var carryLength = 0

    // The handler has the request; once it returns, the connection ends after the responses, or after [refusal].
    private var handling = false
    private var discarding = false
    private var ended = false
    private var refusal: ByteArray? = null
    private var due = NOTHING_DUE

    private var state = BODY_DONE
    private var headLength = 0
    private var left = 0L
    private var received = 0L
    private var trailers = 0
    private var failed = 0
    private var continueSent = false

    // A line of the chunked framing split across chunks, put together.
    private var line = 0L
    private var lineLength = 0
    private var lineAt = 0L

    /**
     * Over TLS, ALPN chose the protocol; without, a client that starts with the preface speaks HTTP/2. The bytes of
     * the preface read before the chunk it ends in, when it is HTTP/2, -1 otherwise.
     */
    @PublishedApi internal suspend fun start(): Int {
        if (connection.applicationProtocol == "h2") return 0
        // The first request's head is due from now. Its deadline is not moved by what comes of it: only by a whole head.
        connection.setInputDeadline(timeouts.requestHead)
        due = HEAD_DUE
        // The preface may come in more than one chunk, and its first byte could start an HTTP/1.1 request too.
        var preface = 0
        while (!connection.isTls && connection.receive(stopOnShutdown = true)) {
            val n = prefaceMatched(connection.chunkAddress, connection.chunkLength, preface)
            if (n < 0) break
            if (preface + n == PREFACE_LENGTH) return preface
            preface += n
            connection.release()
        }
        if (preface > 0) {
            carry = NativeMemory.allocate(MAX_HEAD.toLong())
            copyPreface(carry, preface)
            carryLength = preface
        }
        return -1
    }

    /**
     * The next request, for the handler, when it can be had without waiting: false when it has not come, the last one
     * left something to wait for, or the connection ends. [awaitRequest] then takes over.
     */
    @PublishedApi internal fun nextRequest(): Boolean = (!handling || answered()) && parse()

    /** The handler threw [refused]: its status answers, unless a response was written. */
    @PublishedApi internal fun refused(refused: HttpException) {
        if (!response.written) response.respond(refused.status, null, EMPTY)
    }

    /**
     * What [nextRequest] could not do without waiting: reads past the rest of the last request's body, sends the
     * responses, and waits for the next request. False once the connection ends.
     */
    @PublishedApi internal suspend fun awaitRequest(): Boolean {
        if (discarding) {
            discarding = false
            // What is left of the body is read past, if the response let the connection go on.
            if (!discard()) ended = true
        }
        while (!ended && refusal == null) {
            if (held) {
                if (connection.pendingOutput >= FLUSH_AT) connection.flush()
                if (parse()) return true
                if (refusal != null) break
                val rest = length - position
                if (rest > 0) {
                    if (rest >= MAX_HEAD) {
                        refusal = TOO_LARGE_RESPONSE
                        break
                    }
                    if (carry == 0L) carry = NativeMemory.allocate(MAX_HEAD.toLong())
                    copyMemory(address + position, carry, rest)
                    carryLength = rest
                }
                releaseChunk()
                if (connection.pendingOutput > 0 && (!connection.hasMoreInput || connection.pendingOutput >= FLUSH_AT)) {
                    connection.flush()
                }
                // A head is due once part of it is here, the next request once the responses are sent.
                if (carryLength > 0) {
                    if (due != HEAD_DUE) {
                        connection.setInputDeadline(timeouts.requestHead)
                        due = HEAD_DUE
                    }
                } else if (connection.pendingOutput == 0) {
                    connection.setInputDeadline(timeouts.idle)
                    due = REQUEST_DUE
                }
            }
            if (!connection.receive(stopOnShutdown = true)) break
            take()
        }
        // The last response, those batched before it, and a refusal after them.
        refusal?.let { connection.write(it) }
        if (connection.pendingOutput > 0) connection.flush()
        return false
    }

    // The handler has returned: false when the connection cannot go on without waiting, or at all.
    private fun answered(): Boolean {
        handling = false
        if (!response.written) response.respond(500, null, EMPTY)
        if (response.last) {
            ended = true
            return false
        }
        if (state != BODY_DONE) {
            discarding = true
            return false
        }
        // Pipelined responses go out as they add up: a chunk of small requests for a large body each would otherwise
        // make the connection hold all of their responses at once.
        return connection.pendingOutput < FLUSH_AT
    }

    // The next head in the chunk: true when it is parsed, and the handler can have its request. A head is parsed
    // where it lies. Only one split across chunks is copied, into the carry, to be parsed whole.
    private fun parse(): Boolean {
        if (!held || position == length || ended || refusal != null) return false
        val n: Int
        if (carryLength > 0) {
            // Only this head is parsed in the carry. What follows it is parsed where it lies.
            val carried = carryLength
            val taken = minOf(length, MAX_HEAD - carried)
            copyMemory(address, carry + carried, taken)
            n = parseHead(carry, carried + taken, request)
            if (n == HEAD_INCOMPLETE) {
                carryLength += taken
                if (carryLength == MAX_HEAD) return refuse(TOO_LARGE_RESPONSE)
                position = length
                return false
            }
            if (n > 0) position = n - carried
            carryLength = 0
        } else {
            // At most a head's limit, which a receive buffer may hold more than.
            n = parseHead(address + position, minOf(length - position, MAX_HEAD), request)
            if (n == HEAD_INCOMPLETE) return false
            if (n > 0) position += n
        }
        if (n < 0) {
            return refuse(
                when (n) {
                    HEADERS_TOO_LARGE -> TOO_LARGE_RESPONSE
                    NOT_IMPLEMENTED -> NOT_IMPLEMENTED_RESPONSE
                    else -> BAD_REQUEST_RESPONSE
                },
            )
        }
        // Not read at all: the client may wait for 100 (Continue), and the connection does not go on after it.
        if (request.contentLength > maxBody) return refuse(CONTENT_TOO_LARGE_RESPONSE)
        // The head has come: the handler has no deadline.
        if (due != NOTHING_DUE) {
            connection.setInputDeadline(Duration.INFINITE)
            due = NOTHING_DUE
        }
        begin(n)
        response.written = false
        response.last = !request.keepAlive
        response.head = request.methodIs(HEAD_METHOD)
        response.http10 = request.minorVersion == 0
        handling = true
        return true
    }

    // The connection ends with [response], after those before it.
    private fun refuse(response: ByteArray): Boolean {
        refusal = response
        return false
    }

    private fun take() {
        address = connection.chunkAddress
        length = connection.chunkLength
        position = 0
        held = true
    }

    private fun releaseChunk() {
        if (!held) return
        held = false
        connection.release()
    }

    // The head of the request, [headLength] bytes, is parsed: its body, if it has one, comes next.
    private fun begin(headLength: Int) {
        request.bodyLength = 0
        if (!request.hasBody) {
            state = BODY_DONE
            return
        }
        this.headLength = headLength
        failed = 0
        received = 0
        continueSent = false
        if (request.chunked) {
            state = CHUNK_LINE
            trailers = 0
        } else {
            state = LENGTH
            left = request.contentLength
        }
    }

    /**
     * Whether the connection can take another request once the handler returns: the body is read, or what is left of
     * it is not larger than [DISCARD_LIMIT], and the client sends it without waiting for 100 (Continue).
     */
    internal fun keepsConnection(): Boolean = when (state) {
        BODY_DONE -> true
        LENGTH -> failed == 0 && left <= DISCARD_LIMIT && (!request.expectContinue || continueSent)
        else -> false
    }

    /** Reads and drops what is left of the body: false when it could not be, and the connection cannot go on. */
    private suspend fun discard(): Boolean = try {
        while (next(request)) continue
        true
    } catch (_: HttpException) {
        false
    }

    override suspend fun next(request: HttpRequest): Boolean {
        request.bodyLength = 0
        while (true) {
            if (failed != 0) throw HttpException(failed, "The body could not be read")
            when (state) {
                BODY_DONE -> return false
                LENGTH, CHUNK_DATA -> if (position < length) {
                    val n = minOf((length - position).toLong(), left).toInt()
                    request.bodyAddress = address + position
                    request.bodyLength = n
                    position += n
                    left -= n
                    if (left == 0L) state = if (state == LENGTH) BODY_DONE else CHUNK_CR
                    return true
                }
                CHUNK_LINE -> {
                    val n = line(MAX_HEAD, 400)
                    if (n >= 0) {
                        val size = chunkSize(lineAt, n)
                        if (size < 0) fail(400, "A malformed chunk line")
                        if (size == 0L) {
                            state = TRAILERS
                        } else {
                            if (size > maxBody - received) fail(413, "A body larger than $maxBody bytes")
                            received += size
                            left = size
                            state = CHUNK_DATA
                        }
                        continue
                    }
                }
                CHUNK_CR, CHUNK_LF -> if (position < length) {
                    if (getByte(address + position) != (if (state == CHUNK_CR) CR else LF)) {
                        fail(400, "A chunk's data does not end with CRLF")
                    }
                    position++
                    state = if (state == CHUNK_CR) CHUNK_LF else CHUNK_LINE
                    continue
                }
                TRAILERS -> {
                    val n = line(MAX_HEAD - trailers, 431)
                    if (n >= 0) {
                        if (n == 0) {
                            state = BODY_DONE
                        } else {
                            trailers += n + 2
                            if (!fieldLine(lineAt, n)) fail(400, "A malformed trailer field")
                        }
                        continue
                    }
                }
            }
            await()
        }
    }

    /**
     * The next line of the framing: its length without CRLF, at [lineAt], or -1 when the chunk ends before it does.
     * One longer than [limit] with its CRLF fails with [status].
     */
    private fun line(limit: Int, status: Int): Int {
        var i = position
        while (i < length && getByte(address + i) != LF) i++
        val n = i - position + if (i < length) 1 else 0
        if (lineLength + n > limit) fail(status, "A line of the chunked framing is too long")
        if (i == length) {
            if (n > 0) {
                if (line == 0L) line = NativeMemory.allocate(MAX_HEAD.toLong())
                copyMemory(address + position, line + lineLength, n)
                lineLength += n
            }
            position = length
            return -1
        }
        val size = lineLength + n
        if (lineLength == 0) {
            lineAt = address + position
        } else {
            copyMemory(address + position, line + lineLength, n)
            lineAt = line
            lineLength = 0
        }
        position = i + 1
        if (size < 2 || getByte(lineAt + size - 2) != CR) fail(400, "A line of the chunked framing ends in a bare LF")
        return size - 2
    }

    private fun fail(status: Int, message: String): Nothing {
        failed = status
        throw HttpException(status, message)
    }

    // The chunk is read: waits for the next one, for at most HttpTimeouts.requestBody.
    private suspend fun await() {
        if (held) {
            if (request.base != carry) {
                if (carry == 0L) carry = NativeMemory.allocate(MAX_HEAD.toLong())
                copyMemory(request.base, carry, headLength)
                request.base = carry
            }
            releaseChunk()
        }
        // The client waits for it before it sends the body, unless the request is already answered.
        if (request.expectContinue && !continueSent && !response.written) {
            connection.write(CONTINUE_RESPONSE)
            continueSent = true
        }
        if (connection.pendingOutput > 0 && !connection.hasMoreInput) connection.flush()
        connection.setInputDeadline(timeouts.requestBody)
        val more = connection.receive()
        connection.setInputDeadline(Duration.INFINITE)
        if (!more) {
            if (connection.inputExpired) fail(408, "The client stopped sending the body")
            fail(400, "The connection ended before the body")
        }
        take()
    }

    @PublishedApi internal fun free() {
        if (carry != 0L) NativeMemory.free(carry, MAX_HEAD.toLong())
        if (line != 0L) NativeMemory.free(line, MAX_HEAD.toLong())
        carry = 0
        line = 0
    }
}
