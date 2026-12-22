package uring.http

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import uring.NativeMemory
import uring.TcpConnection
import uring.copyMemory
import uring.copyToNative
import uring.putByte

/** A response written straight into the connection's native write buffer. */
class HttpResponse @PublishedApi internal constructor(private val connection: TcpConnection) {
    @PublishedApi internal var written = false

    /** The connection closes after this response, which says so (RFC 9112, 9.6). */
    @PublishedApi internal var last = false

    /** The request was HEAD: the response has no content, only its Content-Length (RFC 9110, 9.3.2). */
    @PublishedApi internal var head = false

    /** The HTTP/2 stream this responds on, or null on HTTP/1.1. */
    internal var stream: Http2Stream? = null

    /**
     * Writes the whole response: status line, Date, Content-Type when given, Content-Length and [body]. On HTTP/2 the
     * response is the stream's only one, and the windows of flow control may let [body] out later: it is copied then.
     */
    fun respond(status: Int, contentType: ByteArray?, body: ByteArray) {
        stream?.let { return it.owner.respond(it, status, contentType, body) }
        if (connection.isClosing) last = true
        val line = statusLine(status)
        val date = httpDate()
        var digits = 1
        var v = body.size
        while (v >= 10) { v /= 10; digits++ }

        // Reserve once for the whole response. Sum in Long before writing through raw addresses.
        val typeLength = if (contentType == null) 0L else CONTENT_TYPE.size.toLong() + contentType.size + CRLF.size
        val closeLength = if (last) CONNECTION_CLOSE.size else 0
        val content = if (head) 0 else body.size
        val length = line.size + DATE.size + date.size + CRLF.size + typeLength + closeLength + CONTENT_LENGTH.size + digits +
            CRLFCRLF.size + content
        require(length <= Int.MAX_VALUE)
        var at = connection.reserve(length.toInt())
        at = copy(line, at)
        at = copy(DATE, at)
        at = copy(date, at)
        at = copy(CRLF, at)
        if (contentType != null) {
            at = copy(CONTENT_TYPE, at)
            at = copy(contentType, at)
            at = copy(CRLF, at)
        }
        if (last) at = copy(CONNECTION_CLOSE, at)
        at = copy(CONTENT_LENGTH, at)
        v = body.size
        for (i in digits - 1 downTo 0) {
            putByte(at + i, ('0'.code + v % 10).toByte())
            v /= 10
        }
        at = copy(CRLFCRLF, at + digits)
        if (content > 0) copyToNative(body, 0, at, content)
        connection.commit(length.toInt())
        written = true
    }

    private fun copy(bytes: ByteArray, at: Long): Long {
        copyToNative(bytes, 0, at, bytes.size)
        return at + bytes.size
    }

    private companion object {
        val DATE = "Date: ".encodeToByteArray()
        val CONTENT_TYPE = "Content-Type: ".encodeToByteArray()
        val CONNECTION_CLOSE = "Connection: close\r\n".encodeToByteArray()
        val CONTENT_LENGTH = "Content-Length: ".encodeToByteArray()
        val CRLF = "\r\n".encodeToByteArray()
        val CRLFCRLF = "\r\n\r\n".encodeToByteArray()
        val REASONS = mapOf(
            200 to "OK", 201 to "Created", 204 to "No Content", 400 to "Bad Request", 401 to "Unauthorized",
            404 to "Not Found", 431 to "Request Header Fields Too Large", 500 to "Internal Server Error",
        )

        // Built once, read by every proactor's thread.
        val LINES: Array<ByteArray?> = arrayOfNulls<ByteArray>(600).also { lines ->
            for ((status, reason) in REASONS) lines[status] = "HTTP/1.1 $status $reason\r\n".encodeToByteArray()
        }

        fun statusLine(status: Int): ByteArray =
            LINES.getOrNull(status) ?: "HTTP/1.1 $status \r\n".encodeToByteArray()
    }
}

@PublishedApi internal const val MAX_HEAD = 8192

// What the input deadline of serveHttp is for.
@PublishedApi internal const val NOTHING_DUE = 0
@PublishedApi internal const val HEAD_DUE = 1
@PublishedApi internal const val REQUEST_DUE = 2
@PublishedApi internal val HEAD_METHOD = "HEAD".encodeToByteArray()
@PublishedApi internal const val FLUSH_AT = 64 * 1024
@PublishedApi internal val BAD_REQUEST_RESPONSE = "HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".encodeToByteArray()
@PublishedApi internal val TOO_LARGE_RESPONSE =
    "HTTP/1.1 431 Request Header Fields Too Large\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".encodeToByteArray()

/**
 * How long [serveHttp] waits for a client. A connection closes, without a response, when a request's head has not
 * come whole [requestHead] after its first bytes, or after the connection opened for the first request, so that a
 * client cannot hold it by sending slowly or not at all. It closes too when no request comes for [idle] after the last
 * response. HTTP/2 counts [idle] while no handler runs and no DATA goes out, so that a request left open or a window
 * kept shut does not hold the connection either, and a GOAWAY ends it (RFC 9113, 6.8). A handler takes as long as it
 * takes. [Duration.INFINITE] waits for ever; a stalled send ends with [uring.UringConfig.sendTimeout].
 */
class HttpTimeouts(val requestHead: Duration = 30.seconds, val idle: Duration = 60.seconds) {
    init {
        require(requestHead.isPositive() && idle.isPositive()) { "Timeouts must be positive: $requestHead, $idle" }
    }

