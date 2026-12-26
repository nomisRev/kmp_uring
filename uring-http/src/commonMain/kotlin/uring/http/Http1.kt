package uring.http

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import uring.NativeMemory
import uring.TcpConnection
import uring.copyMemory
import uring.copyToNative
import uring.putByte
import uring.putShort

/** A response written straight into the connection's native write buffer. */
class HttpResponse internal constructor(private val connection: TcpConnection) {
    internal var written = false

    /** The connection closes after this response, which says so (RFC 9112, 9.6). */
    internal var last = false

    /** The request was HEAD: the response has no content, only its Content-Length (RFC 9110, 9.3.2). */
    internal var head = false

    /** The request was HTTP/1.0, which has no chunked coding: a body of no known length ends with the connection. */
    internal var http10 = false

    /** The HTTP/2 stream this responds on, or null on HTTP/1.1. */
    internal var stream: Http2Stream? = null

    /** The input of the HTTP/1.1 connection, which says whether the connection can go on after the body. */
    internal var input: Http1Connection? = null

    internal val body = ResponseBody(this)

    // What writeHead reserved, the head and the bytes after it.
    private var reservedLength = 0

    /**
     * Writes the whole response: status line, Date, Content-Type when given, [headers], Content-Length and [body]. The
     * [contentType] is a field value, as [HttpFields] checks one: no CR, LF or NUL. A 204 (No Content) or 304 (Not
     * Modified) response has no content, and no Content-Length (RFC 9110, 8.6). On HTTP/2
     * the response is the stream's only one, and the windows of flow control may let [body] out later: it is copied
     * then.
     */
    fun respond(status: Int, contentType: ByteArray?, body: ByteArray, headers: HttpFields? = null) {
        require(status in 200..999) { "A final status: $status" }
        val noContent = status == 204 || status == 304
        require(!noContent || body.isEmpty()) { "A $status response has no content" }
        stream?.let {
            require(contentType == null || fieldValueValid(contentType)) { CONTENT_TYPE_INVALID }
            return it.owner.respond(it, status, contentType, body, headers)
        }
        check(!written) { "A response was already written" }
        if (connection.isClosing || input?.keepsConnection() == false) last = true
        val content = if (head) 0 else body.size
        val at = writeHead(status, contentType, headers, if (noContent) NO_LENGTH else body.size.toLong(), false, content)
        if (content > 0) copyToNative(body, 0, at, content)
        connection.commit(reservedLength)
        written = true
    }

    /**
     * Streams the response: its head, with Content-Type when given (checked as [respond] checks it) and [headers],
     * then what [block] writes to the body, as it writes it. Each [ResponseBody.write] waits while the client's window
     * (HTTP/2) or the connection's output (HTTP/1.1) is full. With a [contentLength] the body is that long; it must
     * be. Without, HTTP/1.1 sends it in chunks (RFC 9112, 7.1), and to an HTTP/1.0 client until the connection closes.
     * A HEAD request gets the head only, and a 204 or 304 response has no content.
     *
     * The response ends when [block] does, with the trailers it gave [ResponseBody.trailers]. If [block] throws once
     * the head is out, the response cannot be answered otherwise: HTTP/1.1 closes the connection where the body is,
     * and HTTP/2 resets the stream (INTERNAL_ERROR), so that the client sees it end before its end.
     */
    suspend inline fun stream(
        status: Int,
        contentType: ByteArray?,
        contentLength: Long = -1,
        headers: HttpFields? = null,
        block: (ResponseBody) -> Unit,
    ) {
        val body = startStream(status, contentType, contentLength, headers)
        var failure: Throwable? = null
        try {
            block(body)
        } catch (thrown: Throwable) {
            failure = thrown
            throw thrown
        } finally {
            // A return out of the handler from inside block ends the body too.
            if (failure == null) body.finish() else body.abort()
        }
    }

    @PublishedApi internal fun startStream(status: Int, contentType: ByteArray?, contentLength: Long, headers: HttpFields?): ResponseBody {
        require(status in 200..999) { "A final status: $status" }
        require(contentLength >= -1) { "A negative length: $contentLength" }
        val noContent = status == 204 || status == 304
        require(!noContent || contentLength <= 0) { "A $status response has no content" }
        val s = stream
        if (s != null) {
            require(contentType == null || fieldValueValid(contentType)) { CONTENT_TYPE_INVALID }
            s.owner.startStream(s, status, contentType, if (noContent) NO_LENGTH else contentLength, headers, noContent)
            return body.begin(if (s.head || noContent) NONE else H2, contentLength, noContent)
        }
        check(!written) { "A response was already written" }
        if (connection.isClosing || input?.keepsConnection() == false) last = true
        val mode = when {
            head || noContent -> NONE
            contentLength >= 0 -> LENGTH
            http10 -> CLOSE
            else -> CHUNKED
        }
        if (mode == CLOSE) last = true
        val length = if (noContent) NO_LENGTH else contentLength
        writeHead(status, contentType, headers, length, chunked = length < 0 && !noContent && !http10, extra = 0)
        connection.commit(reservedLength)
        written = true
        return body.begin(mode, contentLength, noContent)
    }

