package uring.http

import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import uring.NativeMemory
import uring.Server
import uring.TcpConnection
import uring.UringConfig
import uring.copyToNative
import uring.getByte

private const val PORT = 18182
private const val GET = "GET / HTTP/1.1\r\nHost: a\r\n\r\n"
// Responses are compared with the value of their Date replaced by this one, once it is checked to be an IMF-fixdate.
internal const val DATE = "Date: Sun, 06 Nov 1994 08:49:37 GMT\r\n"
private const val KEPT = "HTTP/1.1 200 OK\r\n${DATE}Content-Length: 2\r\n\r\nok"
private const val LAST = "HTTP/1.1 200 OK\r\n${DATE}Connection: close\r\nContent-Length: 2\r\n\r\nok"
private val OK = "ok".encodeToByteArray()
private val X = "x".encodeToByteArray()

// How HTTP connections end when the server stops (RFC 9112, 9.6). Run by scripts/check-uring.sh.
fun main() {
    byteClasses()
    words()
    dates()
    // A handler at work when the server stops: its response is the last, and the request behind it is not taken.
    stopping(GET + GET, LAST) { _, response, entered, go ->
        entered.countDown()
        go.await()
        response.respond(200, null, OK)
    }
    // The response was written before the server stopped and kept the connection: the request behind it is answered.
    stopping(GET + GET + GET, KEPT + LAST) { _, response, entered, go ->
        response.respond(200, null, OK)
        entered.countDown()
        go.await()
    }

    val server = Server(UringConfig(port = PORT)) { it.serveHttp { _, response -> response.respond(200, null, OK) } }.started()
    connect().use { idle ->
        idle.send(GET)
        check(String(idle.getInputStream().readNBytes(KEPT.length)).dated() == KEPT)
        connect().use {
            it.send("GET / HTTP/1.1\r\nHost: a\r\nConnection: close\r\n\r\n")
            check(it.rest() == LAST)
        }
        runBlocking { check(server.stop(5.seconds, 5.seconds)) }
        check(idle.rest() == "")
    }
    splitHeads()
    requestLines()
    connectionField()
    lastResponseIsWhole()
    timeouts()
    bodies()
    largeBodies()
    fields()
    streamedResponses()
    pipelinedLargeResponses()
    println("HTTP checks passed")
}

// The parser's bit masks against the grammar they stand for.
private fun byteClasses() {
    val letters = ('0'..'9') + ('a'..'z') + ('A'..'Z')
    val tchar = letters + "!#$%&'*+-.^_`|~".toList()
    val host = letters + "-._~%!$&'()*+,;=:[]".toList()
    for (c in 0..255) {
        val b = c.toByte()
        check(isTchar(b) == (c.toChar() in tchar)) { "tchar $c" }
        check(isHostByte(b) == (c.toChar() in host)) { "host $c" }
        check(isFieldByte(b) == (c in 0x21..0x7E || c >= 0x80 || c == 0x20 || c == 0x09)) { "field $c" }
    }
}

// What the parser and the Content-Type check read eight bytes at a time, against a byte at a time: the tests of a word
// on words of the bytes around their bounds, and parses with each byte at each place across two words.
private fun words() {
    val random = Random(2)
    val edges = intArrayOf(0x00, 0x01, 0x09, 0x0A, 0x0D, 0x1F, 0x20, 0x21, 0x22, 0x7E, 0x7F, 0x80, 0x81, 0xA0, 0xFE, 0xFF)
    repeat(1_000_000) {
        var w = 0L
        for (i in 0 until 8) {
            val b = if (random.nextInt(4) == 0) random.nextInt(256) else edges[random.nextInt(edges.size)]
            w = w or (b.toLong() shl (8 * i))
        }
        fun first(stops: (Int) -> Boolean) = (0 until 8).firstOrNull { stops((w ushr (8 * it)).toInt() and 0xFF) } ?: 8
        fun found(mask: Long) = if (mask == 0L) 8 else mask.countTrailingZeroBits() / 8
        check(found(controls(w)) == first { it < 0x20 || it == 0x7F }) { "controls ${w.toULong().toString(16)}" }
        check(found(targetStops(w)) == first { it <= 0x20 || it == 0x7F }) { "targetStops ${w.toULong().toString(16)}" }
    }

    fun parse(head: String): Pair<Int, HttpRequest> {
        val bytes = head.toByteArray(Charsets.ISO_8859_1)
        val address = NativeMemory.allocate(bytes.size.toLong())
        try {
            copyToNative(bytes, 0, address, bytes.size)
            val request = HttpRequest()
            return parseHead(address, bytes.size, request) to request
        } finally {
            NativeMemory.free(address, bytes.size.toLong())
        }
    }
    for (k in 0..19) for (m in 0..9) for (c in 0..255) {
        val b = c.toChar()
        val a = "a".repeat(k)
        val z = "z".repeat(m)
        // A byte in a field value.
        val (n, request) = parse("GET / HTTP/1.1\r\nHost: h\r\nX: v$a$b${z}w\r\n\r\n")
        check((n > 0) == isFieldByte(c.toByte())) { "field value with $c after $k: $n" }
        if (n > 0) check(request.headerValueLength(1) == k + m + 3) { "field value length with $c after $k" }
        // A byte in a request target.
        val (t, target) = parse("GET /$a$b$z HTTP/1.1\r\nHost: h\r\n\r\n")
        check((t > 0) == (c > 0x20 && c != 0x7F)) { "target with $c after $k: $t" }
        if (t > 0) check(target.targetLength == k + m + 2) { "target length with $c after $k" }
        // A byte in Host, where a space or tab is trimmed at the end.
        val (h, _) = parse("GET / HTTP/1.1\r\nHost: h$a$b$z\r\n\r\n")
        check((h > 0) == (isHostByte(c.toByte()) || m == 0 && (c == 0x20 || c == 0x09))) { "host with $c after $k: $h" }
    }
    // Host in any case, once; the version a long and a short.
    for (name in listOf("host", "HOST", "Host", "hOsT")) {
        check(parse("GET / HTTP/1.1\r\n$name: h\r\n\r\n").first > 0) { name }
        check(parse("GET / HTTP/1.1\r\n$name: h\r\nhost: h\r\n\r\n").first == BAD_REQUEST) { "$name twice" }
    }
    for (name in listOf("hosu", "gost", "hos0", "Hos\u00f4", "h0st")) {
        check(parse("GET / HTTP/1.1\r\n$name: h\r\n\r\n").first == BAD_REQUEST) { "$name is not Host" }
    }
    for (version in listOf("HTTP/1.0", "HTTP/1.1", "HTTP/1.9")) {
        val (n, request) = parse("GET / $version\r\nHost: h\r\n\r\n")
        check(n > 0 && request.minorVersion == (if (version == "HTTP/1.0") 0 else 1)) { version }
    }
    for (version in listOf("HTTP/1.a", "HTTP/1./", "HTTP/2.0", "HTTP/0.9", "HTTX/1.1", "http/1.1", "HTTP 1.1", "HTTP/1.1\r\r", "HTTP/1.1\n\n")) {
        check(parse("GET / $version\r\nHost: h\r\n\r\n").first == BAD_REQUEST) { version }
    }
    // The Content-Type check in native memory against the one of an array.
    val address = NativeMemory.allocate(64)
    try {
        repeat(200_000) {
            val value = ByteArray(random.nextInt(41)) {
                (if (random.nextInt(8) == 0) edges[random.nextInt(edges.size)] else 0x21 + random.nextInt(0x5E)).toByte()
            }
            copyToNative(value, 0, address, value.size)
            check(fieldValueAt(address, value.size) == fieldValueValid(value)) { value.joinToString { (it.toInt() and 0xFF).toString(16) } }
        }
    } finally {
        NativeMemory.free(address, 64)
    }
}