    companion object {
        val DEFAULT: HttpTimeouts = HttpTimeouts()
    }
}

/** The protocols for [uring.TlsConfig.applicationProtocols] of a server that runs [serveHttp]: HTTP/2 first. */
val HTTP_APPLICATION_PROTOCOLS: List<String> = listOf("h2", "http/1.1")

/**
 * Serves HTTP/1.1 on this connection until the peer closes or a request ends it, or HTTP/2 ([serveHttp2]). The handler
 * is the same. Over TLS, ALPN chooses: HTTP/2 when it agreed on `h2` (RFC 9113, 3.2), see [HTTP_APPLICATION_PROTOCOLS].
 * Without TLS, HTTP/2 is for a client that starts with its preface, knowing the server speaks it (RFC 9113, 3.3).
 *
 * A head is parsed where it lies in the provided buffer, and that buffer goes back to the kernel once every head in
 * it is answered. Only a head split across receives is copied, into a carry buffer, to be parsed whole. Pipelined
 * requests are answered in order and flushed together once no more input is queued. A request with a body is refused:
 * this prototype reads none. Once the server stops, the next response says `Connection: close` and no request is taken
 * after it. One that has arrived behind a response without it is still answered (RFC 9112, 9.6). [timeouts] says how
 * long the client may take.
 */
suspend inline fun TcpConnection.serveHttp(
    timeouts: HttpTimeouts = HttpTimeouts.DEFAULT,
    crossinline handler: suspend (HttpRequest, HttpResponse) -> Unit,
) {
    if (applicationProtocol == "h2") return serveHttp2(0, timeouts) { request, response -> handler(request, response) }
    val request = HttpRequest()
    val response = HttpResponse(this)
    var carry = 0L
    var carryLength = 0
    // The first request's head is due from now. Its deadline is not moved by what comes of it: only by a whole head.
    setInputDeadline(timeouts.requestHead)
    var due = HEAD_DUE
    // The preface may come in more than one chunk, and its first byte could start an HTTP/1.1 request too.
    var preface = 0
    while (!isTls && receive(stopOnShutdown = true)) {
        val n = prefaceMatched(chunkAddress, chunkLength, preface)
        if (n < 0) break
        if (preface + n == PREFACE_LENGTH) {
            return serveHttp2(preface, timeouts) { request, response -> handler(request, response) }
        }
        preface += n
        release()
    }
    try {
        if (preface > 0) {
            carry = NativeMemory.allocate(MAX_HEAD.toLong())
            copyPreface(carry, preface)
            carryLength = preface
        }
        requests@ while (receive(stopOnShutdown = true)) {
            val address = chunkAddress
            val length = chunkLength
            var position = 0
            while (position < length) {
                val n: Int
                if (carryLength > 0) {
                    // Only this head is parsed in the carry. What follows it is parsed where it lies.
                    val taken = minOf(length, MAX_HEAD - carryLength)
                    copyMemory(address, carry + carryLength, taken)
                    n = parseHead(carry, carryLength + taken, request)
                    if (n == HEAD_INCOMPLETE) {
                        carryLength += taken
                        if (carryLength == MAX_HEAD) return refuse(TOO_LARGE_RESPONSE)
                        position = length
                        break
                    }
                    position = n - carryLength
                    carryLength = 0
                } else {
                    // At most a head's limit, which a receive buffer may hold more than.
                    n = parseHead(address + position, minOf(length - position, MAX_HEAD), request)
                    if (n == HEAD_INCOMPLETE) break
                    position += n
                }
                if (n < 0) return refuse(if (n == HEADERS_TOO_LARGE) TOO_LARGE_RESPONSE else BAD_REQUEST_RESPONSE)
                if (request.hasBody) return refuse(BAD_REQUEST_RESPONSE)
                // The head has come: the handler has no deadline.
                if (due != NOTHING_DUE) {
                    setInputDeadline(Duration.INFINITE)
                    due = NOTHING_DUE
                }
                response.written = false
                response.last = !request.keepAlive
                response.head = request.methodIs(HEAD_METHOD)
                handler(request, response)
                if (!response.written) response.respond(500, null, EMPTY)
                if (response.last) break@requests
            }
            val rest = length - position
            if (rest > 0) {
                if (rest >= MAX_HEAD) return refuse(TOO_LARGE_RESPONSE)
                if (carry == 0L) carry = NativeMemory.allocate(MAX_HEAD.toLong())
                copyMemory(address + position, carry, rest)
                carryLength = rest
            }
            release()
            if (pendingOutput > 0 && (!hasMoreInput || pendingOutput >= FLUSH_AT)) flush()
            // A head is due once part of it is here, the next request once the responses are sent.
            if (carryLength > 0) {
                if (due != HEAD_DUE) {
                    setInputDeadline(timeouts.requestHead)
                    due = HEAD_DUE
                }
            } else if (pendingOutput == 0) {
                setInputDeadline(timeouts.idle)
                due = REQUEST_DUE
            }
        }
        // The last response, and those batched before it.
        if (pendingOutput > 0) flush()
    } finally {
        if (carry != 0L) NativeMemory.free(carry, MAX_HEAD.toLong())
    }
}

@PublishedApi internal val EMPTY = ByteArray(0)

@PublishedApi internal suspend fun TcpConnection.refuse(response: ByteArray) {
    write(response)
    flush()
}