    // The bytes of a body as HTTP/1.1 frames them, in pieces of at most FLUSH_AT, each flushed once that much waits.
    internal suspend fun writeBody(mode: Int, bytes: ByteArray, offset: Int, length: Int) {
        var at = offset
        val end = offset + length
        while (at < end) {
            val n = minOf(end - at, FLUSH_AT)
            if (mode == CHUNKED) {
                var digits = 1
                while (n ushr (4 * digits) != 0) digits++
                var out = connection.reserve(digits + n + 4)
                for (i in digits - 1 downTo 0) {
                    putByte(out++, HEX[(n ushr (4 * i)) and 0xF])
                }
                out = crlf(out)
                copyToNative(bytes, at, out, n)
                crlf(out + n)
                connection.commit(digits + n + 4)
            } else {
                connection.write(bytes, at, n)
            }
            at += n
            if (connection.pendingOutput >= FLUSH_AT) connection.flush()
        }
    }

    internal suspend fun flushBody() {
        if (connection.pendingOutput > 0) connection.flush()
    }

    // The last chunk and the trailers, as field lines (RFC 9112, 7.1.2). Other framings have no place for trailers.
    internal fun endBody(mode: Int, trailers: HttpFields?) {
        if (mode != CHUNKED) return
        val length = 5 + (trailers?.lineLength() ?: 0L)
        require(length <= Int.MAX_VALUE)
        var at = connection.reserve(length.toInt())
        putByte(at++, '0'.code.toByte())
        at = crlf(at)
        if (trailers != null) at = fieldLines(trailers, at)
        crlf(at)
        connection.commit(length.toInt())
    }

    // The body did not end as framed: the connection closes after what was written of it.
    internal fun abortBody() {
        last = true
    }

    // Reserves the head and [extra] bytes after it, writes the head and returns where it ends. The framing is a
    // Content-Length when [length] is not negative, chunked when [chunked], none otherwise.
    private fun writeHead(status: Int, contentType: ByteArray?, headers: HttpFields?, length: Long, chunked: Boolean, extra: Int): Long {
        val line = statusLine(status)
        val date = httpDate(connection.epochMillis).line
        var digits = 1
        var v = length
        while (v >= 10) { v /= 10; digits++ }

        // Reserve once for the whole response. Sum in Long before writing through raw addresses.
        val typeLength = if (contentType == null) 0L else CONTENT_TYPE.length + contentType.size + 2L
        val closeLength = if (last) CONNECTION_CLOSE.length else 0
        val framing = when {
            length >= 0 -> CONTENT_LENGTH.length + digits + 2
            chunked -> CHUNKED_CODING.length
            else -> 0
        }
        val total = line.size + DATE_LINE_LENGTH + typeLength + (headers?.lineLength() ?: 0L) + closeLength + framing + 2 + extra
        require(total <= Int.MAX_VALUE)
        reservedLength = total.toInt()
        var at = connection.reserve(reservedLength)
        at = copy(line, at)
        at = copy(date, at)
        if (contentType != null) {
            at = copy(CONTENT_TYPE_BYTES, at)
            val value = at
            at = copy(contentType, at)
            // Checked where it was copied to, which Kotlin/Native reads faster than an array. Nothing is committed yet.
            require(fieldValueAt(value, contentType.size)) { CONTENT_TYPE_INVALID }
            at = crlf(at)
        }
        if (headers != null) at = fieldLines(headers, at)
        if (last) at = copy(CONNECTION_CLOSE_BYTES, at)
        if (length >= 0) {
            at = copy(CONTENT_LENGTH_BYTES, at)
            v = length
            for (i in digits - 1 downTo 0) {
                putByte(at + i, ('0'.code.toLong() + v % 10).toByte())
                v /= 10
            }
            at = crlf(at + digits)
        } else if (chunked) {
            at = copy(CHUNKED_CODING_BYTES, at)
        }
        return crlf(at)
    }

