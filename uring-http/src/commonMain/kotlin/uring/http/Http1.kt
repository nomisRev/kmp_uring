package uring.http

import uring.NativeMemory
import uring.TcpConnection
import uring.copyMemory
import uring.copyToNative
import uring.putByte

/** A response written straight into the connection's native write buffer. */
class HttpResponse internal constructor(private val connection: TcpConnection) {
    internal var written = false

    /** Writes the whole response: status line, Content-Type when given, Content-Length and [body]. */
    fun respond(status: Int, contentType: ByteArray?, body: ByteArray) {
        written = true
        val line = statusLine(status)
        connection.write(line)
        if (contentType != null) {
            connection.write(CONTENT_TYPE)
            connection.write(contentType)
            connection.write(CRLF)
        }
        connection.write(CONTENT_LENGTH)
        writeDecimal(body.size)
        connection.write(CRLFCRLF)
        if (body.isNotEmpty()) connection.write(body)
    }

    private fun writeDecimal(value: Int) {
        var digits = 1
        var v = value
        while (v >= 10) { v /= 10; digits++ }
        val at = connection.reserve(digits)
        v = value
        for (i in digits - 1 downTo 0) {
            putByte(at + i, ('0'.code + v % 10).toByte())
            v /= 10
        }
        connection.commit(digits)
    }

    private companion object {
        val CONTENT_TYPE = "Content-Type: ".encodeToByteArray()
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

private const val MAX_HEAD = 8192
private const val FLUSH_AT = 64 * 1024
private val BAD_REQUEST_RESPONSE = "HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".encodeToByteArray()
private val TOO_LARGE_RESPONSE =
    "HTTP/1.1 431 Request Header Fields Too Large\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".encodeToByteArray()

/**
 * Serves HTTP/1.1 on this connection until the peer closes or a request ends it.
 *
 * A head is parsed where it lies in the provided buffer, and that buffer goes back to the kernel once every head in
 * it is answered. Only a head split across two receives is copied, into a carry buffer, to be parsed whole. Pipelined
 * requests are answered in order and flushed together once no more input is queued. A request with a body is refused:
 * this prototype reads none.
 */
suspend fun TcpConnection.serveHttp(handler: suspend (HttpRequest, HttpResponse) -> Unit) {
    val request = HttpRequest()
    val response = HttpResponse(this)
    var carry = 0L
    var carryLength = 0
    try {
        while (receive()) {
            var address = chunkAddress
            var length = chunkLength
            val inCarry = carryLength > 0
            if (inCarry) {
                if (carryLength + length > MAX_HEAD) return refuse(TOO_LARGE_RESPONSE)
                copyMemory(address, carry + carryLength, length)
                release()
                carryLength += length
                address = carry
                length = carryLength
            }
            var position = 0
            while (position < length) {
                val n = parseHead(address + position, length - position, request)
                if (n == HEAD_INCOMPLETE) break
                if (n < 0) return refuse(if (n == HEADERS_TOO_LARGE) TOO_LARGE_RESPONSE else BAD_REQUEST_RESPONSE)
                if (request.hasBody) return refuse(BAD_REQUEST_RESPONSE)
                response.written = false
                handler(request, response)
                if (!response.written) response.respond(500, null, EMPTY)
                position += n
                if (!request.keepAlive) {
                    flush()
                    return
                }
            }
            val rest = length - position
            if (rest > 0) {
                if (rest >= MAX_HEAD) return refuse(TOO_LARGE_RESPONSE)
                if (carry == 0L) carry = NativeMemory.allocate(MAX_HEAD.toLong())
                copyMemory(address + position, carry, rest)
            }
            carryLength = rest
            if (!inCarry) release()
            if (pendingOutput > 0 && (!hasMoreInput || pendingOutput >= FLUSH_AT)) flush()
        }
    } finally {
        if (carry != 0L) NativeMemory.free(carry, MAX_HEAD.toLong())
    }
}

private val EMPTY = ByteArray(0)

private suspend fun TcpConnection.refuse(response: ByteArray) {
    write(response)
    flush()
}
