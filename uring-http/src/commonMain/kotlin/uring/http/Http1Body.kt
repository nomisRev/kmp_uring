package uring.http

import kotlin.time.Duration
import uring.NativeMemory
import uring.TcpConnection
import uring.copyMemory
import uring.getByte

// Where an HTTP/1.1 request's body is (RFC 9112, 6 and 7.1).
@PublishedApi internal const val BODY_DONE = 0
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

/**
 * The input of an HTTP/1.1 connection: the chunk that heads are parsed in, and the body of the request being served.
 * A body is read where it lies, in that chunk and those after it. Before the chunk with the head goes back to the
 * kernel, the head moves to the carry, so that the handler can still read it.
 */
@PublishedApi
internal class Http1Input(
    private val connection: TcpConnection,
    private val response: HttpResponse,
    private val timeouts: HttpTimeouts,
    @PublishedApi internal val maxBody: Long,
) : BodySource() {
    // The chunk taken from the connection, [address, address + length), parsed or read up to [position].
    @PublishedApi internal var address = 0L
    @PublishedApi internal var length = 0
    @PublishedApi internal var position = 0
    @PublishedApi internal var held = false

    // A head split across chunks, put together, or the head of a request whose body goes on past its chunk.
    @PublishedApi internal var carry = 0L
    @PublishedApi internal var carryLength = 0

    @PublishedApi internal var state = BODY_DONE
    private var request: HttpRequest? = null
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

    @PublishedApi internal fun take() {
        address = connection.chunkAddress
        length = connection.chunkLength
        position = 0
        held = true
    }

    @PublishedApi internal fun releaseChunk() {
        if (!held) return
        held = false
        connection.release()
    }

    /** The head of [request], [headLength] bytes, is parsed: its body, if it has one, comes next. */
    @PublishedApi internal fun begin(request: HttpRequest, headLength: Int) {
        request.bodyLength = 0
        if (!request.hasBody) {
            state = BODY_DONE
            return
        }
        this.request = request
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
        LENGTH -> failed == 0 && left <= DISCARD_LIMIT && (!request!!.expectContinue || continueSent)
        else -> false
    }

    /** Reads and drops what is left of the body: false when it could not be, and the connection cannot go on. */
    @PublishedApi internal suspend fun discard(): Boolean = try {
        while (next(request!!)) continue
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
        val request = request!!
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