    private fun fieldLines(fields: HttpFields, from: Long): Long {
        var at = from
        for (i in 0 until fields.size) {
            at = copy(fields.name(i), at)
            putByte(at, ':'.code.toByte())
            putByte(at + 1, ' '.code.toByte())
            at = copy(fields.value(i), at + 2)
            at = crlf(at)
        }
        return at
    }

    private fun copy(bytes: ByteArray, at: Long): Long {
        val n = bytes.size
        copyToNative(bytes, 0, at, n)
        return at + n
    }

    // Little-endian, as both architectures write it.
    private fun crlf(at: Long): Long {
        putShort(at, 0x0A0D)
        return at + 2
    }

    internal companion object {
        // How a streamed body goes out: not at all, with a Content-Length, in chunks, until the connection closes, or
        // in HTTP/2 DATA frames.
        const val NONE = 0
        const val LENGTH = 1
        const val CHUNKED = 2
        const val CLOSE = 3
        const val H2 = 4

        const val NO_LENGTH = -1L

        // The lengths are constants, which a release build of Kotlin/Native does not ask the runtime for.
        private const val CONTENT_TYPE_INVALID = "A Content-Type of visible characters, spaces and tabs inside"
        private const val CONTENT_TYPE = "Content-Type: "
        private const val CONNECTION_CLOSE = "Connection: close\r\n"
        private const val CONTENT_LENGTH = "Content-Length: "
        private const val CHUNKED_CODING = "Transfer-Encoding: chunked\r\n"
        private val CONTENT_TYPE_BYTES = CONTENT_TYPE.encodeToByteArray()
        private val CONNECTION_CLOSE_BYTES = CONNECTION_CLOSE.encodeToByteArray()
        private val CONTENT_LENGTH_BYTES = CONTENT_LENGTH.encodeToByteArray()
        private val CHUNKED_CODING_BYTES = CHUNKED_CODING.encodeToByteArray()
        private val HEX = "0123456789abcdef".encodeToByteArray()
        private val REASONS = mapOf(
            200 to "OK", 201 to "Created", 204 to "No Content", 304 to "Not Modified", 400 to "Bad Request",
            401 to "Unauthorized", 403 to "Forbidden", 404 to "Not Found", 405 to "Method Not Allowed",
            408 to "Request Timeout", 413 to "Content Too Large", 415 to "Unsupported Media Type",
            431 to "Request Header Fields Too Large", 500 to "Internal Server Error", 501 to "Not Implemented",
        )

        // Built once, read by every proactor's thread.
        private val LINES: Array<ByteArray?> = arrayOfNulls<ByteArray>(600).also { lines ->
            for ((status, reason) in REASONS) lines[status] = "HTTP/1.1 $status $reason\r\n".encodeToByteArray()
        }

        private fun statusLine(status: Int): ByteArray =
            LINES.getOrNull(status) ?: "HTTP/1.1 $status \r\n".encodeToByteArray()
    }
}

/**
 * The body of a streamed response, for the block of [HttpResponse.stream]: written as the handler writes it, and ended
 * when the block returns, or before with [trailers].
 */
class ResponseBody internal constructor(private val response: HttpResponse) {
    private var mode = HttpResponse.NONE
    private var open = false
    private var noContent = false

    // What the Content-Length leaves to write, or -1 without one.
    private var remaining = -1L

    internal fun begin(mode: Int, contentLength: Long, noContent: Boolean): ResponseBody {
        this.mode = mode
        this.noContent = noContent
        remaining = contentLength
        open = true
        return this
    }

    /**
     * Writes [length] bytes of [bytes] from [offset] to the body, copied before it returns: the array can be used
     * again. It waits while the client's window or the connection's output is full. Past the Content-Length that
     * [HttpResponse.stream] was given, it throws IllegalStateException, as it does for content in a 204 or 304
     * response. Over HTTP/1.1, the bytes go out once 64 KiB waits, or on [flush].
     */
    suspend fun write(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        require(offset >= 0 && length >= 0 && offset <= bytes.size - length)
        check(open) { "The body has ended" }
        if (length == 0) return
        check(!noContent) { "A 204 or 304 response has no content" }
        if (remaining >= 0) {
            check(length <= remaining) { "$length bytes more than the Content-Length lets" }
            remaining -= length
        }
        when (mode) {
            HttpResponse.NONE -> return
            HttpResponse.H2 -> response.stream!!.let { it.owner.writeData(it, bytes, offset, length) }
            else -> response.writeBody(mode, bytes, offset, length)
        }
    }

