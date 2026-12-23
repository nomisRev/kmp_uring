package uring.http.fuzz

import com.code_intelligence.jazzer.api.BugDetectors
import com.code_intelligence.jazzer.api.FuzzedDataProvider
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PrintStream
import java.net.Socket
import java.net.SocketTimeoutException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import uring.Server
import uring.UringConfig
import uring.copyFromNative
import uring.http.HttpException
import uring.http.HttpFields
import uring.http.HttpRequest
import uring.http.HttpResponse
import uring.http.serveHttp

/**
 * A server on loopback in the fuzzer's process, with one ring, for the targets that send it a connection's bytes. Each
 * path that a request may take does something else with its body. What the server prints to stderr, as it does a
 * failure it did not expect, fails the input that caused it: [settle] waits until the ring has done all that input
 * gave it, by asking it for a response on a connection of its own.
 */
internal object LoopbackServer {
    private const val TIMEOUT_MILLIS = 5000
    private val printed = StringBuffer()
    private var barrier: Socket? = null

    private val OK = "ok".encodeToByteArray()
    private val LARGE = ByteArray(100_000) { (it % 251).toByte() }
    private val EMPTY = ByteArray(0)
    private val ECHO = "/e".encodeToByteArray()
    private val PART = "/r".encodeToByteArray()
    private val BIG = "/l".encodeToByteArray()
    private val REFUSE = "/x".encodeToByteArray()
    private val LATER = "/s".encodeToByteArray()
    private val CHUNKS = "/c".encodeToByteArray()
    private val KNOWN = "/k".encodeToByteArray()
    private val SUM = "x-sum".encodeToByteArray()
    private val ANNOUNCE = HttpFields().add("trailer".encodeToByteArray(), SUM)

    val PATHS = listOf("/", "/e", "/r", "/l", "/x", "/s", "/c", "/k")

    private val started by lazy {
        val stderr = System.err
        System.setErr(PrintStream(object : OutputStream() {
            override fun write(b: Int) {
                stderr.write(b)
                printed.append(b.toChar())
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                stderr.write(b, off, len)
                printed.append(String(b, off, len, Charsets.ISO_8859_1))
            }
        }, true))
        // A port of its own, since the targets may run side by side.
        val server = Server(UringConfig(port = 0, threads = 1)) {
            it.serveHttp { request, response -> handle(request, response) }
        }
        runBlocking { server.start() }
        server
    }

    /** Starts the server, and lets the target connect to it, which Jazzer's check for SSRF would otherwise not. */
    fun start() {
        val port = started.port
        BugDetectors.allowNetworkConnections { host, to -> host in LOCAL && to == port }
    }

    private val LOCAL = setOf("127.0.0.1", "localhost")

    private suspend fun handle(request: HttpRequest, response: HttpResponse) {
        when {
            request.pathStartsWith(ECHO) -> response.respond(200, null, request.readBody(65536))
            request.pathStartsWith(PART) -> {
                request.receiveBody()
                response.respond(200, null, OK)
            }
            request.pathStartsWith(BIG) -> response.respond(200, null, LARGE)
            request.pathStartsWith(REFUSE) -> throw HttpException(418, "refused")
            request.pathStartsWith(LATER) -> {
                yield()
                response.respond(204, null, EMPTY)
            }
            // The body back as it comes, in chunks on HTTP/1.1, and its length in a trailer.
            request.pathStartsWith(CHUNKS) -> response.stream(200, null, headers = ANNOUNCE) { body ->
                val piece = ByteArray(65536)
                var length = 0L
                while (request.receiveBody()) {
                    var at = 0
                    while (at < request.bodyLength) {
                        val n = minOf(piece.size, request.bodyLength - at)
                        copyFromNative(request.bodyAddress + at, piece, 0, n)
                        body.write(piece, 0, n)
                        at += n
                    }
                    length += request.bodyLength
                }
                body.trailers(HttpFields().add(SUM, length.toString().encodeToByteArray()))
            }
            request.pathStartsWith(KNOWN) -> response.stream(200, null, contentLength = LARGE.size.toLong()) { body ->
                for (at in LARGE.indices step 7000) {
                    body.write(LARGE, at, minOf(7000, LARGE.size - at))
                    if (at % 21000 == 0) body.flush()
                }
            }
            else -> response.respond(200, null, OK)
        }
    }