// The Date of every response (RFC 9110, 6.6.1): IMF-fixdate as java.time formats it, from 0000 to 9999, and now.
private fun dates() {
    val format = DateTimeFormatter.ofPattern("EEE, dd MMM uuuu HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC)
    val random = Random(1)
    val first = Instant.parse("0000-01-01T00:00:00Z").epochSecond
    val last = Instant.parse("9999-12-31T23:59:59Z").epochSecond
    val edges = listOf(first, last, -1, 0, 784_111_777, 951_782_400, 951_868_799, 4_107_542_399, 4_107_542_400, 1_798_675_200)
    for (seconds in edges + List(100_000) { random.nextLong(first, last + 1) }) {
        val expected = format.format(Instant.ofEpochSecond(seconds))
        check(String(imfFixdate(seconds)) == expected) { "$seconds: ${String(imfFixdate(seconds))}, not $expected" }
    }
    val server = Server(UringConfig(port = 0)) { it.serveHttp { _, response -> response.respond(200, null, OK) } }.started()
    Socket("127.0.0.1", server.port).use { socket ->
        socket.soTimeout = 5000
        repeat(3) { round ->
            if (round > 0) Thread.sleep(1100)
            val before = Instant.now().epochSecond
            socket.send(GET)
            val head = String(socket.getInputStream().readNBytes(KEPT.length))
            val after = Instant.now().epochSecond
            check(head.dated() == KEPT) { head }
            val sent = Instant.from(format.parse(head.substringAfter("Date: ").substringBefore("\r\n"))).epochSecond
            check(sent in before..after) { "$sent outside $before..$after" }
        }
    }
    runBlocking { check(server.stop(5.seconds, 10.seconds)) }
}

private val IMF_FIXDATE = Regex(
    "Date: (Mon|Tue|Wed|Thu|Fri|Sat|Sun), \\d{2} (Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec) \\d{4} \\d{2}:\\d{2}:\\d{2} GMT\r\n",
)

/** The responses in this text with the value of each well-formed Date replaced by the one in [DATE]. */
internal fun String.dated(): String = replace(IMF_FIXDATE, DATE)

// Heads split across receives, wherever the split falls, and however much comes behind them.
private fun splitHeads() {
    for (size in listOf(64, 128, 8192, 65536)) {
        val server = Server(UringConfig(port = 0, recvBufferSize = size, recvBuffers = 16)) {
            it.serveHttp { request, response -> response.respond(200, null, request.header(X)!!.encodeToByteArray()) }
        }.started()
        for (count in listOf(1, 500, 5000)) Socket("127.0.0.1", server.port).use { socket ->
            socket.soTimeout = 5000
            val writer = thread {
                socket.send((1..count).joinToString("") { "GET / HTTP/1.1\r\nHost: a\r\nX: $it\r\n\r\n" })
                socket.shutdownOutput()
            }
            val answer = socket.rest()
            writer.join()
            val expected = (1..count).joinToString("") { "HTTP/1.1 200 OK\r\n${DATE}Content-Length: ${"$it".length}\r\n\r\n$it" }
            check(answer == expected) { "$count requests, buffers of $size: ${answer.takeLast(200)}" }
        }
        // The limit of a head holds whether or not it is split.
        for ((length, status) in listOf(8191 to "200", 8192 to "200", 8193 to "431", 20_000 to "431")) {
            Socket("127.0.0.1", server.port).use { socket ->
                socket.soTimeout = 5000
                val before = "GET / HTTP/1.1\r\nConnection: close\r\nHost: a\r\nX: 1\r\nY: "
                socket.send(before + "y".repeat(length - before.length - 4) + "\r\n\r\n" + GET)
                val answer = socket.rest()
                check(answer.startsWith("HTTP/1.1 $status ")) { "a head of $length, buffers of $size: $answer" }
            }
        }
        runBlocking { check(server.stop(5.seconds, 10.seconds)) }
    }
}

// What the Garden (scripts/garden.sh) found: one valid Host in HTTP/1.1 (RFC 9112, 3.2), a target of one of its four
// forms (3.2), the later HTTP/1.x served as HTTP/1.1 (RFC 9110, 2.5), and the empty lines before a request line
// ignored (RFC 9112, 2.2), also split from it.
private fun requestLines() {
    val server = Server(UringConfig(port = 0)) { it.serveHttp { _, response -> response.respond(200, null, OK) } }.started()
    fun statuses(vararg pieces: String): String = Socket("127.0.0.1", server.port).use { socket ->
        socket.soTimeout = 5000
        socket.tcpNoDelay = true
        for ((i, piece) in pieces.withIndex()) {
            if (i > 0) Thread.sleep(50)
            socket.send(piece)
        }
        socket.shutdownOutput()
        Regex("HTTP/1.1 (\\d+)").findAll(socket.rest()).joinToString(" ") { it.groupValues[1] }
    }
    for ((pieces, expected) in listOf(
        listOf("GET / HTTP/1.1\r\n\r\n") to "400",
        listOf("GET / HTTP/1.0\r\n\r\n") to "200",
        listOf("GET / HTTP/1.1\r\nHost: a\r\nHost: a\r\n\r\n") to "400",
        listOf("GET / HTTP/1.1\r\nHost: a\r\nhost: b\r\n\r\n") to "400",
        listOf("GET / HTTP/1.0\r\nHost: a\r\nHost: b\r\n\r\n") to "400",
        listOf("GET / HTTP/1.1\r\nHost:\r\n\r\n") to "200",
        listOf("GET / HTTP/1.1\r\nHost: [::1]:8080\r\n\r\n") to "200",
        listOf("GET / HTTP/1.1\r\nHost: xn--bcher-kva.example:80\r\n\r\n") to "200",
        listOf("GET / HTTP/1.1\r\nHost: a b\r\n\r\n") to "400",
        listOf("GET / HTTP/1.1\r\nHost: a/b\r\n\r\n") to "400",
        listOf("GET / HTTP/1.1\r\nHost: user@a\r\n\r\n") to "400",
        listOf("GET / HTTP/1.1\r\nHost: \u00e9\r\n\r\n") to "400",
        listOf("GET /a?b=/c:d HTTP/1.1\r\nHost: a\r\n\r\n") to "200",
        listOf("GET http://a/b HTTP/1.1\r\nHost: a\r\n\r\n") to "200",
        listOf("GET coap+tcp.x-1:b HTTP/1.1\r\nHost: a\r\n\r\n") to "200",
        listOf("OPTIONS * HTTP/1.1\r\nHost: a\r\n\r\n") to "200",
        listOf("CONNECT a:443 HTTP/1.1\r\nHost: a:443\r\n\r\n") to "200",
        listOf("CONNECT 127.0.0.1:443 HTTP/1.1\r\nHost: a\r\n\r\n") to "200",
        listOf("GET 127.0.0.1:443 HTTP/1.1\r\nHost: a\r\n\r\n") to "400",
        listOf("GET :* HTTP/1.1\r\nHost: a\r\n\r\n") to "400",
        listOf("GET ! HTTP/1.1\r\nHost: a\r\n\r\n") to "400",
        listOf("GET a HTTP/1.1\r\nHost: a\r\n\r\n") to "400",
        listOf("GET a/b:c HTTP/1.1\r\nHost: a\r\n\r\n") to "400",
        listOf("GET *a HTTP/1.1\r\nHost: a\r\n\r\n") to "400",
        listOf("GET / HTTP/1.2\r\nHost: a\r\n\r\n" + GET) to "200 200",
        listOf("GET / HTTP/1.9\r\n\r\n") to "400",
        listOf("GET / HTTP/1.10\r\nHost: a\r\n\r\n") to "400",
        listOf("GET / HTTP/2.0\r\nHost: a\r\n\r\n") to "400",
        listOf("\r\n" + GET) to "200",
        listOf("\r\n\r\n\r\n" + GET + "\r\n" + GET) to "200 200",
        listOf(GET + "\r", "\n" + GET) to "200 200",
        listOf("\r\n", "\r\n", GET) to "200",
        listOf("\n" + GET) to "400",
        listOf("\rGET / HTTP/1.1\r\n") to "400",
        listOf("\r\n".repeat(4096) + GET) to "431",
    )) {
        val answer = statuses(*pieces.toTypedArray())
        check(answer == expected) { "${pieces.joinToString("|").take(80)}: $answer, not $expected" }
    }
    runBlocking { check(server.stop(5.seconds, 10.seconds)) }
}

// Field lines of one name are one list (RFC 9110, 5.3), and `close` in it wins (RFC 9112, 9.3).
private fun connectionField() {
    val server = Server(UringConfig(port = 0)) { it.serveHttp { _, response -> response.respond(200, null, OK) } }.started()
    for (lines in listOf("Connection: close\r\nConnection: keep-alive", "Connection: keep-alive\r\nConnection: close", "Connection: close, keep-alive")) {
        for (version in 0..1) Socket("127.0.0.1", server.port).use {
            it.soTimeout = 5000
            it.send("GET / HTTP/1.$version\r\nHost: a\r\n$lines\r\n\r\n")
            val answer = it.rest()
            check(answer == LAST) { "$lines: $answer" }
        }
    }
    runBlocking { check(server.stop(5.seconds, 10.seconds)) }
}

// A client that goes on sending still gets all of the last response: of a request that says close, and of a stopping server.
private fun lastResponseIsWhole() {
    val body = ByteArray(8 shl 20) { 'x'.code.toByte() }
    for (stops in listOf(false, true)) repeat(5) {
        val entered = CountDownLatch(1)
        val connection = CompletableDeferred<TcpConnection>()
        val server = Server(UringConfig(port = 0)) {
            connection.complete(it)
            it.serveHttp { _, response ->
                entered.countDown()
                while (stops && !it.isClosing) delay(1)
                response.respond(200, null, body)
            }
        }.started()
        Socket().use { socket ->
            socket.receiveBufferSize = 65536
            socket.soTimeout = 5000
            socket.connect(InetSocketAddress("127.0.0.1", server.port))
            socket.send("GET / HTTP/1.1\r\nHost: a\r\n${if (stops) "" else "Connection: close\r\n"}\r\n")
            check(entered.await(5, TimeUnit.SECONDS))
            val done = AtomicBoolean()
            val talker = thread {
                while (!done.get()) {
                    if (runCatching { socket.send(GET) }.isFailure) break
                    Thread.sleep(1)
                }
            }
            val stop = if (stops) thread { runBlocking { check(server.stop(5.seconds, 10.seconds)) } } else null
            var total = 0L
            val buffer = ByteArray(65536)
            while (true) {
                val n = socket.getInputStream().read(buffer)
                if (n < 0) break
                total += n
                if (total % (1 shl 20) < n) Thread.sleep(5) // slower than the server
            }
            check(total > body.size) { "stops $stops: $total" }
            done.set(true)
            talker.join()
            socket.close()
            stop?.join()
        }
        runBlocking { check(server.stop(5.seconds, 10.seconds)) }
    }
}

// HttpTimeouts: a client that sends nothing, or a head too slowly, is closed after requestHead without a response;
// between requests it has idle, and a handler has as long as it takes. The checks run at once.
private fun timeouts() {
    val slow = "/slow".encodeToByteArray()
    val server = Server(UringConfig(port = 0)) {
        it.serveHttp(HttpTimeouts(requestHead = 300.milliseconds, idle = 1500.milliseconds)) { request, response ->
            if (request.pathEquals(slow)) delay(2000)
            response.respond(200, null, OK)
        }
    }.started()
    fun open() = Socket("127.0.0.1", server.port).apply {
        soTimeout = 5000
        tcpNoDelay = true
    }
    // How long until the server closes the connection, from [start]: it sends nothing more.
    fun Socket.closedAfter(start: TimeSource.Monotonic.ValueTimeMark): Duration {
        val next = try {
            getInputStream().read()
        } catch (_: SocketException) {
            -1
        }
        check(next == -1) { "a response to a client that took too long" }
        return start.elapsedNow()
    }
    fun Duration.within(range: ClosedRange<Duration>, what: String) = check(this in range) { "$what: closed after $this" }
    val head = 250.milliseconds..1200.milliseconds
    val idle = 1400.milliseconds..5.seconds
    val checks = listOf(
        {
            val start = TimeSource.Monotonic.markNow()
            open().use { it.closedAfter(start).within(head, "a client that sends nothing") }
        },
        {
            open().use { socket ->
                val start = TimeSource.Monotonic.markNow()
                socket.send("GET / HTTP/1.1\r\n")
                val trickle = thread {
                    runCatching { repeat(30) { Thread.sleep(100); socket.send("X") } }
                }
                socket.closedAfter(start).within(head, "a head that trickles in")
                trickle.join()
            }
        },
        {
            open().use { socket ->
                val start = TimeSource.Monotonic.markNow()
                socket.send("PRI * HTTP/2.0\r\n")
                socket.closedAfter(start).within(head, "half an HTTP/2 preface")
            }
        },
        {
            open().use { socket ->
                // Each head comes in two parts, and the next request after longer than a head may take.
                repeat(4) {
                    socket.send("GET / HTTP/1.1\r\n")
                    Thread.sleep(100)
                    socket.send("Host: a\r\n\r\n")
                    check(String(socket.getInputStream().readNBytes(KEPT.length)).dated() == KEPT)
                    Thread.sleep(600)
                }
                socket.send(GET)
                check(String(socket.getInputStream().readNBytes(KEPT.length)).dated() == KEPT)
                val start = TimeSource.Monotonic.markNow()
                socket.closedAfter(start).within(idle, "an idle connection")
            }
        },
        {
            open().use { socket ->
                socket.send("GET /slow HTTP/1.1\r\nHost: a\r\n\r\n$GET")
                check(String(socket.getInputStream().readNBytes(2 * KEPT.length)).dated() == KEPT + KEPT)
            }
        },
    )
    val failures = AtomicReference<Throwable>()
    checks.map { thread { runCatching(it).onFailure { failures.compareAndSet(null, it) } } }.forEach { it.join() }
    failures.get()?.let { throw it }
    runBlocking { check(server.stop(1.seconds, 5.seconds)) }
}

// Request bodies (RFC 9112, 6 and 7.1), split anywhere: of a length, chunked with extensions and trailers, framings
// that could be read two ways refused, 100 (Continue), a body the handler leaves, the limit, and a client that stops.
private fun bodies() {
    val echo = "/echo".encodeToByteArray()
    val server = Server(UringConfig(port = 0)) {
        it.serveHttp(HttpTimeouts(requestBody = 300.milliseconds), maxRequestBody = 100_000) { request, response ->
            if (request.pathEquals(echo)) response.respond(200, null, request.readBody()) else response.respond(200, null, OK)
        }
    }.started()
    fun open() = Socket("127.0.0.1", server.port).apply {
        soTimeout = 5000
        tcpNoDelay = true
    }
    fun exchange(vararg pieces: String): String = open().use { socket ->
        for ((i, piece) in pieces.withIndex()) {
            if (i > 0) Thread.sleep(20)
            socket.send(piece)
        }
        socket.shutdownOutput()
        socket.rest()
    }
    fun ok(body: String, last: Boolean = false) =
        "HTTP/1.1 200 OK\r\n$DATE${if (last) "Connection: close\r\n" else ""}Content-Length: ${body.length}\r\n\r\n$body"
    val post = "POST /echo HTTP/1.1\r\nHost: a\r\n"
    val chunked = post + "Transfer-Encoding: chunked\r\n\r\n"

    // Split at every byte, the request after it too.
    for (request in listOf(
        post + "Content-Length: 11\r\n\r\nhello world",
        chunked + "5;a=b;c=\"d\\\"e\"\r\nhello\r\n6 ; x\r\n world\r\n0\r\nT: v\r\nU:\r\n\r\n",
    )) {
        val whole = request + GET
        for (at in 1 until whole.length) {
            val answer = exchange(whole.substring(0, at), whole.substring(at))
            check(answer == ok("hello world") + KEPT) { "split at $at of ${request.take(40)}: $answer" }
        }
    }
    check(exchange("POST /echo HTTP/1.0\r\nContent-Length: 2\r\n\r\nhi") == ok("hi", last = true))
    check(exchange(post + "Transfer-Encoding: Chunked\r\n\r\n0\r\n\r\n" + GET) == ok("") + KEPT)

    fun statuses(vararg pieces: String) = Regex("HTTP/1.1 (\\d+)").findAll(exchange(*pieces)).joinToString(" ") { it.groupValues[1] }
    val length = post + "Content-Length: "
    for ((pieces, expected) in listOf(
        // Framing the head already says is wrong, before the handler.
        listOf(post + "Transfer-Encoding: chunked\r\nContent-Length: 5\r\n\r\n0\r\n\r\n") to "400",
        listOf(post + "Content-Length: 5\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n") to "400",
        listOf(post + "Transfer-Encoding: gzip, chunked\r\n\r\n0\r\n\r\n") to "501",
        listOf(post + "Transfer-Encoding: gzip\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n") to "501",
        listOf(post + "Transfer-Encoding: chunked, gzip\r\n\r\n0\r\n\r\n") to "400",
        listOf(post + "Transfer-Encoding: gzip\r\n\r\n") to "400",
        listOf(post + "Transfer-Encoding: chunked, chunked\r\n\r\n0\r\n\r\n") to "400",
        listOf(post + "Transfer-Encoding: chunked\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n") to "400",
        listOf(post + "Transfer-Encoding:\r\n\r\n") to "400",
        listOf(post + "Transfer-Encoding: chunked;q=1\r\n\r\n0\r\n\r\n") to "400",
        listOf("POST /echo HTTP/1.0\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n") to "400",
        listOf(length + "2\r\nContent-Length: 2\r\n\r\nhi") to "400",
        listOf(length + "2, 2\r\n\r\nhi") to "400",
        listOf(length + "+2\r\n\r\nhi") to "400",
        listOf(length + "0x2\r\n\r\nhi") to "400",
        listOf(length + "\r\n\r\n") to "400",
        listOf(length + "1234567890123456789\r\n\r\n") to "400",
        listOf(length + "100001\r\n\r\n") to "413",
        listOf(length + "100000\r\n\r\n" + "x".repeat(100_000) + GET) to "200 200",
        listOf(length + "0\r\n\r\n" + GET) to "200 200",
        // Chunks that do not follow 7.1, found as the handler reads them.
        listOf(chunked + "5\nhello\r\n0\r\n\r\n") to "400",
        listOf(chunked + "5\r\nhello\n0\r\n\r\n") to "400",
        listOf(chunked + "5\r\nhelloXY0\r\n\r\n") to "400",
        listOf(chunked + "5 \r\nhello\r\n0\r\n\r\n") to "400",
        listOf(chunked + "5;\r\nhello\r\n0\r\n\r\n") to "400",
        listOf(chunked + "5;a=\r\nhello\r\n0\r\n\r\n") to "400",
        listOf(chunked + "5;a=\"b\r\nhello\r\n0\r\n\r\n") to "400",
        listOf(chunked + "5;a b\r\nhello\r\n0\r\n\r\n") to "400",
        listOf(chunked + "0x5\r\nhello\r\n0\r\n\r\n") to "400",
        listOf(chunked + "-5\r\nhello\r\n0\r\n\r\n") to "400",
        listOf(chunked + "\r\nhello\r\n0\r\n\r\n") to "400",
        listOf(chunked + "1".repeat(20) + "\r\n") to "400",
        // 2^60 is the largest size taken, and too large here; one more is no size.
        listOf(chunked + "1000000000000000\r\n") to "413",
        listOf(chunked + "1000000000000001\r\n") to "400",
        listOf(chunked + "0\r\nT v\r\n\r\n") to "400",
        listOf(chunked + "0\r\nT: v\n\r\n") to "400",
        listOf(chunked + "0\r\nT: " + "v".repeat(9000) + "\r\n\r\n") to "431",
        listOf(chunked + "5;" + "a".repeat(9000) + "\r\nhello\r\n0\r\n\r\n") to "400",
        listOf(chunked + "186a1\r\n") to "413",
        listOf(chunked + "c350\r\n" + "x".repeat(50_000) + "\r\nc351\r\n") to "413",
        listOf(chunked + "c350\r\n" + "x".repeat(50_000) + "\r\nc350\r\n" + "x".repeat(50_000) + "\r\n0\r\n\r\n") to "200",
        // The client ends before its body does.
        listOf(length + "10\r\n\r\nabc") to "400",
        listOf(chunked + "5\r\nhello\r\n0\r\n") to "400",
        // A body the handler does not read: dropped while small, the connection closed after a larger one.
        listOf("POST / HTTP/1.1\r\nHost: a\r\nContent-Length: 10\r\n\r\n01234", "56789$GET") to "200 200",
        listOf("POST / HTTP/1.1\r\nHost: a\r\nContent-Length: 70000\r\n\r\n" + "x".repeat(70_000) + GET) to "200",
        listOf("POST / HTTP/1.1\r\nHost: a\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n$GET") to "200",
    )) {
        val answer = statuses(*pieces.toTypedArray())
        check(answer == expected) { "${pieces.joinToString("|").take(100)}: $answer, not $expected" }
    }
    check(exchange("POST / HTTP/1.1\r\nHost: a\r\nContent-Length: 70000\r\n\r\n" + "x".repeat(70_000)) == LAST)

    // 100 (Continue) once the handler reads, before the body: not when it has come, not in HTTP/1.0, not when the
    // handler answers without reading, which closes the connection, since the client may not send the body.
    val expect = "Expect: 100-continue\r\nContent-Length: 5\r\n\r\n"
    open().use { socket ->
        repeat(2) {
            socket.send(post + expect)
            check(String(socket.getInputStream().readNBytes(25)) == "HTTP/1.1 100 Continue\r\n\r\n")
            socket.send("hello")
            check(String(socket.getInputStream().readNBytes(ok("hello").length)).dated() == ok("hello"))
        }
    }
    check(exchange(post + expect + "hello" + GET) == ok("hello") + KEPT)
    check(exchange("POST /echo HTTP/1.0\r\n" + expect, "hello") == ok("hello", last = true))
    check(exchange("POST / HTTP/1.1\r\nHost: a\r\n" + expect) == LAST)

    // A client that stops sending its body gets 408 once requestBody has passed, and the connection closes.
    open().use { socket ->
        val start = TimeSource.Monotonic.markNow()
        socket.send(length + "10\r\n\r\nabc")
        val answer = String(socket.getInputStream().readAllBytes())
        val after = start.elapsedNow()
        check(answer.startsWith("HTTP/1.1 408 Request Timeout\r\n") && "Connection: close" in answer) { answer }
        check(after in 250.milliseconds..1500.milliseconds) { "408 after $after" }
    }
    runBlocking { check(server.stop(5.seconds, 10.seconds)) }
}

private fun String.bytes() = encodeToByteArray()

// A response's own fields: tokens in lower case, values without CR, LF or NUL and not blank at their ends, and none
// that the server writes itself or that are a connection's.
private fun fields() {
    fun refused(name: String, value: String) = runCatching { HttpFields().add(name.bytes(), value.bytes()) }.exceptionOrNull() is IllegalArgumentException
    for ((name, value) in listOf(
        "Cache-Control" to "a", "" to "a", "a b" to "a", ":status" to "200", "a:" to "b", "x" to "a\r\nb", "x" to "a\nb",
        "x" to "a\u0000b", "x" to " a", "x" to "a\t", "x" to "\u007f", "content-length" to "1", "content-type" to "a",
        "date" to "a", "transfer-encoding" to "chunked", "connection" to "close", "keep-alive" to "1", "upgrade" to "h2c",
        "te" to "trailers", "proxy-connection" to "a",
    )) check(refused(name, value)) { "the field ${name}: $value is taken" }
    val fields = HttpFields().add("x".bytes(), "".bytes()).add("x".bytes(), "a b\tc\u00ff".bytes())
    check(fields.size == 2 && fields.clear().size == 0)
    // Room beyond the first 8.
    repeat(20) { fields.add("x-$it".bytes(), "$it".bytes()) }
    check(fields.size == 20)
}

// Streamed responses (RFC 9112, 7.1): chunked with their trailers, of a length, until the connection closes for
// HTTP/1.0, the head only for HEAD, sent when the handler flushes or 64 KiB waits, and cut short when the handler
// fails. And the fields of a response, none of them in a 204 or 304 that has no content.
private fun streamedResponses() {
    val type = "text/plain".bytes()
    val announce = HttpFields().add("trailer".bytes(), "x-sum".bytes())
    val own = HttpFields().add("cache-control".bytes(), "no-store".bytes()).add("x-a".bytes(), "b\tc".bytes())
    val etag = HttpFields().add("etag".bytes(), "\"a\"".bytes())
    val big = ByteArray(10_000) { (it % 251).toByte() }
    val failed = CountDownLatch(1)
    val server = Server(UringConfig(port = 0)) {
        it.serveHttp { request, response ->
            fun path(p: String) = request.pathEquals(p.bytes())
            when {
                path("/chunks") -> response.stream(200, type) { body ->
                    for (part in listOf("hello", " ", "world", "")) body.write(part.bytes())
                }
                path("/trailers") -> response.stream(200, null, headers = announce) { body ->
                    body.write("abc".bytes())
                    body.trailers(HttpFields().add("x-sum".bytes(), "3".bytes()))
                    check(runCatching { body.write("d".bytes()) }.exceptionOrNull() is IllegalStateException)
                }
                path("/length") -> response.stream(200, null, contentLength = 6) { body ->
                    body.write("abc".bytes())
                    check(runCatching { body.write("defg".bytes()) }.exceptionOrNull() is IllegalStateException)
                    body.write("def".bytes())
                    body.trailers(HttpFields().add("x-sum".bytes(), "6".bytes()))
                }
                path("/short") -> response.stream(200, null, contentLength = 6) { body -> body.write("abc".bytes()) }
                path("/early") -> response.stream(200, null, contentLength = 6) { body ->
                    body.write("abc".bytes())
                    val sum = HttpFields().add("x-sum".bytes(), "3".bytes())
                    check(runCatching { body.trailers(sum) }.exceptionOrNull() is IllegalStateException)
                }
                path("/fail") -> response.stream(200, null) { body ->
                    body.write("abc".bytes())
                    body.flush()
                    failed.countDown()
                    throw HttpException(500, "failed after the head")
                }
                path("/large") -> response.stream(200, null) { body -> repeat(100) { body.write(big) } }
                path("/flushed") -> response.stream(200, null) { body ->
                    body.write("1".bytes())
                    body.flush()
                    delay(300)
                    body.write("2".bytes())
                }
                path("/return") -> {
                    response.stream(200, null) { body ->
                        body.write("abc".bytes())
                        // Out of the handler from inside the block: the body ends all the same.
                        return@serveHttp
                    }
                }
                path("/204") -> response.respond(204, null, EMPTY)
                path("/stream204") -> response.stream(204, null) { body -> body.write(EMPTY) }
                path("/304") -> response.respond(304, null, EMPTY, etag)
                path("/own") -> response.respond(200, null, OK, own)
                else -> response.respond(200, null, OK)
            }
        }
    }.started()
    fun open() = Socket("127.0.0.1", server.port).apply { soTimeout = 5000 }
    fun exchange(text: String): String = open().use { socket ->
        socket.send(text)
        socket.shutdownOutput()
        String(socket.getInputStream().readAllBytes(), Charsets.ISO_8859_1).dated()
    }
    fun get(path: String, version: String = "1.1", method: String = "GET") = "$method $path HTTP/$version\r\nHost: a\r\n\r\n"
    val head = "HTTP/1.1 200 OK\r\n$DATE"
    val chunked = "Transfer-Encoding: chunked\r\n\r\n"

    check(exchange(get("/chunks") + GET) == "${head}Content-Type: text/plain\r\n${chunked}5\r\nhello\r\n1\r\n \r\n5\r\nworld\r\n0\r\n\r\n$KEPT")
    check(exchange(get("/chunks", version = "1.0") + GET) == "${head}Content-Type: text/plain\r\nConnection: close\r\n\r\nhello world")
    check(exchange(get("/chunks", method = "HEAD") + GET) == "${head}Content-Type: text/plain\r\n$chunked$KEPT")
    check(exchange(get("/trailers") + GET) == "${head}trailer: x-sum\r\n${chunked}3\r\nabc\r\n0\r\nx-sum: 3\r\n\r\n$KEPT")
    check(exchange(get("/length") + GET) == "${head}Content-Length: 6\r\n\r\nabcdef$KEPT")
    check(exchange(get("/length", method = "HEAD") + GET) == "${head}Content-Length: 6\r\n\r\n$KEPT")
    check(exchange(get("/return") + GET) == "${head}${chunked}3\r\nabc\r\n0\r\n\r\n$KEPT")
    check(exchange(get("/204") + GET) == "HTTP/1.1 204 No Content\r\n$DATE\r\n$KEPT")
    check(exchange(get("/stream204") + GET) == "HTTP/1.1 204 No Content\r\n$DATE\r\n$KEPT")
    check(exchange(get("/304") + GET) == "HTTP/1.1 304 Not Modified\r\n${DATE}etag: \"a\"\r\n\r\n$KEPT")
    check(exchange(get("/own") + GET) == "${head}cache-control: no-store\r\nx-a: b\tc\r\nContent-Length: 2\r\n\r\nok$KEPT")

    // A handler that fails once its head is out: the connection ends where the body is, without the last chunk.
    check(exchange(get("/fail") + GET) == "${head}${chunked}3\r\nabc\r\n")
    check(failed.await(1, TimeUnit.SECONDS))
    // One that writes less than its Content-Length fails, and the response does not end either.
    val err = System.err
    val captured = java.io.ByteArrayOutputStream()
    System.setErr(java.io.PrintStream(captured, true))
    val short = try {
        exchange(get("/short") + GET).also {
            // Reported as the connection fails, which may be after the client sees it end.
            val until = TimeSource.Monotonic.markNow() + 2.seconds
            while ("3 bytes before its Content-Length" !in captured.toString() && until.hasNotPassedNow()) Thread.sleep(10)
        }
    } finally {
        System.setErr(err)
    }
    check("${head}Content-Length: 6\r\n\r\nabc".startsWith(short)) { short }
    check("3 bytes before its Content-Length" in captured.toString()) { captured.toString() }
    // Trailers before the whole length are refused, and the response is cut short as well.
    check(exchange(get("/early") + GET) == "${head}Content-Length: 6\r\n\r\nabc")

    // A megabyte in writes of 10 000 bytes, in chunks of them.
    val large = exchange(get("/large") + GET)
    check(large.startsWith("$head$chunked") && large.endsWith("0\r\n\r\n$KEPT")) { large.take(200) }
    var at = head.length + chunked.length
    val body = java.io.ByteArrayOutputStream()
    while (true) {
        val end = large.indexOf("\r\n", at)
        val size = large.substring(at, end).toInt(16)
        if (size == 0) break
        body.write(large.substring(end + 2, end + 2 + size).toByteArray(Charsets.ISO_8859_1))
        check(large.startsWith("\r\n", end + 2 + size))
        at = end + 4 + size
    }
    check(body.toByteArray().contentEquals(ByteArray(1_000_000) { big[it % big.size] }))

    // What is flushed goes out while the handler waits.
    open().use { socket ->
        val start = TimeSource.Monotonic.markNow()
        socket.send(get("/flushed"))
        val first = "$head${chunked}1\r\n1\r\n"
        val got = socket.getInputStream().readNBytes(first.length)
        check(String(got, Charsets.ISO_8859_1).dated() == first)
        check(start.elapsedNow() < 250.milliseconds) { "the first chunk after ${start.elapsedNow()}" }
        val rest = "1\r\n2\r\n0\r\n\r\n"
        check(String(socket.getInputStream().readNBytes(rest.length)) == rest)
        check(start.elapsedNow() >= 300.milliseconds)
    }
    runBlocking { check(server.stop(5.seconds, 5.seconds)) }
}

// A body much larger than the input buffers, read where it lies, of a length and chunked, over one connection; the
// head can still be read after it.
// Pipelined requests for large responses, which go out as they add up: each whole, and in order. And a Content-Type
// that would split the head, refused as a field's value is, before anything is written.
private fun pipelinedLargeResponses() {
    val big = ByteArray(300_000) { (it % 251).toByte() }
    val split = "text/plain\r\nx-injected: 1".bytes()
    val server = Server(UringConfig(port = 0)) {
        it.serveHttp { request, response ->
            if (request.pathEquals("/split".bytes())) {
                val respond = runCatching { response.respond(200, split, OK) }.exceptionOrNull()
                val stream = runCatching { response.stream(200, split) {} }.exceptionOrNull()
                response.respond(200, null, "${respond is IllegalArgumentException} ${stream is IllegalArgumentException}".bytes())
            } else response.respond(200, null, big)
        }
    }.started()
    val n = 40
    Socket("127.0.0.1", server.port).use { socket ->
        socket.soTimeout = 10_000
        socket.send("GET /split HTTP/1.1\r\nHost: a\r\n\r\n" + GET.repeat(n - 1) + "GET / HTTP/1.1\r\nHost: a\r\nConnection: close\r\n\r\n")
        val answer = String(socket.getInputStream().readAllBytes(), Charsets.ISO_8859_1).dated()
        val body = String(big, Charsets.ISO_8859_1)
        val expected = "HTTP/1.1 200 OK\r\n${DATE}Content-Length: 9\r\n\r\ntrue true" +
            "HTTP/1.1 200 OK\r\n${DATE}Content-Length: ${big.size}\r\n\r\n$body".repeat(n - 1) +
            "HTTP/1.1 200 OK\r\n${DATE}Connection: close\r\nContent-Length: ${big.size}\r\n\r\n$body"
        check(answer == expected) { "${answer.length} bytes, not ${expected.length}: ${answer.take(200)}" }
    }
    runBlocking { check(server.stop(5.seconds)) }
}

private fun largeBodies() {
    val name = "x-name".encodeToByteArray()
    val server = Server(UringConfig(port = 0)) {
        it.serveHttp(maxRequestBody = Long.MAX_VALUE) { request, response ->
            var length = 0L
            var sum = 0L
            while (request.receiveBody()) {
                for (i in 0 until request.bodyLength) sum += getByte(request.bodyAddress + i)
                length += request.bodyLength
            }
            response.respond(200, null, "$length $sum ${request.header(name)}".encodeToByteArray())
        }
    }.started()
    val size = 48 shl 20
    val body = ByteArray(1 shl 20) { (it % 251).toByte() }
    val sum = body.sumOf { it.toLong() } * (size / body.size)
    Socket("127.0.0.1", server.port).use { socket ->
        socket.soTimeout = 10_000
        val writer = thread {
            val out = socket.getOutputStream().buffered(1 shl 16)
            out.write("POST / HTTP/1.1\r\nHost: a\r\nX-Name: length\r\nContent-Length: $size\r\n\r\n".encodeToByteArray())
            repeat(size / body.size) { out.write(body) }
            out.write("POST / HTTP/1.1\r\nHost: a\r\nX-Name: chunked\r\nTransfer-Encoding: chunked\r\n\r\n".encodeToByteArray())
            repeat(size / body.size) {
                out.write("${body.size.toString(16)}\r\n".encodeToByteArray())
                out.write(body)
                out.write("\r\n".encodeToByteArray())
            }
            out.write("0\r\n\r\n".encodeToByteArray())
            out.flush()
            socket.shutdownOutput()
        }
        val answer = socket.rest()
        writer.join()
        val expected = listOf("length", "chunked").joinToString("") {
            val text = "$size $sum $it"
            "HTTP/1.1 200 OK\r\n${DATE}Content-Length: ${text.length}\r\n\r\n$text"
        }
        check(answer == expected) { answer }
    }
    runBlocking { check(server.stop(5.seconds, 10.seconds)) }
}

private fun stopping(
    requests: String,
    expected: String,
    handler: suspend (HttpRequest, HttpResponse, CountDownLatch, CompletableDeferred<Unit>) -> Unit,
) {
    val entered = CountDownLatch(1)
    val go = CompletableDeferred<Unit>()
    val closing = CompletableDeferred<TcpConnection>()
    val stopped = AtomicInteger()
    val server = Server(UringConfig(port = PORT)) { c ->
        closing.complete(c)
        c.serveHttp { request, response -> handler(request, response, entered, go) }
    }.started()
    connect().use { socket ->
        socket.send(requests)
        check(entered.await(5, TimeUnit.SECONDS))
        val stop = thread { runBlocking { if (server.stop(5.seconds)) stopped.incrementAndGet() } }
        val connection = runBlocking { closing.await() }
        while (!connection.isClosing) Thread.sleep(1)
        check(stopped.get() == 0)
        go.complete(Unit)
        val answer = socket.rest()
        check(answer == expected) { answer }
        socket.close()
        stop.join()
        check(stopped.get() == 1)
    }
}

private fun connect(): Socket {
    repeat(300) {
        try {
            return Socket("127.0.0.1", PORT).apply { soTimeout = 5000 }
        } catch (_: ConnectException) {
            Thread.sleep(10)
        }
    }
    error("Listener did not start")
}

private fun Socket.send(text: String) = getOutputStream().write(text.encodeToByteArray())
private fun Socket.rest(): String = String(getInputStream().readAllBytes()).dated()

private fun Server.started() = runBlocking { start() }
