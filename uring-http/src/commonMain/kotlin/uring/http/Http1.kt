package uring.http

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

    /** Writes the whole response: status line, Content-Type when given, Content-Length and [body]. */
    fun respond(status: Int, contentType: ByteArray?, body: ByteArray) {
        if (connection.isClosing) last = true
        val line = statusLine(status)
        var digits = 1
        var v = body.size
        while (v >= 10) { v /= 10; digits++ }

        // Reserve once for the whole response. Sum in Long before writing through raw addresses.
        val typeLength = if (contentType == null) 0L else CONTENT_TYPE.size.toLong() + contentType.size + CRLF.size
        val closeLength = if (last) CONNECTION_CLOSE.size else 0
        val length = line.size + typeLength + closeLength + CONTENT_LENGTH.size + digits + CRLFCRLF.size + body.size
        require(length <= Int.MAX_VALUE)
        var at = connection.reserve(length.toInt())
        at = copy(line, at)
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
        if (body.isNotEmpty()) copyToNative(body, 0, at, body.size)
        connection.commit(length.toInt())
        written = true
    }

    private fun copy(bytes: ByteArray, at: Long): Long {
        copyToNative(bytes, 0, at, bytes.size)
        return at + bytes.size
    }

    private companion object {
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
@PublishedApi internal const val FLUSH_AT = 64 * 1024
@PublishedApi internal val BAD_REQUEST_RESPONSE = "HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".encodeToByteArray()
@PublishedApi internal val TOO_LARGE_RESPONSE =
    "HTTP/1.1 431 Request Header Fields Too Large\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".encodeToByteArray()

/**
 * Serves HTTP/1.1 on this connection until the peer closes or a request ends it.
 *
 * A head is parsed where it lies in the provided buffer, and that buffer goes back to the kernel once every head in
 * it is answered. Only a head split across receives is copied, into a carry buffer, to be parsed whole. Pipelined
 * requests are answered in order and flushed together once no more input is queued. A request with a body is refused:
 * this prototype reads none. Once the server stops, the next response says `Connection: close` and no request is taken
 * after it. One that has arrived behind a response without it is still answered (RFC 9112, 9.6).
 */
suspend inline fun TcpConnection.serveHttp(crossinline handler: suspend (HttpRequest, HttpResponse) -> Unit) {
    val request = HttpRequest()
    val response = HttpResponse(this)
    var carry = 0L
    var carryLength = 0
    try {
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
                    n = parseHead(address + position, length - position, request)
                    if (n == HEAD_INCOMPLETE) break
                    position += n
                }
                if (n < 0) return refuse(if (n == HEADERS_TOO_LARGE) TOO_LARGE_RESPONSE else BAD_REQUEST_RESPONSE)
                if (request.hasBody) return refuse(BAD_REQUEST_RESPONSE)
                response.written = false
                response.last = !request.keepAlive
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