    /** Sends what was written of the body. HTTP/2 sends DATA as it is written, so there it has nothing to do. */
    suspend fun flush() {
        check(open) { "The body has ended" }
        if (mode != HttpResponse.H2 && mode != HttpResponse.NONE) response.flushBody()
    }

    /**
     * Ends the body with the trailer [fields] (RFC 9110, 6.5): nothing can be written after them. They go in HTTP/2's
     * last HEADERS, and after HTTP/1.1's last chunk. Without a place for them they are dropped: in a response with a
     * Content-Length on HTTP/1.1, to an HTTP/1.0 client, and in a response without content. Before the whole
     * Content-Length was written, it throws IllegalStateException, and the response is cut short as when the block
     * throws.
     */
    fun trailers(fields: HttpFields) {
        end(fields)
    }

    @PublishedApi internal fun finish() {
        if (open) end(null)
    }

    private fun end(trailers: HttpFields?) {
        check(open) { "The body has ended" }
        // A HEAD request's handler need not write what it would send.
        if (remaining > 0 && mode != HttpResponse.NONE) {
            abort()
            throw IllegalStateException("The body ended $remaining bytes before its Content-Length")
        }
        open = false
        when (mode) {
            HttpResponse.NONE -> return
            HttpResponse.H2 -> response.stream!!.let { it.owner.endData(it, trailers) }
            else -> response.endBody(mode, trailers)
        }
    }

    @PublishedApi internal fun abort() {
        if (!open) return
        open = false
        when (mode) {
            HttpResponse.NONE -> return
            HttpResponse.H2 -> response.stream!!.let { it.owner.abortData(it) }
            else -> response.abortBody()
        }
    }
}

internal const val MAX_HEAD = 8192
internal const val FLUSH_AT = 64 * 1024

/** What [serveHttp] takes of a request's body at most, unless told otherwise: 1 MiB, as nginx does. */
const val DEFAULT_MAX_REQUEST_BODY: Long = 1L shl 20

/**
 * How long [serveHttp] waits for a client. A connection closes, without a response, when a request's head has not
 * come whole [requestHead] after its first bytes, or after the connection opened for the first request, so that a
 * client cannot hold it by sending slowly or not at all. It closes too when no request comes for [idle] after the last
 * response. HTTP/2 counts [idle] while no handler runs and no DATA goes out, so that a request left open or a window
 * kept shut does not hold the connection either, and a GOAWAY ends it (RFC 9113, 6.8). A handler takes as long as it
 * takes, but a wait of [HttpRequest.receiveBody] for the next part of the body ends after [requestBody] with 408
 * (Request Timeout). [Duration.INFINITE] waits for ever; a stalled send ends with [uring.UringConfig.sendTimeout].
 */
class HttpTimeouts(
    val requestHead: Duration = 30.seconds,
    val idle: Duration = 60.seconds,
    val requestBody: Duration = 60.seconds,
) {
    init {
        require(requestHead.isPositive() && idle.isPositive() && requestBody.isPositive()) {
            "Timeouts must be positive: $requestHead, $idle, $requestBody"
        }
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
 * requests are answered in order and flushed together once no more input is queued. A handler reads a request's body
 * with [HttpRequest.receiveBody], where it lies too; one longer than [maxRequestBody] is answered with 413 (Content Too
 * Large). Once the server stops, the next response says `Connection: close` and no request is taken after it. One that
 * has arrived behind a response without it is still answered (RFC 9112, 9.6). [timeouts] says how long the client may
 * take.
 */
suspend inline fun TcpConnection.serveHttp(
    timeouts: HttpTimeouts = HttpTimeouts.DEFAULT,
    maxRequestBody: Long = DEFAULT_MAX_REQUEST_BODY,
    crossinline handler: suspend (HttpRequest, HttpResponse) -> Unit,
) {
    // The handler is inlined into the caller, and only this loop with it: Http1Connection does the rest.
    val http = Http1Connection(this, timeouts, maxRequestBody)
    try {
        val preface = http.start()
        if (preface >= 0) {
            serveHttp2(preface, timeouts, maxRequestBody) { request, response -> handler(request, response) }
        } else {
            while (http.nextRequest() || http.awaitRequest()) {
                try {
                    handler(http.request, http.response)
                } catch (refused: HttpException) {
                    http.refused(refused)
                }
            }
        }
    } finally {
        http.free()
    }
}

internal val EMPTY = ByteArray(0)