    /** Up to 6 places to cut what is sent, taken from [data] before what is sent, and fitted to it by [exchange]. */
    fun cuts(data: FuzzedDataProvider): List<Int> = (0 until data.consumeInt(0, 6)).map { data.consumeInt(0, Int.MAX_VALUE) }

    /**
     * Sends [bytes] on a connection of their own, cut at [cuts], ends its input, and returns all the server sends until it
     * ends the connection, which it must within 5 seconds. The server's output is read while it is sent.
     */
    fun exchange(bytes: ByteArray, cuts: List<Int>): Output {
        val at = cuts.map { it % (bytes.size + 1) }.sorted()
        Socket("127.0.0.1", started.port).use { socket ->
            socket.tcpNoDelay = true
            socket.soTimeout = TIMEOUT_MILLIS
            val output = Output()
            val reader = Thread.ofPlatform().start { output.readAll(socket.getInputStream()) }
            try {
                val out = socket.getOutputStream()
                var sent = 0
                for (cut in at + bytes.size) {
                    out.write(bytes, sent, cut - sent)
                    out.flush()
                    sent = cut
                }
                socket.shutdownOutput()
            } catch (_: IOException) {
                // The server closed the connection first.
            }
            reader.join()
            output.failure?.let { throw AssertionError("the server did not end the connection within 5 s", it) }
            return output
        }
    }

    /** Fails with what the server printed since the last input, once the ring has done all the input gave it. */
    fun settle() {
        val request = "GET / HTTP/1.1\r\nhost: a\r\n\r\n".encodeToByteArray()
        for (attempt in 1..2) {
            val socket = barrier ?: Socket("127.0.0.1", started.port).also {
                it.soTimeout = TIMEOUT_MILLIS
                barrier = it
            }
            try {
                socket.getOutputStream().write(request)
                // "HTTP/1.1 200 OK", its fields, and the body "ok" after a content-length of 2.
                val input = socket.getInputStream()
                var tail = 0
                while (tail != 0x0D0A0D0A) tail = (tail shl 8) or input.read().also { if (it < 0) throw IOException("closed") }
                repeat(2) { if (input.read() < 0) throw IOException("closed") }
                break
            } catch (e: IOException) {
                socket.close()
                barrier = null
                if (e is SocketTimeoutException || attempt == 2) throw AssertionError("the server does not answer", e)
            }
        }
        val text = printed.toString()
        printed.setLength(0)
        if (text.isNotEmpty()) throw AssertionError("the server printed:\n$text")
    }

    class Output {
        private val bytes = ByteArrayOutputStream()
        var reset = false
            private set
        var failure: Throwable? = null
            private set

        fun readAll(input: InputStream) {
            val buffer = ByteArray(65536)
            try {
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) return
                    synchronized(bytes) { bytes.write(buffer, 0, n) }
                }
            } catch (e: SocketTimeoutException) {
                failure = e
            } catch (_: IOException) {
                reset = true
            }
        }

        fun toByteArray(): ByteArray = synchronized(bytes) { bytes.toByteArray() }
    }
}

/**
 * The bytes of an HTTP/1.1 connection, cut anywhere. Its paths choose what the handler does with a body: [LoopbackServer].
 * The server must not fail or hang, and what it sends must start as a response does.
 */
object Http1Fuzz {
    @JvmStatic
    fun fuzzerInitialize() = LoopbackServer.start()

    @JvmStatic
    fun fuzzerTestOneInput(data: FuzzedDataProvider) {
        val cuts = LoopbackServer.cuts(data)
        val output = LoopbackServer.exchange(data.consumeRemainingAsBytes(), cuts).toByteArray()
        if (output.isNotEmpty()) {
            val start = String(output, 0, minOf(output.size, 13), Charsets.ISO_8859_1)
            check(Regex("HTTP/1\\.1 [1-5]\\d\\d ").matches(start)) { "a response that starts ${quote(start)}" }
        }
        LoopbackServer.settle()
    }
}
